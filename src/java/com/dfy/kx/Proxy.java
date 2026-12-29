package com.dfy.kx;

import java.net.URL;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * m3u8 改写 + 分片代理（2026-12-27 深夜重构：滑动窗口预取 + 单分片共享 + 慢片对冲）。
 *
 * 治的顽疾：
 *  1. 旧版 prefetch 每次只预清单「前 22 片」——历史续播/看过 2 分钟后，后台 10 个线程
 *     还在拉没人看的开头旧片，真正要播的分片全靠 hls.js 单连接串行现拉，必卡。
 *     → 现在维护「当前播放分片下标 curIdx」（hls.js / 电视每请求一个分片就推进），
 *       预取窗口永远跟着播放位置往后滚（[curIdx, curIdx+26)），跳位置立即丢弃落后旧任务。
 *  2. 旧版锁只等 350ms，等不到就自己再拉一份 → 同一分片两三条连接互抢带宽，一起超时。
 *     → 现在全局 FLIGHT 共享同一个下载任务，后到者直接等结果，绝不重复回源抢带宽。
 *  3. 慢源单片 110KB/s 要下十几秒，干等必卡 → 3.5 秒没下完自动发起「对冲通道」
 *     （换备用优选 IP / 系统 DNS 同时拉同一片），谁先完整下完用谁，输家立刻 close socket。
 *  4. 旧 FastNet 无连接池、超时一刀切 → 全部走带 Keep-Alive 池的新 FastNet，
 *     下载失败即时 DnsPick.markBad 拉黑坏 IP。
 */
public class Proxy {

    static final LinkedHashMap<String, byte[]> CACHE =
        new LinkedHashMap<String, byte[]>(64, 0.75f, true);

    static final AtomicLong cacheBytes = new AtomicLong(0);
    static final long CACHE_MAX = 64L * 1024 * 1024;   // 热分片内存缓存扩到 64MB（桌面/手机都宽裕）

    static void putCache(String url, byte[] b) {
        if (b == null || b.length == 0 || b.length > 8 * 1024 * 1024) return;
        boolean isList = b.length > 8 && b[0] == '#' && b[1] == 'E' && b[2] == 'X' && b[3] == 'T';
        if (isList) { putPl(url, b); return; }
        synchronized (CACHE) {
            if (CACHE.containsKey(url)) return;
            CACHE.put(url, b);
            cacheBytes.addAndGet(b.length);
            evictLocked();
        }
        DiskCache.put(url, b);
    }

    static byte[] getCache(String url) {
        synchronized (CACHE) {
            byte[] b = CACHE.get(url);
            if (b != null) return b;
        }
        byte[] d = DiskCache.get(url);
        if (d != null && d.length > 0) {
            if (d.length <= 8 * 1024 * 1024) {
                synchronized (CACHE) {
                    if (!CACHE.containsKey(url)) {
                        CACHE.put(url, d);
                        cacheBytes.addAndGet(d.length);
                        evictLocked();
                    }
                }
            }
            return d;
        }
        return null;
    }

    static void evictLocked() {
        Iterator<Map.Entry<String, byte[]>> it = CACHE.entrySet().iterator();
        while (cacheBytes.get() > CACHE_MAX && it.hasNext()) {
            Map.Entry<String, byte[]> e = it.next();
            cacheBytes.addAndGet(-e.getValue().length);
            it.remove();
        }
    }

    public static String abs(String base, String rel) {
        if (rel == null) return "";
        rel = rel.trim();
        if (rel.startsWith("http://") || rel.startsWith("https://")) return rel;
        try {
            URL b = new URL(base);
            if (rel.startsWith("//")) return b.getProtocol() + ":" + rel;
            if (rel.startsWith("/")) {
                int p = base.indexOf("//") + 2;
                int s = base.indexOf('/', p);
                String host = (s < 0) ? base : base.substring(0, s);
                return host + rel;
            }
            String dir = base.substring(0, base.lastIndexOf('/') + 1);
            return dir + rel;
        } catch (Throwable t) {
            return rel;
        }
    }

    static String p(String u, String referer) {
        return "/proxy?u=" + Sources.enc(u) + "&r=" + Sources.enc(referer == null ? "" : referer);
    }

