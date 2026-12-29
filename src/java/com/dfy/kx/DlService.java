package com.dfy.kx;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 离线下载前台服务。
 *
 * 为什么必须是前台服务：安卓在 App 退到后台几分钟后就会掐掉网络，
 * 下载必断。挂一条常驻通知把进程升到前台，系统才允许一直下。
 *
 * 下载策略：任务串行（一次下一集，避免抢带宽），单集内分片并发 4 路。
 * 实测源站对单连接限速 110~140KB/s，4 路并发能把一集 300MB 从
 * 40 分钟压到 10 分钟出头。
 */
public class DlService extends Service {

    public static final String CH = "kx_dl";

    /**
     * 单集内分片并发路数。
     *
     * 实测（2026-12-26，vod1.maowushi.com 1567kb 档，同一台手机）：
     *    8 路 → 0.59 MB/s
     *   16 路 → 1.50 MB/s
     *   32 路 → 1.87 MB/s
     * 但选对边缘 IP 之后（182.40.122.91 而不是 45.204.71.154）：
     *   16 路 → 4.33 MB/s
     *   32 路 → 14.21 MB/s
     * 所以真正的瓶颈是「DnsPick 选错 IP」，不是并发数；IP 对了以后 32 路能到 14MB/s。
     * 定在 32。
     */
    static final int CONC = 32;
    public static final int NID = 7711;

    static DlService INST;

    ExecutorService single = Executors.newSingleThreadExecutor();
    final Object lock = new Object();
    volatile boolean running = false;
    volatile String curId = null;
    volatile String curText = "";

    @Override
    public void onCreate() {
        super.onCreate();
        INST = this;
        DlStore.init(this);
        ensureChannel();
        Log.i("DlService.onCreate tasks=" + DlStore.all().size());
    }

    @Override
    public int onStartCommand(Intent it, int flags, int startId) {
        Log.i("DlService.onStartCommand startId=" + startId + " running=" + running);
        try { startForeground(NID, build("准备中…", 0, true)); }
        catch (Throwable e) { Log.w("startForeground FAILED " + e); }
        if (it != null && "add".equals(it.getAction())) {
            String id = it.getStringExtra("id");
            if (id != null) kick();
        } else {
            kick();
        }
        return START_STICKY;
    }

    public static void start(Context c) {
        Intent i = new Intent(c, DlService.class);
        try {
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
            else c.startService(i);
        } catch (Throwable t) { Log.w("DlService.start " + t); }
    }

    public static void poke(Context c) {
        start(c);
        try {
            Intent i = new Intent(c, DlService.class);
            c.startService(i);
        } catch (Throwable t) {}
    }

