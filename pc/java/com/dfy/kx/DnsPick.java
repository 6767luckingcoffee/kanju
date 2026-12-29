package com.dfy.kx;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.InetAddress;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 多厂商 DoH 解析 + 边缘节点优选（2026-12-27 深夜重构：健康 IP 池 + 坏节点秒踢）。
 *
 * 旧版的坑（实测导致播放卡死）：
 *  - 只挑「1 个」IP 塞进缓存锁 15 分钟；一旦 speedPick 矬子里拔将军选了个
 *    rate=0.1（每秒 100 字节）的死节点，15 分钟内每个分片都先拿它白等 12~20 秒超时！
 *  - prefetch 每次强测（忽略 TTL），日志里同一 host 18 秒重测换 IP 3 次，来回横跳；
 *  - 每次探测 connect 超时 + TLS 握手超时 + read 超时各算一份，一次 probe 固定耗 3.9 秒。
 *
 * 现在的规则：
 *  - 保留「按吞吐排序的可用 IP 列表」（最多 8 个），不再独押单个 IP；
 *  - 探测有硬总预算（resolve ≤1.0s，speedPick ≤2.2s，FastNet 内部按 deadline 强制掐断）；
 *  - 选中的节点必须真正拉到 ≥8KB 数据且速度 ≥30KB/s 才算健康；全都不达标时缩短 TTL 尽快重测；
 *  - markBad(host, ip)：下载/对冲失败可立即把该 IP 拉黑 90 秒并剔除出列表，坏节点不再锁 15 分钟；
 *  - 列表只供参考不阻塞：candidates() 永远立刻返回当前可用候选，后台异步刷新，TTL 4 分钟。
 */
public class DnsPick {

    static final String[] DOH = new String[]{
            "https://dns.alidns.com/resolve?name=%s&type=A",        // 阿里（国内最快）
            "https://doh.pub/dns-query?name=%s&type=A",             // 腾讯 DNSPod
            "https://doh.360.cn/resolve?name=%s&type=A",            // 360
            "https://cloudflare-dns.com/dns-query?name=%s&type=A",  // Cloudflare
            "https://dns.google/resolve?name=%s&type=A",            // Google
            "https://dns.quad9.net/dns-query?name=%s&type=A",       // Quad9
    };

    static final long TTL = 4 * 60 * 1000L;          // 优选列表 4 分钟刷新一次
    static final long POOR_TTL = 45 * 1000L;         // 全节点都偏慢时的短 TTL
    static final long BAD_TTL = 90 * 1000L;          // 失败 IP 拉黑 90 秒
    static final long FORCE_MIN_GAP = 45 * 1000L;    // 强制重测最小间隔（防横跳）
    static final int PROBE_MAX = 10;                 // 最多实测 10 个候选 IP（好节点常排在 6 以后）

    static final ConcurrentHashMap<String, List<String>> BEST_LIST = new ConcurrentHashMap<String, List<String>>();
    /** host -> 优选列表过期时间点（毫秒）。过期前 candidates() 不再触发重测。 */
    static final ConcurrentHashMap<String, Long> EXPIRE = new ConcurrentHashMap<String, Long>();
    static final ConcurrentHashMap<String, Long> LAST_TRY = new ConcurrentHashMap<String, Long>();
    static final ConcurrentHashMap<String, Long> LAST_FORCE = new ConcurrentHashMap<String, Long>();
    static final ConcurrentHashMap<String, ConcurrentHashMap<String, Long>> BAD =
            new ConcurrentHashMap<String, ConcurrentHashMap<String, Long>>();
    /** host -> 解析出的 IP 列表缓存（DNS 记录 10 分钟有效，避免每次探测都重跑 DoH） */
    static final ConcurrentHashMap<String, List<String>> DNS_CACHE = new ConcurrentHashMap<String, List<String>>();
    static final ConcurrentHashMap<String, Long> DNS_TS = new ConcurrentHashMap<String, Long>();