    public static String rewrite(String text, String baseUrl, String referer) {
        StringBuilder out = new StringBuilder(text.length() + 2048);
        String[] lines = text.replace("\r\n", "\n").split("\n");
        for (int i = 0; i < lines.length; i++) {
            String raw = lines[i];
            String ln = raw.trim();
            if (ln.length() == 0) { out.append(raw).append('\n'); continue; }
            if (ln.startsWith("#")) {
                String l2 = ln;
                if (l2.indexOf("URI=\"") >= 0) {
                    StringBuilder sb = new StringBuilder();
                    int p = 0;
                    while (true) {
                        int a = l2.indexOf("URI=\"", p);
                        if (a < 0) { sb.append(l2.substring(p)); break; }
                        int b = l2.indexOf('"', a + 5);
                        if (b < 0) { sb.append(l2.substring(p)); break; }
                        String uri = l2.substring(a + 5, b);
                        sb.append(l2.substring(p, a)).append("URI=\"")
                          .append(p(abs(baseUrl, uri), referer)).append('"');
                        p = b + 1;
                    }
                    out.append(sb).append('\n');
                } else {
                    out.append(l2).append('\n');
                }
                continue;
            }
            out.append(p(abs(baseUrl, ln), referer)).append('\n');
        }
        return out.toString();
    }

    public static String extractM3u8(String html, String baseUrl) {
        if (html == null) return null;
        java.util.regex.Pattern[] ps = new java.util.regex.Pattern[] {
            java.util.regex.Pattern.compile("(?:const|var|let)\\s+(?:url|vid|videoUrl|src)\\s*=\\s*[\"']([^\"']+)[\"']"),
            java.util.regex.Pattern.compile("[\"']([^\"'\\s]*?\\.m3u8[^\"'\\s]*)[\"']"),
        };
        for (java.util.regex.Pattern p : ps) {
            java.util.regex.Matcher m = p.matcher(html);
            while (m.find()) {
                String cand = m.group(1);
                if (cand == null) continue;
                cand = cand.trim();
                if (cand.length() < 5) continue;
                if (cand.startsWith("data:") || cand.startsWith("blob:")) continue;
                if (cand.indexOf(".m3u8") < 0) continue;
                return abs(baseUrl, cand);
            }
        }
        return null;
    }

    public static String fetchPlaylist(String url, String referer) {
        byte[] b = fetchShared(url, referer, 15000);
        if (b != null && b.length > 0) {
            String full = new String(b).trim();
            if (full.startsWith("#EXTM3U")) return rewrite(full, url, referer);
            if (url.indexOf(".m3u8") < 0 && full.startsWith("<")) {
                String inner = extractM3u8(full, url);
                if (inner != null && !inner.equals(url)) {
                    byte[] b2 = fetchShared(inner, referer, 12000);
                    if (b2 != null && new String(b2).trim().startsWith("#EXTM3U")) {
                        return rewrite(new String(b2).trim(), inner, referer);
                    }
                }
            }
        }
        if (url.indexOf(".m3u8") < 0) {
            String alt = url.endsWith("/") ? (url + "index.m3u8") : (url + "/index.m3u8");
            byte[] ba = fetchShared(alt, referer, 12000);
            if (ba != null && new String(ba).trim().startsWith("#EXTM3U")) {
                return rewrite(new String(ba).trim(), alt, referer);
            }
        }
        Log.w("playlist fail " + url);
        return null;
    }

    public static List<String> segUrls(String playlist, String baseUrl) {
        List<String> out = new ArrayList<String>();
        String[] lines = playlist.split("\n");
        for (String raw : lines) {
            String ln = raw.trim();
            if (ln.length() == 0 || ln.startsWith("#") || ln.startsWith("/proxy?")) continue;
            out.add(abs(baseUrl, ln));
        }
        return out;
    }

    public static List<String> variantUrls(String playlist, String baseUrl) {
        List<String> out = new ArrayList<String>();
        if (playlist == null) return out;
        String[] lines = playlist.replace("\r\n", "\n").split("\n");
        for (int i = 0; i < lines.length; i++) {
            String ln = lines[i].trim();
            if (ln.startsWith("#EXT-X-STREAM-INF")) {
                for (int j = i + 1; j < lines.length; j++) {
                    String u = lines[j].trim();
                    if (u.length() == 0) continue;
                    if (u.startsWith("#")) break;
                    out.add(abs(baseUrl, u));
                    break;
                }
            }
        }
        return out;
    }