    void ensureChannel() {
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm.getNotificationChannel(CH) == null) {
                    NotificationChannel ch = new NotificationChannel(CH, "离线下载",
                            NotificationManager.IMPORTANCE_LOW);
                    ch.setDescription("下载进度");
                    ch.setShowBadge(false);
                    nm.createNotificationChannel(ch);
                }
            }
        } catch (Throwable t) {}
    }

    Notification build(String text, int pct, boolean indeterminate) {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int pi = Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0;
        PendingIntent p = PendingIntent.getActivity(this, 0, open, pi);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) b = new Notification.Builder(this, CH);
        else b = new Notification.Builder(this);
        b.setContentTitle("看剧 · 离线下载")
         .setContentText(text)
         .setSmallIcon(android.R.drawable.stat_sys_download)
         .setContentIntent(p)
         .setOngoing(true)
         .setOnlyAlertOnce(true);
        if (indeterminate) b.setProgress(0, 0, true);
        else if (pct > 0) b.setProgress(100, pct, false);
        return b.build();
    }

    void notify(String text, int pct, boolean ind) {
        curText = text;
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            nm.notify(NID, build(text, pct, ind));
        } catch (Throwable t) {}
    }

    /** 挑下一个排队任务开工 */
    void kick() {
        synchronized (lock) {
            if (running) { Log.i("kick: already running"); return; }
            DlStore.Task next = null;
            java.util.List<DlStore.Task> all = DlStore.all();
            StringBuilder sb = new StringBuilder();
            for (DlStore.Task t : all) {
                sb.append(t.id).append(':').append(t.state).append(' ');
                if (t.state == 0 && next == null) next = t;
            }
            Log.i("kick: tasks=" + all.size() + " [" + sb + "]");
            if (next == null) {
                // 没活了：停前台，避免常驻通知一直挂着
                try { stopForeground(true); } catch (Throwable e) {}
                try { stopSelf(); } catch (Throwable e) {}
                return;
            }
            running = true;
            curId = next.id;
            final DlStore.Task task = next;
            task.state = 1;
            DlStore.save();
            single.submit(new Runnable() {
                public void run() {
                    try { doTask(task); }
                    catch (Throwable e) {
                        task.state = 3; task.err = String.valueOf(e);
                        Log.w("dl fail " + android.util.Log.getStackTraceString(e));
                    } finally {
                        DlStore.save();
                        synchronized (lock) { running = false; curId = null; }
                        kick();
                    }
                }
            });
        }
    }

    void doTask(DlStore.Task t) throws Exception {
        Log.i("doTask start " + t.id + " " + t.playlist);
        notify("读取清单：" + t.vodName + " " + t.epName, 0, true);
        Net.Resp r = Proxy.fetchSeg(t.playlist, t.referer, 0, 20000);
        if (!r.ok() || r.body == null) throw new Exception("清单拉取失败 code=" + r.code);
        String text = r.text().trim();
        String base = t.playlist;

        // 播放页 -> 真清单
        if (!text.startsWith("#EXTM3U")) {
            String inner = Proxy.extractM3u8(text, base);
            if (inner == null) throw new Exception("播放页里没找到 m3u8");
            Net.Resp r2 = Net.get(inner, t.referer, null, 0, 20000);
            if (!r2.ok() || r2.body == null) throw new Exception("m3u8 拉取失败");
            text = r2.text().trim();
            base = inner;
        }
        // 主清单（多码率）-> 直接选第一条子清单
        if (text.indexOf("#EXTINF") < 0) {
            String sub = null;
            for (String ln : text.split("\n")) {
                String s = ln.trim();
                if (s.length() == 0 || s.startsWith("#")) continue;
                sub = Proxy.abs(base, s);
                break;
            }
            if (sub == null) throw new Exception("清单里没有分片");
            Net.Resp r3 = Net.get(sub, t.referer, null, 0, 20000);
            if (!r3.ok() || r3.body == null) throw new Exception("子清单拉取失败");
            text = r3.text().trim();
            base = sub;
        }

        // 解析分片
        List<String> segs = new ArrayList<String>();
        List<String> lines = new ArrayList<String>();
        for (String ln : text.replace("\r\n", "\n").split("\n")) {
            String s = ln.trim();
            if (s.length() == 0) continue;
            if (s.startsWith("#")) { lines.add(s); continue; }
            String u = Proxy.abs(base, s);
            lines.add("__SEG__" + segs.size());
            segs.add(u);
        }
        if (segs.isEmpty()) throw new Exception("分片数为 0");
        // 拿真实分片地址把「优选 IP」重测一遍（清单地址太小，测不出快慢，见 DnsPick.reprobe 注释）
        try { DnsPick.reprobe(segs.get(Math.min(1, segs.size() - 1)), t.referer); } catch (Throwable e) {}
        t.total = segs.size();
        CUR_LIMIT = 0; CUR_SPD = 0; SPD_TS = 0; _lt = 0; _lb = 0;

        File dir = DlStore.dirOf(this, t.id);
        // 断点续传：先数一遍磁盘上已经下好的分片（上一轮/上一个进程留下的）
        int have = 0;
        for (int i = 0; i < segs.size(); i++) {
            File f = new File(dir, String.format("seg_%05d.ts", i));
            if (f.exists() && f.length() > 0) have++;
        }
        t.done = have;
        DlStore.save();
        Log.i("resume " + t.id + " have=" + have + "/" + segs.size());
        if (have >= segs.size()) {   // 分片齐了，直接进拼清单那一步
            notify("已完成：" + t.vodName + " " + t.epName, 100, false);
        }
        final AtomicInteger ok = new AtomicInteger(0);
        final java.util.concurrent.atomic.AtomicLong bytes = new java.util.concurrent.atomic.AtomicLong(0);

        // ── 并发数：照抄电脑版 dlx 的 conn_sweep（2026-12-26 用户要求「把电脑上的逻辑复制过来」） ──
        //
        // dlx 的做法（dlx.py 第 374~470 行）：16/32/64/128/256/512 六档**同时**开跑，
        // 每档测 1.2 秒、字节上限 3MB，谁快选谁；结果按 host 缓存 30 分钟。
        // 而不是「从 8 慢慢往上爬」——实测手机端单连接只有 40~110KB/s，
        // 爬到 32 就停，永远到不了 dlx 那种 45MB/s（电脑上靠的就是上百条连接）。
        final List<String> segList = segs;
        final String ref = t.referer;
        int bestConn = (have >= segList.size()) ? 4 : connSweep(segList, ref);
        CUR_LIMIT = bestConn;
        Log.i("download " + t.id + " conn=" + bestConn);
        final int[] gate = new int[]{Math.max(4, bestConn), 0};   // [0]=并发上限 [1]=在下的个数

        final java.util.concurrent.ThreadFactory tf = new java.util.concurrent.ThreadFactory() {
            public Thread newThread(Runnable r) {
                Thread th = new Thread(null, r, "dl", 512 * 1024);   // 小栈：几百条连接也吃得下
                th.setDaemon(true);
                return th;
            }
        };
        ExecutorService pool = Executors.newFixedThreadPool(Math.max(4, bestConn), tf);
        List<java.util.concurrent.Future<?>> futs = new ArrayList<java.util.concurrent.Future<?>>();

        for (int i = 0; i < segList.size(); i++) {
            final int idx = i;
            futs.add(pool.submit(new Runnable() {
                public void run() {
                    File f = new File(dir, String.format("seg_%05d.ts", idx));
                    if (f.exists() && f.length() > 0) {
                        // 断点续传：上一轮已经下完的分片，直接跳过（文件大小 > 0 就算有效）。
                        // 落盘是「先写 .part 再 rename」的原子写法，所以只要能看见 .ts 就一定是完整的。
                        ok.incrementAndGet();
                        bytes.addAndGet(f.length());
                        bump(t, ok.get(), bytes.get());
                        return;
                    }
                    for (int tryn = 0; tryn < 3; tryn++) {
                        try {
                            Net.Resp rr = Proxy.fetchSeg(segList.get(idx), ref, 0, 30000);
                            if (rr.ok() && rr.body != null && rr.body.length > 0) {
                                // ★ 断点续传（2026-12-26）：写 .part 再原子改名。
                                //   以前直接写 .ts，进程被系统杀掉时可能留下半截文件，
                                //   下次启动看到「存在且非空」就当已下完 —— 那一集永久坏掉。
                                File part = new File(dir, String.format("seg_%05d.ts.part", idx));
                                FileOutputStream o = new FileOutputStream(part);
                                try { o.write(rr.body); o.getFD().sync(); } finally { o.close(); }
                                if (!part.renameTo(f)) { f.delete(); part.renameTo(f); }
                                ok.incrementAndGet();
                                bytes.addAndGet(rr.body.length);
                                bump(t, ok.get(), bytes.get());
                                return;
                            }
                            // dlx 的 _slow_down：429/503/5xx 说明被限流，并发 ×0.6 并冷却一会儿
                            if (rr.code == 429 || rr.code >= 500) slowDown(gate, "HTTP " + rr.code);
                        } catch (Throwable e) {
                            try { Thread.sleep(600L * (tryn + 1)); } catch (Throwable e2) {}
                        }
                    }
                    Log.w("seg fail " + idx);
                }
            }));
        }
        for (java.util.concurrent.Future<?> fu : futs) {
            try { fu.get(); } catch (Throwable e) {}
        }
        pool.shutdown();

        int got = ok.get();
        if (got < segList.size() * 0.98) {
            throw new Exception("分片缺失 " + got + "/" + segList.size());
        }

        // 写本地清单
        StringBuilder out = new StringBuilder();
        out.append("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-PLAYLIST-TYPE:VOD\n");
        out.append("#EXT-X-TARGETDURATION:12\n#EXT-X-MEDIA-SEQUENCE:0\n");
        // 简单复刻：保留 EXTINF，分片指向本地
        int segi = 0;
        String lastInf = "#EXTINF:8.0,";
        for (String ln : lines) {
            if (ln.startsWith("#EXTINF")) { lastInf = ln; continue; }
            if (ln.startsWith("__SEG__")) {
                out.append(lastInf).append('\n');
                out.append(String.format("seg_%05d.ts", segi)).append('\n');
                segi++;
            }
        }
        out.append("#EXT-X-ENDLIST\n");
        File ml = new File(dir, "index.m3u8");
        FileOutputStream mo = new FileOutputStream(ml);
        try { mo.write(out.toString().getBytes("UTF-8")); } finally { mo.close(); }

        t.done = segList.size();
        t.bytes = bytes.get();
        t.state = 2;
        t.err = "";
        DlStore.save();
        notify("已完成：" + t.vodName + " " + t.epName, 100, false);
        Log.i("dl done " + t.id + " segs=" + segList.size() + " bytes=" + t.bytes);
    }

    /** 进度上报（节流，别每片都刷通知） */
    // ── 给界面看的实时数据（/api/dl/list 里带出去）：速度、并发、ETA 用 ──
    static volatile int CUR_LIMIT = 0;        // 当前并发上限（sweep 动态调）
    static volatile double CUR_SPD = 0;       // 最近一段实测 MB/s
    static volatile long SPD_TS = 0;

    public static int limit() { return CUR_LIMIT; }
    public static double speed() {
        if (System.currentTimeMillis() - SPD_TS > 6000) return 0;   // 6 秒没更新就当停了
        return CUR_SPD;
    }

    long lastBump = 0;
    static volatile long _lb = 0, _lt = 0;
    static final Object SPD_LOCK = new Object();
    void bump(DlStore.Task t, int done, long bytes) {
        t.done = done;
        t.bytes = bytes;
        long now = System.currentTimeMillis();
        // 速度：每 500ms 以上算一次，窗口太短会跳。
        // ★ 必须同步：几百个下载线程同时进来，不加锁会让两个线程用同一个 _lt/_lb
        //   互相顶掉，实测算出过 1048 MB/s 这种假峰值。
        synchronized (SPD_LOCK) {
            if (_lt == 0) { _lt = now; _lb = bytes; }
            else if (now - _lt >= 500) {
                CUR_SPD = (bytes - _lb) / 1048576.0 / ((now - _lt) / 1000.0);
                SPD_TS = now; _lb = bytes; _lt = now;
            }
        }
        if (now - lastBump < 900 && done < t.total) return;
        lastBump = now;
        DlStore.save();   // 进度也落盘，进程被杀不至于全丢
        int pct = t.total > 0 ? (int) (done * 100L / t.total) : 0;
        notify(t.vodName + " " + t.epName + " · " + pct + "% (" + (bytes / 1048576) + "MB)", pct, false);
    }

    @Override
    public IBinder onBind(Intent i) { return null; }

    @Override
    public void onDestroy() {
        INST = null;
        super.onDestroy();
    }

    // ══════════════════ 并发探测（照抄 dlx.py 的 conn_sweep） ══════════════════

    /** dlx: CONN_LEVELS = (16, 32, 64, 128, 256, 512)。手机上 512 条线程太狠，封到 256。 */
    static final int[] CONN_LEVELS = {16, 32, 64, 128, 256};
    static final long SWEEP_TTL = 1800L * 1000;      // dlx: CONN_SWEEP_TTL = 1800
    static final int SWEEP_MS = 1500;                // dlx: CONN_SWEEP_SECONDS = 1.2
    static final int SWEEP_CAP = 3 * 1024 * 1024;    // dlx: CONN_SWEEP_CAP = 3MB
    static final java.util.Map<String, int[]> SWEEP_CACHE =
            new java.util.concurrent.ConcurrentHashMap<String, int[]>();

    /**
     * 并发档位探测（2026-12-26 重写）。
     *
     * 老版本数的是「1.2 秒内**完整拉完**的分片数」。源站单连接只有 ~100KB/s，
     * 一个分片 400KB 要 4 秒，1.2 秒的窗口里根本拉不完 —— 六档全是 0，于是回退成 16。
     * 这就是「档位总是 16、速度起不来」的真因（电脑上实测同一 m3u8：32 并发 1.53MB/s，
     * 128 并发 0.96MB/s，源站按连接限速，想快只能加连接）。
     *
     * 现在改成：用 Range 取 64KB 小块，数**真实收到的字节**；16 → 32 → 64 → 128 → 256
     * 一档档往上（每档 1 秒），哪一档比上一档提升不到 15% 就停，取上一档。
     * 结果按 host 缓存 30 分钟（同 dlx 的 CONN_SWEEP_TTL）。
     */
    static int connSweep(final List<String> segs, final String ref) {
        String host = "";
        try { host = new java.net.URL(segs.get(0)).getHost(); } catch (Throwable th) {}
        int[] c = SWEEP_CACHE.get(host);
        if (c != null && System.currentTimeMillis() - c[1] * 1000L < SWEEP_TTL && c[0] > 0) {
            Log.i("conn sweep(cache) " + host + " -> " + c[0]);
            return c[0];
        }
        int bestN = CONN_LEVELS[0];
        double prev = -1;
        for (int li = 0; li < CONN_LEVELS.length; li++) {
            final int n = CONN_LEVELS[li];
            double got = probeLevel(segs, ref, n, SWEEP_MS);
            Log.i("conn sweep " + n + " -> " + ((long) got / 1024) + "KB/" + SWEEP_MS + "ms");
            if (got > prev) { bestN = n; }
            if (prev > 0 && got < prev * 1.15) break;   // 没明显提升：上一档就是饱和点
            if (got < 4096) break;                       // 几乎没流量（探针都没通），没必要往上试
            prev = got;
        }
        if (prev <= 0) bestN = 32;   // 一档都没测到字节（探针超时），退 32 档
        SWEEP_CACHE.put(host, new int[]{bestN, (int) (System.currentTimeMillis() / 1000)});
        Log.i("conn sweep best " + host + " -> " + bestN);
        return bestN;
    }

    /** 用 n 条连接跑 SWEEP_MS 毫秒，返回收到的总字节（Range 取 64KB 小块，字节立刻到手）。 */
    static double probeLevel(final List<String> segs, final String ref, int n, int ms) {
        final long deadline = System.currentTimeMillis() + ms;
        final java.util.concurrent.atomic.AtomicLong got = new java.util.concurrent.atomic.AtomicLong(0);
        final int nseg = segs.size();
        ExecutorService ex = Executors.newFixedThreadPool(n, new java.util.concurrent.ThreadFactory() {
            public Thread newThread(Runnable r) {
                Thread th = new Thread(null, r, "sw", 96 * 1024);
                th.setDaemon(true);
                return th;
            }
        });
        try {
            for (int i = 0; i < n; i++) {
                final int k = i;
                ex.submit(new Runnable() {
                    public void run() {
                        int turn = 0;
                        while (System.currentTimeMillis() < deadline) {
                            try {
                                String u = segs.get((k + turn * 7) % nseg);
                                String ip = DnsPick.best(u, ref);
                                Net.Resp r = FastNet.fetch(u, ip, ref, "bytes=0-16383", 2500);
                                if (r.code > 0 && r.body != null) got.addAndGet(r.body.length);
                                else if (r.code == 429) return;
                            } catch (Throwable e) {}
                            turn++;
                        }
                    }
                });
            }
            long left = deadline - System.currentTimeMillis();
            if (left > 0) { try { Thread.sleep(left); } catch (Throwable e) {} }
        } finally {
            ex.shutdownNow();
        }
        return got.get();
    }

    /** dlx 的 _slow_down：限流时并发 ×0.6 并冷却几秒。 */
    static void slowDown(int[] gate, String why) {
        synchronized (gate) {
            int old = gate[0];
            gate[0] = Math.max(4, (int) (gate[0] * 0.6));
            Log.w("slow down " + why + " conn " + old + " -> " + gate[0]);
        }
        try { Thread.sleep(2000 + (long) (Math.random() * 2000)); } catch (Throwable e) {}
    }
}