    static final Object LOCKS = new Object();
    static final Set<String> PROBING = Collections.synchronizedSet(new java.util.HashSet<String>());
    static final ExecutorService BG = Executors.newCachedThreadPool(new java.util.concurrent.ThreadFactory() {
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "kx-dnspick-bg");
            t.setDaemon(true);
            return t;
        }
    });

    static boolean isIp(String host) {
        return host != null && host.matches("\\d+\\.\\d+\\.\\d+\\.\\d+");
    }

    static boolean isBad(String host, String ip) {
        if (ip == null) return false;
        ConcurrentHashMap<String, Long> m = BAD.get(host);
        if (m == null) return false;
        Long exp = m.get(ip);
        if (exp == null) return false;
        if (System.currentTimeMillis() > exp) { m.remove(ip); return false; }
        return true;
    }

    /** 下载/播放发现某 IP 连不上或过慢时调用：立即拉黑并剔除出优选列表 */
    public static void markBad(String url, String ip) {
        try {
            if (ip == null || ip.length() == 0) return;
            String host = new URL(url).getHost();
            if (host == null || isIp(host)) return;
            ConcurrentHashMap<String, Long> m = BAD.get(host);
            if (m == null) { m = new ConcurrentHashMap<String, Long>(); BAD.putIfAbsent(host, m); m = BAD.get(host); }
            m.put(ip, System.currentTimeMillis() + BAD_TTL);

            List<String> cur = BEST_LIST.get(host);
            boolean emptied = false;
            if (cur != null && cur.contains(ip)) {
                List<String> next = new ArrayList<String>(cur);
                next.remove(ip);
                BEST_LIST.put(host, next);
                emptied = next.isEmpty();
            }
            // 优选列表被踢空了：后台尽快重测一次（限流，别每个分片都触发）
            Long lt = LAST_TRY.get(host);
            long now = System.currentTimeMillis();
            if (emptied && (lt == null || now - lt > 15000L)) {
                reprobeAsync(url, null);
            }
        } catch (Throwable t) {}
    }

    public static String reprobe(String url, String referer) {
        try {
            String host = new URL(url).getHost();
            if (host == null || host.length() == 0 || isIp(host)) return null;
            return probeNow(host, url, referer);
        } catch (Throwable t) { return null; }
    }

    public static void reprobeAsync(String url, String referer) {
        submitProbe(url, referer, false);
    }

    /** 强制重测（仍受 FORCE_MIN_GAP 限流，杜绝 18 秒换 3 次 IP 的横跳） */
    public static void reprobeAsyncForce(String url, String referer) {
        submitProbe(url, referer, true);
    }

    static void submitProbe(final String url, final String referer, boolean force) {
        try {
            final String host = new URL(url).getHost();
            if (host == null || host.length() == 0 || isIp(host)) return;
            long now = System.currentTimeMillis();
            if (PROBING.contains(host)) return;
            Long lt = LAST_TRY.get(host);
            if (force) {
                Long lf = LAST_FORCE.get(host);
                if (lf != null && now - lf < FORCE_MIN_GAP) return;
            } else if (lt != null && now - lt < 8000L && BEST_LIST.containsKey(host)) {
                // 非强制：已有优选结果且 8 秒内刚试过就不再重复堆后台探测任务
                return;
            }
            PROBING.add(host);
            BG.submit(new Runnable() {
                public void run() {
                    try { probeNow(host, url, referer); }
                    catch (Throwable t) {}
                    finally { PROBING.remove(host); }
                }
            });
        } catch (Throwable t) {}
    }

    static String probeNow(String host, String url, String referer) {
        synchronized (lockFor(host)) {
            long now = System.currentTimeMillis();
            Long exp = EXPIRE.get(host);
            List<String> exist = BEST_LIST.get(host);
            if (exp != null && exist != null && !exist.isEmpty() && now < exp) return exist.get(0);
            LAST_TRY.put(host, now);
            long t0 = System.currentTimeMillis();
            List<String> ips = resolve(host);
            List<String> clean = new ArrayList<String>();
            for (String ip : ips) if (!isBad(host, ip)) clean.add(ip);
            if (clean.isEmpty()) {
                EXPIRE.put(host, now + 30000L);
                return null;
            }
            List<String[]> ranked = speedPick(url, referer, clean);
            List<String> good = new ArrayList<String>();
            for (String[] r : ranked) good.add(r[0]);
            if (good.isEmpty()) good.add(clean.get(0));   // 全失败保底留系统第一个，靠 markBad 兜着
            BEST_LIST.put(host, good);
            // 最快节点若不到 80 KB/s 说明整体链路偏差，只缓存 45 秒就重测；否则正常缓存 4 分钟
            boolean poor = ranked.isEmpty() || Double.parseDouble(ranked.get(0)[1]) < 80.0;
            EXPIRE.put(host, now + (poor ? POOR_TTL : TTL));
            LAST_FORCE.put(host, now);
            String topRate = ranked.isEmpty() ? "0" : ranked.get(0)[1];
            Log.i("dnsPick " + host + " -> " + good.size() + "/" + clean.size() + " ok, top="
                    + good.get(0) + " (" + topRate + " KB/s), " + (System.currentTimeMillis() - t0) + "ms");
            return good.get(0);
        }
    }

    private static final ConcurrentHashMap<String, Object> HLOCKS = new ConcurrentHashMap<String, Object>();
    static Object lockFor(String h) {
        Object n = new Object();
        Object p = HLOCKS.putIfAbsent(h, n);
        return p == null ? n : p;
    }

    public static void clear() {
        BEST_LIST.clear(); EXPIRE.clear(); LAST_TRY.clear(); LAST_FORCE.clear();
        BAD.clear(); DNS_CACHE.clear(); DNS_TS.clear(); PROBING.clear();
    }

    /** 兼容旧接口：返回当前最优 IP（没测好返回 null，绝不阻塞） */
    public static String best(String url, String referer) {
        List<String> l = candidates(url, referer);
        return l.isEmpty() ? null : l.get(0);
    }

    /**
     * 给 URL 返回「按优先级排好序、剔除拉黑 IP 的候选 IP 列表」（非阻塞）。
     * 第一项是实测最快的 IP（未测出前为系统 DNS 结果），末尾补系统 DNS 其余 IP 兜底。
     */
    public static List<String> candidates(String url, String referer) {
        List<String> out = new ArrayList<String>();
        try {
            String host = new URL(url).getHost();
            if (host == null || host.length() == 0 || isIp(host)) return out;
            List<String> best = BEST_LIST.get(host);
            Long exp = EXPIRE.get(host);
            long now = System.currentTimeMillis();
            if (exp == null || now >= exp || best == null || best.isEmpty()) {
                // 异步后台去测，本次先用现有结果立刻连，不让分片等探测
                submitProbe(url, referer, false);
            }
            if (best != null) {
                for (String ip : best) if (!isBad(host, ip) && !out.contains(ip)) out.add(ip);
            }
            // 系统 DNS 的解析结果作为后备也放进来（对冲通道可用）
            List<String> sys = resolveCachedSys(host);
            for (String ip : sys) if (!isBad(host, ip) && !out.contains(ip)) out.add(ip);
        } catch (Throwable t) {}
        return out;
    }

    static List<String> resolveCachedSys(String host) {
        Long dt = DNS_TS.get(host);
        List<String> cached = DNS_CACHE.get(host);
        if (cached != null && dt != null && System.currentTimeMillis() - dt < 10 * 60 * 1000L) return cached;
        List<String> sys = new ArrayList<String>();
        try {
            for (InetAddress a : InetAddress.getAllByName(host)) {
                if (a instanceof java.net.Inet4Address && !sys.contains(a.getHostAddress())) sys.add(a.getHostAddress());
            }
        } catch (Throwable t) {}
        if (!sys.isEmpty()) { DNS_CACHE.put(host, sys); DNS_TS.put(host, System.currentTimeMillis()); }
        return sys;
    }

    /** 系统 DNS + DoH 一起问（1.0s 硬预算，国内三家 DoH 几百毫秒就回，国外超时不傻等） */
    static List<String> resolve(String host) {
        final Set<String> ips = Collections.synchronizedSet(new LinkedHashSet<String>(resolveCachedSys(host)));
        ExecutorService ex = Executors.newFixedThreadPool(3, new java.util.concurrent.ThreadFactory() {
            public Thread newThread(Runnable r) { Thread t = new Thread(r, "kx-doh"); t.setDaemon(true); return t; }
        });
        java.util.concurrent.CompletionService<JSONArray> cs =
                new java.util.concurrent.ExecutorCompletionService<JSONArray>(ex);
        try {
            // 只查国内可达的 3 家 DoH，境外 DoH 在普通宽带下经常直接超时且给出的 CDN 节点偏海外
            for (int i = 0; i < 3; i++) {
                final String tpl = DOH[i];
                cs.submit(new java.util.concurrent.Callable<JSONArray>() {
                    public JSONArray call() {
                        try {
                            String u = String.format(tpl, host);
                            Net.Resp r = Net.get(u, null, null, 0, 1200);
                            if (!r.ok() || r.body == null) return null;
                            return new JSONObject(r.text()).optJSONArray("Answer");
                        } catch (Throwable t) { return null; }
                    }
                });
            }
            long deadline = System.currentTimeMillis() + 1000L;
            int got = 0;
            while (got < 3) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) break;
                java.util.concurrent.Future<JSONArray> f;
                try { f = cs.poll(left, java.util.concurrent.TimeUnit.MILLISECONDS); }
                catch (InterruptedException ie) { break; }
                if (f == null) break;
                got++;
                try {
                    JSONArray ans = f.get();
                    if (ans == null) continue;
                    for (int i = 0; i < ans.length(); i++) {
                        JSONObject a = ans.optJSONObject(i);
                        if (a == null || a.optInt("type") != 1) continue;
                        String d = a.optString("data", "");
                        if (d.matches("\\d+\\.\\d+\\.\\d+\\.\\d+") && !ips.contains(d)) ips.add(d);
                    }
                } catch (Throwable t) {}
            }
        } finally {
            ex.shutdownNow();
        }
        List<String> all = new ArrayList<String>(ips);
        DNS_CACHE.put(host, all); DNS_TS.put(host, System.currentTimeMillis());
        return all;
    }

    /**
     * 实测候选 IP 吞吐：返回按真实 KB/s 降序排列的 String[]{ip, kbps}。
     * 用 FastNet 拉 128KB，带 2.2s 硬总预算（不再 connect/TLS/read 各算 2 秒拖成 3.9 秒）。
     */
    static List<String[]> speedPick(String url, String referer, final List<String> ips) {
        final List<String[]> out = Collections.synchronizedList(new ArrayList<String[]>());
        int n = Math.min(ips.size(), PROBE_MAX);
        ExecutorService ex = Executors.newFixedThreadPool(Math.max(1, n), new java.util.concurrent.ThreadFactory() {
            public Thread newThread(Runnable r) { Thread t = new Thread(r, "kx-speedpick"); t.setDaemon(true); return t; }
        });
        List<java.util.concurrent.Future<?>> futs = new ArrayList<java.util.concurrent.Future<?>>();
        final long deadline = System.currentTimeMillis() + 2300L;
        try {
            for (int i = 0; i < n; i++) {
                final String ip = ips.get(i);
                futs.add(ex.submit(new Runnable() {
                    public void run() {
                        long t0 = System.currentTimeMillis();
                        Net.Resp r = FastNet.fetch(url, ip, referer, "bytes=0-131071", 1200, 1500, 2100);
                        long ms = Math.max(1, System.currentTimeMillis() - t0);
                        if ((r.code == 200 || r.code == 206) && r.body != null && r.body.length >= 8192) {
                            double kbps = r.body.length / 1024.0 / (ms / 1000.0);
                            if (kbps >= 30.0) out.add(new String[]{ip, String.format("%.1f", kbps)});
                        }
                    }
                }));
            }
            long end = deadline;
            for (java.util.concurrent.Future<?> f : futs) {
                long left = end - System.currentTimeMillis();
                if (left <= 0) break;
                try { f.get(left, java.util.concurrent.TimeUnit.MILLISECONDS); } catch (Throwable t) {}
            }
        } finally {
            ex.shutdownNow();
        }
        Collections.sort(out, new Comparator<String[]>() {
            public int compare(String[] a, String[] b) {
                return Double.compare(Double.parseDouble(b[1]), Double.parseDouble(a[1]));
            }
        });
        // 去掉耗时装饰，返回干净的 [ip, kbps]
        List<String[]> res = new ArrayList<String[]>();
        for (String[] s : out) res.add(new String[]{s[0], s[1]});
        return res;
    }
}