    public static String firstVariant(String playlist, String baseUrl) {
        if (playlist == null) return null;
        String[] lines = playlist.replace("\r\n", "\n").split("\n");
        for (String raw : lines) {
            String ln = raw.trim();
            if (ln.length() == 0 || ln.startsWith("#")) continue;
            return abs(baseUrl, ln);
        }
        return null;
    }

    // =========================================================================
    // 滑动窗口预取（跟着当前播放位置走，只预当前点之后的片）
    // =========================================================================

    static final int WINDOW = 26;          // 预取窗口片数（约 2 分钟正片存粮）
    static final int PRE_THREADS = 14;     // 预取并发数（源站单连接限速，靠多连接叠带宽）

    static final class PlTrack {
        String url;
        volatile String ref;
        volatile List<String> segs;
        volatile long lastPrefillAt;
        volatile int curIdx = 0;
        volatile long touch;
    }

    static final Map<String, PlTrack> TRACKS = new ConcurrentHashMap<String, PlTrack>();
    static final Map<String, String> SEG2PL = new ConcurrentHashMap<String, String>();
    static final Map<String, Integer> IDX_OF_SEG = new ConcurrentHashMap<String, Integer>();

    static final class PreTask implements Comparable<PreTask> {
        final int prio;
        final long seq;
        final String segUrl;
        final String plUrl;
        final String ref;
        PreTask(int prio, long seq, String segUrl, String plUrl, String ref) {
            this.prio = prio; this.seq = seq; this.segUrl = segUrl; this.plUrl = plUrl; this.ref = ref;
        }
        public int compareTo(PreTask o) {
            if (prio != o.prio) return Integer.compare(prio, o.prio);
            return Long.compare(seq, o.seq);
        }
    }

    static final PriorityBlockingQueue<PreTask> PQ = new PriorityBlockingQueue<PreTask>(256);
    static final Set<String> QUEUED = java.util.Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    static final Map<String, Long> PRE_FAIL_TS = new ConcurrentHashMap<String, Long>();
    static final AtomicLong SEQ = new AtomicLong();

    static {
        for (int i = 0; i < PRE_THREADS; i++) {
            final int id = i;
            Thread t = new Thread(new Runnable() {
                public void run() { preLoop(id); }
            }, "kx-prefetch-" + i);
            t.setDaemon(true);
            t.start();
        }
    }

    static void preLoop(int id) {
        while (true) {
            try {
                PreTask t = PQ.take();
                try {
                    byte[] hit = getCache(t.segUrl);
                    if (hit != null) continue;
                    Long ft = PRE_FAIL_TS.get(t.segUrl);
                    if (ft != null && System.currentTimeMillis() < ft) continue;
                    PlTrack pl = TRACKS.get(t.plUrl);
                    // 取出来时若该分片已经远远落后于当前播放位置，跳过不拉，省带宽给当前位置
                    if (pl != null && t.prio < pl.curIdx - 2) continue;
                    byte[] b = fetchShared(t.segUrl, t.ref, 24000);
                    if (b == null || b.length == 0) PRE_FAIL_TS.put(t.segUrl, System.currentTimeMillis() + 45000L);
                } catch (Throwable t2) {
                    PRE_FAIL_TS.put(t.segUrl, System.currentTimeMillis() + 45000L);
                } finally {
                    QUEUED.remove(t.segUrl);
                }
            } catch (InterruptedException ie) {
                return;
            } catch (Throwable t) {}
        }
    }

    /** 媒体清单下发时登记分片索引，并立刻按当前位置（默认 0）预取第一窗口 */
    public static void registerPlaylist(String m3u8Url, String text, String ref) {
        if (m3u8Url == null || text == null || text.indexOf("#EXTINF") < 0) return;
        List<String> segs = segUrls(text, m3u8Url);
        if (segs.isEmpty()) return;
        PlTrack pl = TRACKS.get(m3u8Url);
        boolean isNew = (pl == null);
        if (isNew) {
            pl = new PlTrack();
            pl.url = m3u8Url;
            pl.curIdx = 0;
            TRACKS.put(m3u8Url, pl);
        }
        pl.ref = ref;
        pl.segs = segs;
        pl.touch = System.currentTimeMillis();
        for (int i = 0; i < segs.size(); i++) {
            String u = segs.get(i);
            SEG2PL.put(u, m3u8Url);
            IDX_OF_SEG.put(u, i);
        }
        if (TRACKS.size() > 16) cleanupTracks();
        submitWindow(pl, pl.curIdx);
    }

    static void cleanupTracks() {
        List<PlTrack> all = new ArrayList<PlTrack>(TRACKS.values());
        java.util.Collections.sort(all, new java.util.Comparator<PlTrack>() {
            public int compare(PlTrack a, PlTrack b) { return Long.compare(a.touch, b.touch); }
        });
        int kill = all.size() - 8;
        for (int i = 0; i < kill && i < all.size(); i++) {
            PlTrack p = all.get(i);
            TRACKS.remove(p.url);
            for (String u : p.segs) { SEG2PL.remove(u); IDX_OF_SEG.remove(u); }
        }
    }

    /** 播放器/电视每请求一个分片就调：推进播放位置游标，并把预取窗口往后推 */
    public static void noteSeg(String u, String ref) {
        String plUrl = SEG2PL.get(u);
        if (plUrl == null) return;
        PlTrack pl = TRACKS.get(plUrl);
        if (pl == null) return;
        Integer idxObj = IDX_OF_SEG.get(u);
        int idx = (idxObj != null) ? idxObj : pl.curIdx;
        if (ref != null && ref.length() > 0) pl.ref = ref;
        pl.touch = System.currentTimeMillis();
        int old = pl.curIdx;
        pl.curIdx = idx;
        long now = System.currentTimeMillis();
        // 位置变了，或者距上次提交窗口超过 2 秒（防止卡顿停在某片时窗口没续上）就补一轮窗口
        if (idx != old || now - pl.lastPrefillAt > 2000L) {
            submitWindow(pl, idx);
        }
    }

    static void submitWindow(PlTrack pl, int center) {
        pl.lastPrefillAt = System.currentTimeMillis();
        List<String> segs = pl.segs;
        if (segs == null || segs.isEmpty()) return;
        int from = Math.max(0, Math.min(center, segs.size() - 1));
        int to = Math.min(segs.size(), from + WINDOW);

        // 丢弃队列里所有落后于当前播放位置的待跑任务（再也不给旧片让位/抢带宽）
        if (!PQ.isEmpty()) {
            for (PreTask t : PQ) {
                if (t.plUrl.equals(pl.url) && t.prio < from) {
                    if (PQ.remove(t)) QUEUED.remove(t.segUrl);
                }
            }
        }
        long now = System.currentTimeMillis();
        for (int i = from; i < to; i++) {
            if (PQ.size() > 180) break;
            String u = segs.get(i);
            if (getCache(u) != null || FLIGHT.containsKey(u) || QUEUED.contains(u)) continue;
            Long ft = PRE_FAIL_TS.get(u);
            if (ft != null && now < ft) continue;
            if (QUEUED.add(u)) PQ.offer(new PreTask(i, SEQ.incrementAndGet(), u, pl.url, pl.ref));
        }
    }

    /** 兼容旧签名：外部若只传了分片列表，也按窗口方式预取 */
    public static void prefetch(List<String> urls, final String referer, int n) {
        if (urls == null || urls.isEmpty()) return;
        int cnt = Math.min(Math.max(n, WINDOW), urls.size());
        for (int i = 0; i < cnt; i++) {
            String u = urls.get(i);
            if (getCache(u) != null || QUEUED.contains(u) || FLIGHT.containsKey(u)) continue;
            if (QUEUED.add(u)) {
                PQ.offer(new PreTask(i, SEQ.incrementAndGet(), u, "__raw__", referer == null ? "" : referer));
            }
        }
    }

    // =========================================================================
    // 单分片全局共享 + 慢片对冲下载
    // =========================================================================

    static final ConcurrentHashMap<String, CompletableFuture<byte[]>> FLIGHT =
            new ConcurrentHashMap<String, CompletableFuture<byte[]>>();
    static final ExecutorService DL_EXEC = Executors.newCachedThreadPool(new java.util.concurrent.ThreadFactory() {
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "kx-seg-dl");
            t.setDaemon(true);
            return t;
        }
    });

    /** 清单内存缓存（60s TTL）：带 sign 的清单过期后自动失效，不会像旧版那样永久拿旧清单 */
    static final ConcurrentHashMap<String, byte[]> PL = new ConcurrentHashMap<String, byte[]>();
    static final ConcurrentHashMap<String, Long> PL_TS = new ConcurrentHashMap<String, Long>();

    static byte[] getPl(String url) {
        byte[] b = PL.get(url);
        Long t = PL_TS.get(url);
        if (b != null && t != null && System.currentTimeMillis() - t < 60000L) return b;
        if (b != null) { PL.remove(url); PL_TS.remove(url); }
        return null;
    }

    static void putPl(String url, byte[] b) {
        if (PL.size() > 300) { PL.clear(); PL_TS.clear(); }
        PL.put(url, b);
        PL_TS.put(url, System.currentTimeMillis());
    }

    public static byte[] fetchOnce(String url, String referer, int timeout) {
        return fetchShared(url, referer, timeout);
    }

    /**
     * 取分片/清单的统一入口：
     *  - 命中内存/磁盘缓存立即返回；
     *  - 同一 URL 全局只有一个真实回源任务（FLIGHT 里的 CompletableFuture），后到者等结果；
     *  - 回源内部跑对冲：主力 3.5s 未下完自动起第二通道（备用优选 IP / 系统 DNS）并发拉，
     *    7.5s 还没出再补第三通道；谁先完整下完用谁，其余立即 close socket 停止下载。
     */
    public static byte[] fetchShared(final String url, final String referer, final int timeoutMs) {
        byte[] c = getCache(url);
        if (c != null) return c;
        byte[] pl = getPl(url);
        if (pl != null) return pl;

        CompletableFuture<byte[]> f = FLIGHT.get(url);
        if (f == null) {
            final CompletableFuture<byte[]> nf = new CompletableFuture<byte[]>();
            CompletableFuture<byte[]> exist = FLIGHT.putIfAbsent(url, nf);
            if (exist == null) {
                f = nf;
                DL_EXEC.submit(new Runnable() {
                    public void run() {
                        try {
                            byte[] b = hedgedFetch(url, referer == null ? "" : referer);
                            if (b != null && b.length > 0) {
                                boolean isList = b.length > 8 && b[0] == '#' && b[1] == 'E' && b[2] == 'X' && b[3] == 'T';
                                if (isList) putPl(url, b); else putCache(url, b);
                                nf.complete(b);
                            } else {
                                nf.complete(null);
                            }
                        } catch (Throwable t) {
                            nf.complete(null);
                        } finally {
                            FLIGHT.remove(url, nf);
                        }
                    }
                });
            } else {
                f = exist;
            }
        }
        try {
            long waitMs = Math.max(3000L, Math.min(timeoutMs, 30000L));
            return f.get(waitMs, TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            return null;
        }
    }

    private static final class Chan {
        final FastNet.Ctl ctl = new FastNet.Ctl();
        final String ip;
        volatile boolean done;
        volatile Net.Resp result;
        Chan(String ip) { this.ip = ip; }
    }

    private static Net.Resp runHttp(String url, String ip, String ref, int connMs, int idleMs, int totalMs, FastNet.Ctl ctl) {
        Net.Resp r = FastNet.fetch(url, ip, ref, null, connMs, idleMs, totalMs, ctl);
        // FastNet 的 ip=null 表示按域名走系统 DNS；若整片超时/失败且不是被对冲取消，再退标准栈补一次机会
        if (!r.ok() && (ctl == null || !ctl.cancelled)) {
            return Net.get(url, ref == null ? "" : ref, null, 0, Math.min(idleMs, 4500));
        }
        return r;
    }

    private static java.util.concurrent.Callable<Chan> chanTask(final String url, final String ref, final Chan ch,
                                                                final int connMs, final int idleMs, final int totalMs) {
        return new java.util.concurrent.Callable<Chan>() {
            public Chan call() {
                ch.result = runHttp(url, ch.ip, ref, connMs, idleMs, totalMs, ch.ctl);
                ch.done = true;
                return ch;
            }
        };
    }

    private static byte[] hedgedFetch(String url, String ref) {
        List<String> ips = DnsPick.candidates(url, ref);
        // 去重候选序列：优选 IP 在前，null（系统 DNS 直连）兜底
        final List<String> seq = new ArrayList<String>();
        for (String ip : ips) if (!seq.contains(ip)) seq.add(ip);
        if (!seq.contains(null)) seq.add(null);

        String ipA = seq.get(0);
        String ipB = seq.size() > 1 ? seq.get(1) : null;
        if (ipB != null && ipB.equals(ipA)) ipB = null;
        // 第三通道挑一个 A、B 都没用过的候选 IP（没有则不启 C）
        String ipC = null;
        for (String cand : seq) {
            boolean used = (cand == null && (ipA == null || ipB == null))
                    || (cand != null && (cand.equals(ipA) || cand.equals(ipB)));
            if (!used) { ipC = cand; break; }
        }

        final List<Chan> chans = new ArrayList<Chan>();
        ExecutorCompletionService<Chan> cs = new ExecutorCompletionService<Chan>(DL_EXEC);
        long start = System.currentTimeMillis();
        final long endAll = start + 24000L;
        int running = 0;

        try {
            Chan a = new Chan(ipA);
            chans.add(a); running++;
            cs.submit(chanTask(url, ref, a, 4000, 6000, 14000));

            boolean bStarted = false, cStarted = false;
            while (System.currentTimeMillis() < endAll) {
                long now = System.currentTimeMillis();
                if (!bStarted && now - start >= 3500L) {
                    bStarted = true;
                    Chan b = new Chan(ipB);
                    chans.add(b); running++;
                    cs.submit(chanTask(url, ref, b, 3500, 5500, 13000));
                }
                if (!cStarted && ipC != null && now - start >= 8000L) {
                    cStarted = true;
                    Chan c = new Chan(ipC);
                    chans.add(c); running++;
                    cs.submit(chanTask(url, ref, c, 3500, 5000, 12000));
                }

                long nextWake = endAll;
                if (!bStarted) nextWake = Math.min(nextWake, start + 3500L);
                if (!cStarted && ipC != null) nextWake = Math.min(nextWake, start + 8000L);
                long waitMs = Math.max(50L, nextWake - System.currentTimeMillis());
                Future<Chan> doneF = cs.poll(waitMs, TimeUnit.MILLISECONDS);
                if (doneF == null) continue;   // 到点醒来：检查是否要发起对冲或已超时
                Chan done = doneF.get();
                running--;
                Net.Resp r = done.result;
                if (r != null && r.ok() && r.body != null && r.body.length > 0) {
                    for (Chan c0 : chans) if (c0 != done && !c0.done) { try { c0.ctl.cancel(); } catch (Throwable ignored) {} }
                    return r.body;
                }
                // 该通道失败：若是优选 IP 立即记坏拉黑 90 秒；若已无在跑通道，立刻提前触发下一条对冲（不干等计时器）
                if (done.ip != null) DnsPick.markBad(url, done.ip);
                if (running == 0) {
                    if (!bStarted) start = Math.min(start, now - 3600L);
                    else if (!cStarted && ipC != null) start = Math.min(start, now - 8100L);
                }
            }
        } catch (Throwable t) {
        } finally {
            for (Chan c0 : chans) {
                try { if (!c0.done) c0.ctl.cancel(); } catch (Throwable ignored) {}
            }
        }
        // 最后兜底：HttpURLConnection 直连一次（6 秒短超时）
        try {
            Net.Resp last = Net.get(url, ref == null ? "" : ref, null, 0, 6000);
            if (last.ok() && last.body != null && last.body.length > 0) return last.body;
        } catch (Throwable t) {}
        return null;
    }

    /** 给 Range 拖动与下载器用的多候选取流：优选 IP 快试 + 失败拉黑 + 系统 DNS 兜底 */
    public static Net.Resp fetchSeg(String url, String referer, long rangeStart, int timeout) {
        List<String> ips = DnsPick.candidates(url, referer);
        int tried = 0;
        for (String ip : ips) {
            if (tried >= 2) break;
            tried++;
            long t0 = System.currentTimeMillis();
            String rg = rangeStart > 0 ? ("bytes=" + rangeStart + "-") : null;
            int budget = (int) Math.max(3500, Math.min(timeout, 11000));
            Net.Resp r = FastNet.fetch(url, ip, referer, rg, 3500, 5000, budget);
            if (r.ok() && r.body != null && r.body.length > 0) return r;
            if (rangeStart == 0) DnsPick.markBad(url, ip);
            // Range 请求不盲目连试第二个（可能下整个大文件），直接交系统 DNS
            if (rangeStart > 0) break;
        }
        return Net.get(url, referer, null, rangeStart, timeout);
    }

    public static byte[] segment(String url, String referer) {
        return fetchShared(url, referer, 20000);
    }

    public static void clearCache() {
        synchronized (CACHE) { CACHE.clear(); cacheBytes.set(0); }
        PL.clear(); PL_TS.clear();
    }

    public static long used() { return cacheBytes.get(); }
}
