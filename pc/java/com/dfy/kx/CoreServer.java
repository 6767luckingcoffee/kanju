package com.dfy.kx;


import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 本地 HTTP 服务器（127.0.0.1:8686）。
 *
 * 存在的理由：网页版要绕过采集站防盗链，必须有个能自带 Referer 的中转；
 * 同时把网页、接口、分片代理放在同一个源上，hls.js 就不会撞跨域。
 * 安卓上 App 自监听回环不需要任何权限，也不触发防火墙。
 */
public class CoreServer {

    public static final int PORT = 8686;

    
    private ServerSocket ss;
    private volatile boolean running = false;
    /**
     * 请求处理池。
     *
     * 原来是 newFixedThreadPool(24)：投屏时电视同时拉十几条分片，每条分片又要从
     * 源站慢慢读（实测单连接就一百多 KB/s），24 个线程很快全卡在 read 上。
     * 结果是新的请求（包括页面自己刷新）全部排队，整个 App 看起来就像死了。
     * 换成可伸缩池：平时才几个线程，被分片占满时自动开新的，最多 96 条。
     */
    private final ExecutorService pool = new java.util.concurrent.ThreadPoolExecutor(
            24, 128, 60L, java.util.concurrent.TimeUnit.SECONDS,
            new java.util.concurrent.LinkedBlockingQueue<Runnable>(512),
            new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());

    

    /**
     * 投屏 token。
     *
     * 服务本身监听 0.0.0.0（不是只绑回环）——因为电视要能访问到手机的
     * 局域网地址。为了不让同一 WiFi 下别人乱翻，投屏路径必须带这串
     * 随机 token，没带一律 403。
     */
    static volatile String CAST_TOKEN = null;

    public CoreServer() {
    }

    public int start() {
        try {
            // 绑所有网卡：投屏时电视要能访问手机的这个端口。
                // 安全靠下面的「非本机只放行 /cast/」+ token，而不是靠绑回环。
                ss = new ServerSocket(PORT, 80);
            running = true;
            Thread t = new Thread(new Runnable() {
                public void run() { loop(); }
            }, "core-accept");
            t.setDaemon(true);
            t.start();
            Log.i("server up on " + PORT);
            return PORT;
        } catch (Throwable e) {
            Log.e("server start fail: " + e);
            return -1;
        }
    }

    public void stop() {
        running = false;
        try { if (ss != null) ss.close(); } catch (Throwable t) {}
    }

    private void loop() {
        while (running) {
            try {
                final Socket s = ss.accept();
                s.setSoTimeout(30000);
                s.setTcpNoDelay(true);
                try {
                    pool.submit(new Runnable() {
                        public void run() { handle(s); }
                    });
                } catch (Throwable rej) {
                    // 线程和队列都满了：明确拒绝这一条，绝不能让 accept 线程被拖住
                    //（旧的 CallerRunsPolicy 就是在这里把整个服务器拖死的）
                    Log.w("pool busy, reject: " + rej);
                    try { s.close(); } catch (Throwable t2) {}
                }
            } catch (Throwable t) {
                if (running) Log.w("accept: " + t);
            }
        }
    }

    // ---------- 请求处理 ----------

    static class Req {
        boolean fromLocal = true;
        String method = "GET";
        String path = "/";
        String query = "";
        String range = "";
        String body = "";
        Map<String, String> headers = new HashMap<String, String>();
        Map<String, String> q = new HashMap<String, String>();
    }

    static Req parse(String head) {
        Req r = new Req();
        try {
            String[] lines = head.split("\r\n");
            String[] first = lines[0].split(" ");
            if (first.length >= 2) {
                r.method = first[0];
                String t = first[1];
                int qi = t.indexOf('?');
                if (qi >= 0) { r.path = t.substring(0, qi); r.query = t.substring(qi + 1); }
                else r.path = t;
            }
            for (int i = 1; i < lines.length; i++) {
                int c = lines[i].indexOf(':');
                if (c > 0) {
                    String k = lines[i].substring(0, c).trim().toLowerCase();
                    String v = lines[i].substring(c + 1).trim();
                    r.headers.put(k, v);
                }
            }
            r.range = r.headers.containsKey("range") ? r.headers.get("range") : "";
            if (r.query.length() > 0) {
                for (String kv : r.query.split("&")) {
                    int e = kv.indexOf('=');
                    if (e > 0) r.q.put(kv.substring(0, e), dec(kv.substring(e + 1)));
                    else if (e < 0) r.q.put(kv, "");
                }
            }
        } catch (Throwable t) {
            Log.w("parse: " + t);
        }
        return r;
    }

    static String dec(String s) {
        try { return URLDecoder.decode(s, "UTF-8"); }
        catch (Throwable t) { return s; }
    }

    private void handle(Socket s) {
        OutputStream out = null;
        try {
            InputStream in = s.getInputStream();
            // 只读请求头（我们只处理 GET，没有 body）
            ByteArrayOutputStream hb = new ByteArrayOutputStream();
            int b, nl = 0;
            while ((b = in.read()) >= 0) {
                hb.write(b);
                if (b == '\n') { nl++; if (nl == 2) break; } else if (b != '\r') nl = 0;
                if (hb.size() > 16384) break;
            }
            Req r = parse(new String(hb.toByteArray(), "UTF-8"));
            // SOAP（DLNA 控制）是有 body 的 POST：按 Content-Length 把它读完
            int clen = 0;
            try {
                String cl = r.headers.get("content-length");
                if (cl != null) clen = Integer.parseInt(cl.trim());
            } catch (Throwable t) {}
            if (clen > 0 && clen <= 65536) {
                byte[] bb = new byte[clen];
                int off = 0;
                while (off < clen) {
                    int n = in.read(bb, off, clen - off);
                    if (n <= 0) break;
                    off += n;
                }
                r.body = new String(bb, 0, off, "UTF-8");
            }
            try { r.fromLocal = s.getInetAddress().isLoopbackAddress(); }
            catch (Throwable t3) { r.fromLocal = false; }
            out = new BufferedOutputStream(s.getOutputStream(), 65536);
            route(r, out);
            out.flush();
        } catch (Throwable t) {
            Log.w("STACKLOG " + String.valueOf(t));
        } finally {
            try { if (out != null) out.close(); } catch (Throwable t) {}
            try { s.close(); } catch (Throwable t) {}
        }
    }

    private void route(Req r, OutputStream out) throws Exception {
        String p = r.path;
        // 来自局域网（不是本机）的请求只允许投屏相关路径，别的一律 403。
        // 否则同一 WiFi 下任何人都能调 /api/dl/add、/api/search 这些接口。
        if (!r.fromLocal) {
            if (!p.startsWith("/cast/") && !p.startsWith("/dlna/")) {
                send(out, 403, "text/plain", "forbidden".getBytes("UTF-8"), null);
                return;
            }
        }
        if (p.equals("/") || p.equals("/index.html")) { asset("index.html", "text/html; charset=utf-8", out); return; }
        if (p.equals("/hls.min.js")) { asset("hls.min.js", "application/javascript; charset=utf-8", out); return; }
        // 播放前的等待页图片（用户指定）。这里漏注册过，页面里就是个空 img。
        if (p.equals("/loading.jpg")) { asset("loading.jpg", "image/jpeg", out); return; }
        // 进页面/切分类时放的静音小视频（转圈小视频，2026-12-26 新增）
        if (p.equals("/loading.mp4")) { asset("loading.mp4", "video/mp4", out); return; }
        if (p.equals("/api/sources")) { apiSources(out); return; }
        // 自定义源（用户手动添加的来源）
        if (p.equals("/api/src/add")) { apiSrcAdd(r, out); return; }
        if (p.equals("/api/src/del")) { apiSrcDel(r, out); return; }
        if (p.equals("/api/src/check")) { apiSrcCheck(r, out); return; }
        // 可选源：默认不内置，设置页里点一下加、再点一下拿走
        if (p.equals("/api/opt")) { apiOpt(out); return; }
        if (p.equals("/api/opt/toggle")) { apiOptToggle(r, out); return; }
        if (p.equals("/api/opt/all")) { apiOptAll(r, out); return; }
        if (p.equals("/api/search")) { apiSearch(r, out); return; }
        if (p.equals("/api/search/stream")) { apiSearchStream(r, out); return; }
        if (p.equals("/api/lines/stream")) { apiLinesStream(r, out); return; }
        if (p.equals("/api/cats")) { apiCats(out); return; }
        if (p.equals("/api/scats")) { sendJson(out, Cats.scatsJson()); return; }
        if (p.equals("/api/list")) { apiList(r, out); return; }
        if (p.equals("/api/suggest")) { apiSuggest(r, out); return; }
        if (p.equals("/api/health")) { sendJson(out, "{\"sources\":" + Sources.healthJson() + "}"); return; }
        if (p.equals("/api/dl/add")) { apiDlAdd(r, out); return; }
        if (p.equals("/api/dl/list")) { apiDlList(out); return; }
        if (p.equals("/api/dl/del")) { apiDlDel(r, out); return; }
        if (p.equals("/api/dl/retry")) { apiDlRetry(r, out); return; }
        if (p.equals("/local")) { localPlaylist(r, out); return; }
        if (p.equals("/localseg")) { localSeg(r, out); return; }
        if (p.equals("/cast/local")) { castLocal(r, out); return; }
        if (p.equals("/cast/seg")) { castSeg(r, out); return; }
        if (p.equals("/cast/proxy")) { castProxy(r, out); return; }
        if (p.equals("/api/rank/colls")) { sendJson(out, Douban.collsJson()); return; }
        if (p.equals("/api/rank")) { apiRank(r, out); return; }
        if (p.equals("/api/actor")) { apiActor(r, out); return; }
        if (p.equals("/api/rec")) { apiRec(r, out); return; }
        if (p.equals("/api/home")) { apiHome(r, out); return; }
        if (p.equals("/api/random")) { apiRandom(r, out); return; }
        if (p.equals("/api/cast/state")) { apiCastState(out); return; }
        if (p.equals("/api/cast/ctl")) { apiCastCtl(r, out); return; }
        if (p.equals("/api/cast/url")) { apiCastUrl(r, out); return; }
        if (p.equals("/api/play")) { apiPlay(r, out); return; }
        if (p.equals("/api/detail")) { apiDetail(r, out); return; }
        if (p.equals("/api/stat")) { apiStat(out); return; }
        if (p.equals("/api/pics")) { apiPics(r, out); return; }
        if (p.equals("/api/dlna/state")) { sendJson(out, DlnaRenderer.stateJson()); return; }
        if (p.equals("/api/dlna/clear")) { DlnaRenderer.clear(); sendJson(out, DlnaRenderer.stateJson()); return; }
        if (p.equals("/api/dlna/pos")) {
            DlnaRenderer.reportPos(r.q.get("t"), r.q.get("d"));
            sendJson(out, "{\"ok\":true}");
            return;
        }
        if (p.equals("/dlna/desc.xml")) { send(out, 200, "text/xml; charset=utf-8", DlnaRenderer.descXml().getBytes("UTF-8"), null); return; }
        if (p.equals("/dlna/avt.xml")) { send(out, 200, "text/xml; charset=utf-8", DlnaRenderer.scpd("avt").getBytes("UTF-8"), null); return; }
        if (p.equals("/dlna/rcs.xml")) { send(out, 200, "text/xml; charset=utf-8", DlnaRenderer.scpd("rcs").getBytes("UTF-8"), null); return; }
        if (p.equals("/dlna/evt")) { send(out, 200, "text/plain", "OK".getBytes("UTF-8"), null); return; }
        if (p.equals("/dlna/ctl")) { dlnaCtl(r, out); return; }
        // ── 调试用：无障碍节点树 / 设备元数据（给接手维护的人）──
        if (p.equals("/api/device")) { sendJson(out, Device.json()); return; }
        if (p.equals("/api/a11y/state")) { apiA11yState(out); return; }
        if (p.equals("/api/a11y/dump")) { apiA11yDump(r, out); return; }
        if (p.equals("/api/a11y/tap")) { apiA11yTap(r, out); return; }
        if (p.equals("/api/a11y/scroll")) { apiA11yScroll(r, out); return; }
        if (p.equals("/api/dom")) { apiDom(r, out); return; }
        if (p.equals("/img")) { img(r, out); return; }
        if (p.equals("/api/cast/url2")) { apiCastUrl2(r, out); return; }
        if (p.equals("/cast/single")) { castSingle(r, out); return; }
        if (p.equals("/proxy")) { proxy(r, out); return; }
        send(out, 404, "text/plain; charset=utf-8", "not found".getBytes("UTF-8"), null);
    }

    /**
     * 图片代理 /img?u=<图片地址>&r=<Referer>
     *
     * 为什么需要它：封面图挂的是采集站的域名，直连有三个毛病——
     *   1. 有的站校验 Referer，直连返回 403，界面上就是一片灰块（「封面老失败」）；
     *   2. 没有本地缓存，每次进列表都重新下几十张，弱网下要等很久（「封面特别慢」）；
     *   3. 几十张图同时请求会把手机的连接数占满，连页面自己的接口都排不上队。
     * 走这里：带 Referer 取一次、落 DiskCache、之后本地毫秒级命中。
     */
    /**
     * 目标地址是不是本机/内网。这类地址对「抓源站图片、代理分片」没有任何正当用途，
     * 但可以被本机其它 App 借 /proxy、/img 当跳板去摸内网和本机接口（SSRF）。
     * 一律拒掉，代价是这类源站（极少数）取不到图。
     */
    static boolean isPrivateUrl(String u) {
        try {
            java.net.URL x = new java.net.URL(u);
            String h = x.getHost();
            if (h == null) return true;
            h = h.trim().toLowerCase();
            if (h.equals("localhost") || h.equals("::1") || h.endsWith(".localhost")) return true;
            if (h.startsWith("[") ) h = h.substring(1, h.length() - 1);
            if (h.indexOf(':') >= 0) return true;              // 裸 IPv6：不做解析，直接拒
            String[] p = h.split("\\.");
            if (p.length == 4) {
                int a = Integer.parseInt(p[0]), b = Integer.parseInt(p[1]);
                if (a == 127 || a == 0 || a == 10) return true;              // 回环 / 本网 / 私有 A
                if (a == 169 && b == 254) return true;                        // 链路本地（云元数据）
                if (a == 192 && b == 168) return true;                        // 私有 C
                if (a == 172 && b >= 16 && b <= 31) return true;              // 私有 B
                if (a == 100 && b >= 64 && b <= 127) return true;             // CGNAT
            }
            return false;
        } catch (Throwable t) {
            return true;   // 解析不了就当危险
        }
    }

    /** 人类可读的字节数 */
    static String human(long b) {
        if (b < 1024) return b + " B";
        if (b < 1048576) return String.format(java.util.Locale.US, "%.1f KB", b / 1024.0);
        if (b < 1073741824L) return String.format(java.util.Locale.US, "%.1f MB", b / 1048576.0);
        return String.format(java.util.Locale.US, "%.2f GB", b / 1073741824.0);
    }

    /* ---------- 封面取不到的几笔记性（2026-12-26） ----------
       有的采集站图床整个域名都不通（实测 vod.xiguazyimg.com 连 30 秒超时），一屏 60 张里
       只要有一张落在这类域名上，就要占住一个线程傻等 9 秒，前端还会再重试一轮 —— 表现就是
       「有几位封面一直转、一直出不来，还拖慢整屏」。这里记两笔账：
         · 单个地址挂了，5 分钟内不再试（直接 404，前端立刻放首字占位）；
         · 整台主机超时的，10 分钟内这个域名的图全部快失败，不让它再占线程。 */
    static final Map<String, Long> IMG_FAIL = new java.util.concurrent.ConcurrentHashMap<String, Long>();
    static final Map<String, Long> IMG_BADHOST = new java.util.concurrent.ConcurrentHashMap<String, Long>();
    static final Map<String, Object> IMG_LOCK = new java.util.concurrent.ConcurrentHashMap<String, Object>();
    static final long IMG_FAIL_TTL = 5 * 60 * 1000L;
    static final long IMG_BADHOST_TTL = 10 * 60 * 1000L;

    static String hostOf(String u) {
        try { String h = new java.net.URL(u).getHost(); return h == null ? "" : h.toLowerCase(); }
        catch (Throwable t) { return ""; }
    }

    static boolean memoHit(Map<String, Long> m, String k, long ttl) {
        if (k == null || k.length() == 0) return false;
        Long ts = m.get(k);
        if (ts == null) return false;
        if (System.currentTimeMillis() - ts > ttl) { m.remove(k); return false; }
        return true;
    }

    private void img(Req r, OutputStream out) throws Exception {
        String u = r.q.containsKey("u") ? r.q.get("u") : "";
        String ref = r.q.containsKey("r") ? r.q.get("r") : "";
        if (u.length() == 0 || !(u.startsWith("http://") || u.startsWith("https://"))) {
            send(out, 400, "text/plain", "bad u".getBytes("UTF-8"), null);
            return;
        }
        if (isPrivateUrl(u)) {
            // 本机/内网地址不给代理（SSRF）。400 而不是 200，前端会显示灰块而不是拿去当图。
            send(out, 400, "text/plain", "private host blocked".getBytes("UTF-8"), null);
            return;
        }
        String key = "img:" + u;
        byte[] hit = Proxy.getCache(key);
        if (hit != null && hit.length > 0 && looksLikeImage(hit)) {
            sendImg(out, hit, "max-age=604800");
            return;
        }
        String host = hostOf(u);
        if (memoHit(IMG_FAIL, key, IMG_FAIL_TTL) || memoHit(IMG_BADHOST, host, IMG_BADHOST_TTL)) {
            // 记过账的：立刻 404，别让前端干等（前端收到 404 会摆首字占位）
            send(out, 404, "text/plain", "img fail (memo)".getBytes("UTF-8"), null);
            return;
        }
        /* 同一张图可能被要好几次（列表重画、前端重试）：只让一个线程去取，其余等结果 */
        Object lk = IMG_LOCK.get(key);
        if (lk == null) {
            Object n = new Object();
            Object prev = IMG_LOCK.putIfAbsent(key, n);
            lk = (prev == null ? n : prev);
        }
        synchronized (lk) {
            hit = Proxy.getCache(key);
            if (hit != null && hit.length > 0 && looksLikeImage(hit)) {
                sendImg(out, hit, "max-age=604800");
                return;
            }
            if (IMG_LOCK.size() > 400) IMG_LOCK.clear();     // 别让它无限长
            Map<String, String> hd = new HashMap<String, String>();
            hd.put("Accept", "image/avif,image/webp,image/*,*/*;q=0.8");
            if (ref.length() == 0 && host.indexOf("doubanio.com") >= 0) ref = "https://movie.douban.com/";
            long t0 = System.currentTimeMillis();
            Net.Resp resp = Net.get(u, ref.length() > 0 ? ref : null, hd, 0, 4500);
            /* 有的站 Referer 认得死（403/404）：这种失败很快，换「不带 Referer」再试一次 */
            if ((!resp.ok() || resp.body == null || resp.body.length == 0)
                    && System.currentTimeMillis() - t0 < 1500) {
                Net.Resp r2 = Net.get(u, null, hd, 0, 3500);
                if (r2.ok() && r2.body != null && r2.body.length > 0) resp = r2;
            }
            /* 豆瓣的坑（2026-12-26 实测）：
                 不带 Referer 直接 418 I'm a teapot；
                 img9 这个子域就算带了 Referer 也吐 988 字节的 JS 挑战页，换 img1/img2/img3 才出图。
               所以这里按「文件头是不是图」来判，不是图就换子域重试（200/418 都试）。 */
            boolean gotImg = resp.ok() && resp.body != null && looksLikeImage(resp.body);
            for (int ai = 0; !gotImg && ai < 3; ai++) {
                String alt = doubanAlt(u, ai);
                if (alt == null) continue;
                Net.Resp ra = Net.get(alt, ref.length() > 0 ? ref : null, hd, 0, 4500);
                if (ra.ok() && ra.body != null && looksLikeImage(ra.body)) { resp = ra; gotImg = true; }
            }
            if (resp.ok() && resp.body != null && resp.body.length > 0 && looksLikeImage(resp.body)) {
                Proxy.putCache(key, resp.body);
                sendImg(out, resp.body, "max-age=604800");
                return;
            }
            Log.w("img fail " + u.substring(0, Math.min(70, u.length())) + " code=" + resp.code + " len=" + (resp.body == null ? 0 : resp.body.length));
            IMG_FAIL.put(key, System.currentTimeMillis());
            // 超时（code=-1）基本都是整台主机不通，记到主机名下，同域名的图全部免排队
            if (resp.code == -1 && host.length() > 0) IMG_BADHOST.put(host, System.currentTimeMillis());
            send(out, 404, "text/plain", "img fail".getBytes("UTF-8"), null);
            return;
        }
    }


    /** 是不是一张真图（用文件头判断，不信任 Content-Type —— 豆瓣反爬会返回 200 + HTML 脚本） */
    static boolean looksLikeImage(byte[] b) {
        if (b == null || b.length < 12) return false;
        int a = b[0] & 0xff, c = b[1] & 0xff;
        if (a == 0xFF && c == 0xD8) return true;              // JPEG
        if (a == 0x89 && c == 0x50) return true;              // PNG
        if (a == 0x47 && c == 0x49) return true;              // GIF
        if (a == 0x52 && c == 0x49) return true;              // WEBP
        if (a == 0x42 && c == 0x4D) return true;              // BMP
        return false;
    }

    /** 豆瓣图片按子域限流：img9 会返回 988 字节的反爬挑战页，换 img1/img2/img3 就正常出图 */
    static final String[] DB_HOSTS = {"img1.doubanio.com", "img2.doubanio.com", "img3.doubanio.com"};

    static String doubanAlt(String u, int i) {
        try {
            java.net.URL x = new java.net.URL(u);
            String h = x.getHost();
            if (h == null || !h.endsWith(".doubanio.com") || !h.startsWith("img")) return null;
            String nh = DB_HOSTS[i % DB_HOSTS.length];
            if (nh.equals(h)) return null;
            return u.replaceFirst("//[^/]+/", "//" + nh + "/");
        } catch (Throwable t) { return null; }
    }

    private void sendImg(OutputStream out, byte[] b, String cc) throws Exception {
        String ct = "image/jpeg";
        if (b.length > 8) {
            int a = b[0] & 0xff, c = b[1] & 0xff;
            if (a == 0x89 && c == 0x50) ct = "image/png";
            else if (a == 0x47 && c == 0x49) ct = "image/gif";
            else if (a == 0x52 && c == 0x49) ct = "image/webp";
        }
        // ACAO 由 send() 统一加，这里再写一份就会出现重复头
        send(out, 200, ct, b, -1, 0, null, "Cache-Control: " + cc + "\r\n");
    }

    // ---------- 静态资源 ----------

    private void asset(String name, String ct, OutputStream out) {
        try {
            InputStream in = Platform.openAsset(name);
            byte[] b = Net.readAll(in);
            send(out, 200, ct, b, null);
        } catch (Throwable t) {
            try { send(out, 404, "text/plain", ("missing " + name).getBytes("UTF-8"), null); }
            catch (Throwable t2) {}
        }
    }

    // ---------- 接口 ----------

    private void apiSources(OutputStream out) throws Exception {
        JSONArray a = new JSONArray();
        for (Sources.Src s : Sources.ALL) {
            JSONObject o = new JSONObject();
            o.put("key", s.key);
            o.put("name", s.name);
            o.put("custom", Sources.isCustom(s));
            o.put("base", s.base);
            o.put("alive", Sources.healthOf(s.key));
            a.put(o);
        }
        JSONObject j = new JSONObject();
        j.put("sources", a);
        sendJson(out, j.toString());
    }

    /**
     * 添加自定义源。/api/src/add?name=xxx&base=https://xxx.com
     *
     * 会顺手探一次（3 秒超时）。探不通**也照样加**，只是把失败原因回给界面——
     * 格式对但站点暂时挂了是很常见的情况，用户往往就想先存着，回头再用。
     */
    private void apiSrcAdd(Req r, OutputStream out) throws Exception {
        String name = r.q.containsKey("name") ? r.q.get("name") : "";
        String base = r.q.containsKey("base") ? r.q.get("base") : "";
        JSONObject o = new JSONObject();
        String nb = Sources.normBase(base);
        if (nb == null) {
            o.put("ok", false);
            o.put("err", "地址不合法，要像 https://xxx.com 这样");
            sendJson(out, o.toString());
            return;
        }
        Sources.Src s = Sources.addCustom(name, nb);
        if (s == null) {
            o.put("ok", false);
            o.put("err", "这个地址加不进来");
            sendJson(out, o.toString());
            return;
        }
        o.put("ok", true);
        o.put("key", s.key);
        o.put("name", s.name);
        o.put("base", s.base);
        // 深探：不光报条数，还告诉用户这个源「哪些栏目会有内容、哪些不会有」。
        // 用户自己加的源里，接口通但分类参数被忽略的相当常见——那时列表照常返回，
        // 点任何分类看到的都是同一批「最新更新」，正是「格式看着对、内容全不对」。
        org.json.JSONObject pf = Sources.probeFull(s, 5000);
        int n = pf.optInt("list", -1);
        o.put("found", n);
        o.put("probeOk", n >= 0);
        o.put("check", pf);
        if (n < 0) o.put("warn", "已添加，但没连上：" + pf.optString("note", ""));
        else o.put("warn", "添加成功。" + pf.optString("note", ""));
        // 新源要参与分类导航，得后台把它的分类表拉一遍
        try { Cats.warmOne(s); } catch (Throwable t) {}
        Log.i("src add " + s.key + " " + s.base + " n=" + n);
        sendJson(out, o.toString());
    }

    private void apiSrcDel(Req r, OutputStream out) throws Exception {
        String key = r.q.containsKey("key") ? r.q.get("key") : "";
        boolean ok = Sources.delCustom(key);
        JSONObject o = new JSONObject();
        o.put("ok", ok);
        if (!ok) o.put("err", "没有这个自定义源（内置源不能删）");
        sendJson(out, o.toString());
    }

    /** 可选源清单：设置页最底下那块。on = 这个可选源现在是不是已经在用。 */
    private void apiOpt(OutputStream out) throws Exception {
        JSONArray a = new JSONArray();
        for (Sources.Src o : Sources.OPT) {
            JSONObject j = new JSONObject();
            j.put("key", o.key);
            j.put("name", o.name);
            j.put("base", o.base);
            Sources.Src live = Sources.optLive(o);
            j.put("on", live != null);
            a.put(j);
        }
        JSONObject j = new JSONObject();
        j.put("opts", a);
        sendJson(out, j.toString());
    }

    /**
     * 切换一个可选源：没加就加（走自定义源那条路，存 custom_sources.json），
     * 加了就拿走。返回 {ok, on}。
     */
    private void apiOptToggle(Req r, OutputStream out) throws Exception {
        String k = r.q.containsKey("k") ? r.q.get("k") : "";
        Sources.Src o = Sources.optByKey(k);
        JSONObject j = new JSONObject();
        if (o == null) {
            j.put("ok", false);
            j.put("err", "没有这个可选源");
            sendJson(out, j.toString());
            return;
        }
        Sources.Src live = Sources.optLive(o);
        if (live != null) {
            boolean ok = Sources.isCustom(live) && Sources.delCustom(live.key);
            j.put("ok", ok);
            j.put("on", false);
            if (!ok) j.put("err", "这个源已经内置了，删不掉");
            Log.i("opt off " + k + " ok=" + ok);
            sendJson(out, j.toString());
            return;
        }
        Sources.Src s = Sources.addCustom(o.name, o.base);
        j.put("ok", s != null);
        j.put("on", s != null);
        if (s != null) {
            j.put("key", s.key);
            try { Cats.warmOne(s); } catch (Throwable t) {}
            Log.i("opt on " + k + " -> " + s.key);
        }
        sendJson(out, j.toString());
    }

    /** 一键加入 / 一键移出：/api/opt/all?on=1|0 */
    private void apiOptAll(Req r, OutputStream out) throws Exception {
        boolean on = "1".equals(r.q.containsKey("on") ? r.q.get("on") : "");
        int n = 0;
        for (Sources.Src o : Sources.OPT) {
            try {
                Sources.Src live = Sources.optLive(o);
                if (on) {
                    if (live == null) {
                        Sources.Src s = Sources.addCustom(o.name, o.base);
                        if (s != null) { n++; try { Cats.warmOne(s); } catch (Throwable t) {} }
                    }
                } else {
                    if (live != null && Sources.isCustom(live) && Sources.delCustom(live.key)) n++;
                }
            } catch (Throwable t) {}
        }
        Log.i("opt all on=" + on + " n=" + n);
        JSONObject j = new JSONObject();
        j.put("ok", true);
        j.put("n", n);
        j.put("on", on);
        sendJson(out, j.toString());
    }

    /** 单独探一个源，界面上「测一下」按钮用。 */
    private void apiSrcCheck(Req r, OutputStream out) throws Exception {
        String key = r.q.containsKey("key") ? r.q.get("key") : "";
        Sources.Src s = Sources.byKey(key);
        JSONObject o = new JSONObject();
        if (s == null) {
            o.put("ok", false);
            o.put("err", "没有这个源");
        } else {
            org.json.JSONObject pf = Sources.probeFull(s, 5000);
            int n = pf.optInt("list", -1);
            o.put("ok", n >= 0);
            o.put("found", n);
            o.put("check", pf);
            o.put("alive", Sources.healthOf(key));
        }
        sendJson(out, o.toString());
    }

    /**
     * 分类列表。返回的是**归一分类**（key 如 movie/tv/cn_tv），不是源的 type_id。
     * 只列出至少有一个源真的支持的分类，避免点进去空白。
     */
    private void apiCats(OutputStream out) throws Exception {
        sendJson(out, Cats.json());
    }

    /** 影片库分类列表：/api/list?t=1&pg=1&n=60 */
    private void apiList(Req r, OutputStream out) throws Exception {
        // t 是归一分类 key（movie/tv/cn_tv…），不是源的 type_id
        String t = r.q.containsKey("t") ? r.q.get("t") : "movie";
        if (Cats.def(t) == null) t = "movie";
        int pg = 1, n = 60;
        try { pg = Integer.parseInt(r.q.get("pg")); } catch (Throwable th) {}
        try { n = Integer.parseInt(r.q.get("n")); } catch (Throwable th) {}
        if (pg < 1) pg = 1;
        if (n < 1 || n > 120) n = 60;
        // rnd!=0：前端每次进影片库带一个随机种子，后端按它把结果洗牌 ——
        // 「第二次进去还是上次那批片子」就是没有这个造成的（命中的是同一份缓存）。
        long rnd = 0;
        try { if (r.q.get("rnd") != null) rnd = Long.parseLong(r.q.get("rnd")); } catch (Throwable th) {}
        long t0 = System.currentTimeMillis();
        // 分类表还在预热（首次启动那几秒）：稍等一会儿再拉。
        // 不等的话这里一个 type_id 都没有，直接返回空列表，界面就是「这个分类没内容」。
        for (int i = 0; i < 30 && !Cats.anyReady(); i++) {
            try { Thread.sleep(100); } catch (Throwable th) { break; }
        }
        List<Sources.Vod> vs = Sources.listCats(t, pg, n, rnd);
        JSONArray a = new JSONArray();
        for (Sources.Vod v : vs) a.put(vodJson(v));
        JSONObject j = new JSONObject();
        j.put("list", a);
        j.put("pg", pg);
        j.put("ms", System.currentTimeMillis() - t0);
        sendJson(out, j.toString());
    }

    /** 联想结果的小缓存（同一个词 60 秒内不再打一遍源站） */
    static final Map<String, String[]> SUG_MEM = new java.util.concurrent.ConcurrentHashMap<String, String[]>();
    static final Map<String, Long> SUG_TS = new java.util.concurrent.ConcurrentHashMap<String, Long>();

    /** 搜索联想：/api/suggest?kw=xxx */
    private void apiSuggest(Req r, OutputStream out) throws Exception {
        String kw = r.q.containsKey("kw") ? r.q.get("kw") : "";
        JSONArray a = new JSONArray();
        java.util.List<String> names = new java.util.ArrayList<String>();
        for (String s : Sources.suggest(kw, 8)) if (!names.contains(s)) names.add(s);
        /* 本地字典只收过「已加载过的列表」的标题（刚启动时只有电影），
           凑不满就用短超时实时问一次采集站，保证电视剧/动漫/综艺这些也能联想出来。 */
        if (names.size() < 4 && kw.trim().length() >= 2) {
            String k = kw.trim();
            String[] cached = SUG_MEM.get(k);
            Long ts = SUG_TS.get(k);
            if (cached == null || ts == null || System.currentTimeMillis() - ts > 60000L) {
                java.util.List<String> live = Sources.suggestLive(k, 8);
                cached = live.toArray(new String[0]);
                SUG_MEM.put(k, cached);
                SUG_TS.put(k, System.currentTimeMillis());
                if (SUG_MEM.size() > 200) { SUG_MEM.clear(); SUG_TS.clear(); }
            }
            for (String s : cached) if (!names.contains(s)) names.add(s);
        }
        int lim = 0;
        for (String s : names) { if (lim++ >= 8) break; a.put(s); }
        JSONObject j = new JSONObject();
        j.put("list", a);
        sendJson(out, j.toString());
    }

    /** 一部片子的 JSON（搜索/列表/详情共用） */
    static JSONObject vodJson(Sources.Vod v) throws Exception {
        JSONObject o = new JSONObject();
        o.put("id", v.id);
        o.put("src", v.src);
        // 封面图要走本地 /img 代理，代理那边需要带 Referer 才不会被源站 403
        Sources.Src _ss = Sources.byKey(v.src);
        o.put("ref", _ss == null ? "" : _ss.referer);
        o.put("name", v.name);
        o.put("year", v.year);
        o.put("pic", v.pic);
        o.put("remarks", v.remarks);
        o.put("type", v.type);
        o.put("cat", v.cat);
        o.put("area", v.area);
        o.put("actor", v.actor);
        o.put("director", v.director);
        o.put("desc", v.desc);
        o.put("eps", v.epCount());
        JSONArray ls = new JSONArray();
        for (Sources.Line l : v.lines) {
            JSONObject lo = new JSONObject();
            lo.put("from", l.from);
            lo.put("n", l.eps.size());
            ls.put(lo);
        }
        o.put("lines", ls);
        return o;
    }

    /** 按演员找片：/api/actor?kw=周星驰（豆瓣人物 → 作品列表，前端拿片名去采集站搜） */
    private void apiActor(Req r, OutputStream out) throws Exception {
        String kw = r.q.containsKey("kw") ? r.q.get("kw") : "";
        long t0 = System.currentTimeMillis();
        String j = Douban.actorJson(kw);
        j = j.substring(0, j.length() - 1) + ",\"ms\":" + (System.currentTimeMillis() - t0) + "}";
        sendJson(out, j);
    }

    /**
     * 首页推荐（多个来源一次给齐）：/api/home?n=18
     *
     * 用户要求「首页全改成他们推荐的，一次多放几个」。这里把能直连的推荐源拼成一个数组：
     *   - 豆瓣猜你喜欢、豆瓣高分、豆瓣喜剧/动作/科幻（同一条 rexxar 接口换 tag）
     *   - 猫眼实时票房（piaofang 的 dashboard-ajax，免签名）
     * 每个区块 {key,title,tag,list:[{name,year,pic,score,box}]}，前端一行一块铺出来。
     */
    private void apiHome(Req r, OutputStream out) throws Exception {
        int n = 18;
        try { n = Integer.parseInt(r.q.get("n")); } catch (Throwable th) {}
        if (n < 6 || n > 30) n = 18;
        /* p=第几批（1 起）。「换一批」就是把它 +1：豆瓣那条接口用 start 翻页，
           实测 start=18 回来的是完全不同的一批片，不是同 18 部的重排。 */
        int p = 1;
        try { p = Integer.parseInt(r.q.get("p")); } catch (Throwable th) {}
        if (p < 1) p = 1;
        if (p > 12) p = 12;
        int start = (p - 1) * n;
        JSONObject j = new JSONObject();
        JSONArray blocks = new JSONArray();
        String[][] dou = new String[][]{
                {"db_guess", "豆瓣猜你喜欢", ""},
                {"db_top", "豆瓣高分", "豆瓣高分"},
                {"db_com", "豆瓣喜剧", "喜剧"},
                {"db_scifi", "豆瓣科幻", "科幻"},
                {"db_love", "豆瓣爱情", "爱情"},
        };
        for (String[] d : dou) {
            JSONObject b = new JSONObject();
            b.put("key", d[0]);
            b.put("title", d[1]);
            try {
                java.util.List<Douban.Item> l = Douban.recommend(d[2], n, start);
                JSONArray a = new JSONArray();
                for (Douban.Item it : l) {
                    JSONObject o = new JSONObject();
                    o.put("name", it.name);
                    o.put("year", it.year);
                    o.put("pic", it.pic);
                    o.put("score", it.score);
                    a.put(o);
                }
                b.put("list", a);
            } catch (Throwable t) { b.put("list", new JSONArray()); }
            blocks.put(b);
        }
        // 猫眼热映：带海报（m.maoyan.com 的 movieOnInfoList）
        JSONObject my = new JSONObject();
        my.put("key", "my_box");
        my.put("title", "猫眼热映");
        try { my.put("list", new JSONObject(Douban.maoyanJson(n)).optJSONArray("list")); }
        catch (Throwable t) { my.put("list", new JSONArray()); }
        blocks.put(my);
        // 2026-12-26：猫眼「即将上映」已去掉 —— 还没上映的片采集站必然搜不到，占着位没用。
        // 只保留「最受期待」那一条（第 1 批才有），另外补上豆瓣自己的 5 个榜。
        if (p == 1) {
            JSONObject ex = new JSONObject();
            ex.put("key", "my_expect");
            ex.put("title", "猫眼最受期待");
            try { ex.put("list", new JSONObject(Douban.maoyanExpectedJson(n)).optJSONArray("list")); }
            catch (Throwable t) { ex.put("list", new JSONArray()); }
            blocks.put(ex);
            // 豆瓣口碑榜/热榜：走 items(...,30) 打豆瓣的集合接口，warm() 已经预拉过 30 条，
            // 这里直接命内存缓存（用 18 会变成另一个 key，回源又慢）
            String[][] more = new String[][]{
                    {"movie_top250", "db_top250", "豆瓣电影 Top250"},
                    {"movie_weekly_best", "db_weekly", "一周口碑电影"},
                    {"tv_real_time_hotest", "db_tvhot", "实时热门剧集"},
                    {"tv_chinese_best_weekly", "db_tvcn", "华语口碑剧集"},
                    {"show_chinese_best_weekly", "db_show", "华语口碑综艺"},
            };
            for (String[] m : more) {
                JSONObject b = new JSONObject();
                b.put("key", m[1]);
                b.put("title", m[2]);
                try {
                    java.util.List<Douban.Item> l = Douban.items(m[0], 30);
                    JSONArray a = new JSONArray();
                    for (int q = 0; q < l.size() && q < n; q++) {
                        Douban.Item it = l.get(q);
                        JSONObject o = new JSONObject();
                        o.put("name", it.name);
                        o.put("year", it.year);
                        o.put("pic", it.pic);
                        o.put("score", it.score);
                        a.put(o);
                    }
                    b.put("list", a);
                } catch (Throwable t) { b.put("list", new JSONArray()); }
                blocks.put(b);
            }
        }
        // 豆瓣新片榜（movie_latest）—— 只第 1 批加
        if (p == 1) {
            JSONObject nb = new JSONObject();
            nb.put("key", "db_latest");
            nb.put("title", "豆瓣新片榜");
            try {
                java.util.List<Douban.Item> l = Douban.collectionItems("movie_latest", n);
                JSONArray a = new JSONArray();
                for (Douban.Item it : l) {
                    JSONObject o = new JSONObject();
                    o.put("name", it.name);
                    o.put("year", it.year);
                    o.put("pic", it.pic);
                    o.put("score", it.score);
                    a.put(o);
                }
                nb.put("list", a);
            } catch (Throwable t) { nb.put("list", new JSONArray()); }
            blocks.put(nb);
        }
        // 豆瓣剧集推荐（/tv/recommend，跟着「换一批」一起变）
        {
            JSONObject tb = new JSONObject();
            tb.put("key", "db_tvrec");
            tb.put("title", "豆瓣剧集推荐");
            try {
                java.util.List<Douban.Item> l = Douban.recommend("", n, start, true);
                JSONArray a = new JSONArray();
                for (Douban.Item it : l) {
                    JSONObject o = new JSONObject();
                    o.put("name", it.name);
                    o.put("year", it.year);
                    o.put("pic", it.pic);
                    o.put("score", it.score);
                    a.put(o);
                }
                tb.put("list", a);
            } catch (Throwable t) { tb.put("list", new JSONArray()); }
            blocks.put(tb);
        }
        j.put("blocks", blocks);
        j.put("p", p);
        sendJson(out, j.toString());
    }

    /** 豆瓣推荐：/api/rec?tag=喜剧&n=20（首页「豆瓣推荐」横条；点条目按片名去采集站找片） */
    private void apiRec(Req r, OutputStream out) throws Exception {
        String tag = r.q.containsKey("tag") ? r.q.get("tag") : "";
        int n = 20;
        try { n = Integer.parseInt(r.q.get("n")); } catch (Throwable th) {}
        if (n < 1 || n > 50) n = 20;
        sendJson(out, Douban.recJson(tag, n));
    }

    /** 排行榜：/api/rank?coll=movie_top250&n=30 */
    private void apiRank(Req r, OutputStream out) throws Exception {
        String coll = r.q.containsKey("coll") ? r.q.get("coll") : "movie_top250";
        int n = 30;
        try { n = Integer.parseInt(r.q.get("n")); } catch (Throwable th) {}
        if (n < 1 || n > 100) n = 30;
        long t0 = System.currentTimeMillis();
        Douban.warm();
        sendJson(out, Douban.json(coll, n, System.currentTimeMillis() - t0));
    }

    /**
     * 随机选一部：/api/random?min=4.0&type=movie|tv|any
     * min 已由前端严格校验（一位整数 + 可选一位小数），这里再兜一层。
     * 只从豆瓣榜单池里挑 —— 榜单里的片子有评分，采集站也基本都收录。
     */
    private void apiRandom(Req r, OutputStream out) throws Exception {
        String ms = r.q.containsKey("min") ? r.q.get("min") : "4.0";
        String ty = r.q.containsKey("type") ? r.q.get("type") : "any";
        double min = 4.0;
        try { min = Double.parseDouble(ms); } catch (Throwable th) { min = 4.0; }
        if (min < 0) min = 0;
        if (min > 9.9) min = 9.9;
        long t0 = System.currentTimeMillis();
        java.util.List<Douban.Item> pool = Douban.pool();
        java.util.List<Douban.Item> cand = new java.util.ArrayList<Douban.Item>();
        for (Douban.Item it : pool) {
            // score < 0 表示豆瓣没给评分（未知）。以前写成 it.score >= 0 && it.score < min，
            // 未知分就被留下了 —— 用户勾了「屏蔽低于 4.0」，结果抽到一部 -1 分的，
            // 界面显示「-1 分」，等于筛选没生效。未知分一律当不合格处理。
            if (min > 0 && (it.score < 0 || it.score < min)) continue;
            if ("movie".equals(ty) && !"movie".equals(it.type)) continue;
            if ("tv".equals(ty) && !"tv".equals(it.type)) continue;
            cand.add(it);
        }
        JSONObject j = new JSONObject();
        j.put("ms", System.currentTimeMillis() - t0);
        j.put("pool", pool.size());
        j.put("cand", cand.size());
        if (cand.isEmpty()) {
            j.put("list", new JSONArray());
            sendJson(out, j.toString());
            return;
        }
        java.util.Random rnd = new java.util.Random();
        JSONArray a = new JSONArray();
        // 给 3 个候选，界面上做成"抽卡"滚动，最后一个停住
        java.util.List<Integer> idx = new java.util.ArrayList<Integer>();
        for (int i = 0; i < cand.size(); i++) idx.add(i);
        java.util.Collections.shuffle(idx, rnd);
        for (int k = 0; k < Math.min(3, idx.size()); k++) {
            Douban.Item it = cand.get(idx.get(k));
            JSONObject o = new JSONObject();
            o.put("name", it.name);
            o.put("year", it.year);
            o.put("pic", it.pic);
            o.put("score", it.score);
            o.put("type", it.type);
            o.put("card", it.card);
            a.put(o);
        }
        j.put("list", a);
        sendJson(out, j.toString());
    }

    /** 投屏状态（页面轮询用，也方便悬浮窗跟主界面共用一份真值） */
    private void apiCastState(OutputStream out) throws Exception {
        sendJson(out, CastCtl.stateJson());
    }

    /** 投屏遥控：/api/cast/ctl?op=toggle&arg=0 */
    private void apiCastCtl(Req r, OutputStream out) throws Exception {
        // 参数名兼容：do/pos/v 是调试脚本和文档里用的写法，op/arg 是内部写法。
        // 以前只认 op/arg —— 用 do=pause 调用时 op 为空串，CastCtl.ctl 直接返回 false，
        // 表现是「接口返回 200 但遥控没反应」，非常难查。
        String op = r.q.containsKey("op") ? r.q.get("op")
                  : (r.q.containsKey("do") ? r.q.get("do") : "");
        String arg = r.q.containsKey("arg") ? r.q.get("arg")
                   : (r.q.containsKey("pos") ? r.q.get("pos")
                   : (r.q.containsKey("v") ? r.q.get("v") : "0"));
        if ("next".equals(op)) op = "nextep";
        if ("prev".equals(op)) op = "prevep";
        boolean ok = CastCtl.ctl(op, arg);
        sendJson(out, "{\"ok\":" + ok + ",\"state\":" + CastCtl.stateJson() + "}");
    }

    private void apiSearch(Req r, OutputStream out) throws Exception {
        String kw = r.q.containsKey("kw") ? r.q.get("kw") : "";
        if (kw.trim().length() == 0) { sendJson(out, "{\"list\":[]}"); return; }
        long t0 = System.currentTimeMillis();
        // only=1：只搜「自己加的源 + 13 个可选源」（搜索栏上方那个布尔开关，2026-12-26 加）
        final boolean onlyUser = "1".equals(r.q.get("only"));
        // st=1：只留短剧类结果（短剧页那个搜索框用的）
        boolean onlyShort = "1".equals(r.q.get("st"));
        // fuzzy=1：模糊匹配开关（和「只看自己加的源」同一个开关条，默认开）。
        //   开着 = 精确词和纠错词**一起搜**、合并去重后按相似度排（2026-12-26 用户要求：
        //   「开着模糊匹配就得是模糊的」，不能等精确搜不到才纠错 —— 精确搜回一堆不相干的就算白搜）。
        boolean fuzzy = "1".equals(r.q.get("fuzzy"));
        final String kwt = kw.trim();
        String fix = null, how = null;
        List<Sources.Vod> vs;
        if (!fuzzy) {
            vs = onlyUser ? Sources.searchUser(kwt) : Sources.searchAll(kwt);
        } else {
            vs = new java.util.ArrayList<Sources.Vod>();
            // ① 纠错词：豆瓣 rexxar 搜索对错别字最宽容（流浪地求 → 流浪地球）
            String corr = Fuzzy.pick(kwt, Fuzzy.doubanTitles(kwt, 10));
            if (corr != null) how = "douban";
            // ② 豆瓣不行（403 冷却中）就试必应拼写建议（绝命读师 → 绝命毒师）
            if (corr == null) {
                corr = Fuzzy.pick(kwt, Fuzzy.bingTitles(kwt, 10));
                if (corr != null) how = "bing";
            }
            // ③ 精确词 + 纠错词并行搜（一次总耗时，不用等两轮）
            List<Sources.Vod> all = new java.util.ArrayList<Sources.Vod>();
            try {
                java.util.concurrent.Future<List<Sources.Vod>> f1 = Sources.POOL.submit(
                        new java.util.concurrent.Callable<List<Sources.Vod>>() {
                            public List<Sources.Vod> call() {
                                return onlyUser ? Sources.searchUser(kwt) : Sources.searchAll(kwt);
                            }
                        });
                java.util.concurrent.Future<List<Sources.Vod>> f2 = null;
                if (corr != null) {
                    final String fc = corr;
                    f2 = Sources.POOL.submit(new java.util.concurrent.Callable<List<Sources.Vod>>() {
                        public List<Sources.Vod> call() {
                            return onlyUser ? Sources.searchUser(fc) : Sources.searchAll(fc);
                        }
                    });
                }
                try { all.addAll(f1.get(14, java.util.concurrent.TimeUnit.SECONDS)); }
                catch (Throwable t) { Log.w("fuzzy f1 " + t); }
                if (f2 != null) {
                    try { all.addAll(f2.get(14, java.util.concurrent.TimeUnit.SECONDS)); }
                    catch (Throwable t) { Log.w("fuzzy f2 " + t); }
                }
            } catch (Throwable t) { Log.w("fuzzy submit " + t); }
            if (!all.isEmpty()) {
                vs = Sources.merge(all, kwt);
                // merge 的排序是「精确同名优先、再按集数」；开着模糊时按与原词的相似度排
                final String sk = kwt;
                java.util.Collections.sort(vs, new java.util.Comparator<Sources.Vod>() {
                    public int compare(Sources.Vod a, Sources.Vod b) {
                        double sa = Fuzzy.sim(sk, a.name), sb = Fuzzy.sim(sk, b.name);
                        if (sa != sb) return sa > sb ? -1 : 1;
                        int ca = a.epCount(), cb = b.epCount();
                        if (ca != cb) return cb - ca;
                        return a.name.compareTo(b.name);
                    }
                });
                fix = corr;
            }
            // ④ 纠错词也搜不到 → 关键词截短再搜一次，本地按相似度筛（只留真像原词的）
            if (vs.isEmpty()) {
                for (String c : Fuzzy.shrink(kwt)) {
                    List<Sources.Vod> t = onlyUser ? Sources.searchUser(c) : Sources.searchAll(c);
                    List<Sources.Vod> keep = Fuzzy.filterBySim(t, kwt, 0.5);
                    if (!keep.isEmpty()) { vs = keep; fix = c; how = "cut"; break; }
                }
            }
        }
        JSONArray a = new JSONArray();
        for (Sources.Vod v : vs) {
            if (onlyShort && !Cats.isShort(v.cat) && !Cats.isShort(v.type)) continue;
            a.put(vodJson(v));
        }
        JSONObject j = new JSONObject();
        j.put("list", a);
        j.put("ms", System.currentTimeMillis() - t0);
        if (fix != null) { j.put("fix", fix); j.put("how", how); }
        sendJson(out, j.toString());
    }

    /**
     * 按 src+id 找回一部片子：内存缓存 → ac=detail&ids(按主键) → 按片名搜。
     *
     * 2026-11-29 之前只有内存缓存这一条路，缓存是 LRU 且进程重启即空，
     * 于是「收藏栏点进去读不到线路和选集」——收藏全废。这里补齐后两条。
     */
    private static Sources.Vod resolve(String src, String id, String name) {
        Sources.Vod v = Sources.cached(src, id);
        if (v != null) return v;
        Sources.Src s = Sources.byKey(src);
        if (s == null) return null;
        v = Sources.detailById(s, id, 8000);
        if (v == null && name != null && name.length() > 0) v = Sources.byName(s, name, id, 8000);
        return v;
    }

    /**
     * 片子详情：/api/detail?src=&id=&name=[&all=1]
     *
     * all=1 时返回**跨源合并**后的线路表（等于在搜索页看到的那一份）。
     * 为什么需要：搜索结果是跨源合并的一条片子挂 N 个源的线路，但按 id→源
     * 只能复原出它自己那个源的几条。收藏页拿着合并后的线路表去点第 3 条，
     * 后端只认 2 条 —— 索引必然错位（老「A出B」）。要恢复齐全的线路表，只能
     * 再按片名全网搜一次再合并。慢（几秒），所以只在前端发现索引对不上时调。
     */
    private void apiDetail(Req r, OutputStream out) throws Exception {
        String src = r.q.containsKey("src") ? r.q.get("src") : "";
        String id = r.q.containsKey("id") ? r.q.get("id") : "";
        String name = r.q.containsKey("name") ? r.q.get("name") : "";
        boolean all = "1".equals(r.q.containsKey("all") ? r.q.get("all") : "");
        Sources.Vod v = resolve(src, id, name);
        if (all && name != null && name.length() > 0) {
            java.util.List<Sources.Vod> merged = Sources.searchAll(name);
            Sources.Vod hit = null;
            for (Sources.Vod x : merged) {
                if (src.equals(x.src) && id.equals(x.id)) { hit = x; break; }
            }
            if (hit == null) {
                for (Sources.Vod x : merged) {
                    if (x.name != null && x.name.equals(name)) { hit = x; break; }
                }
            }
            if (hit == null && !merged.isEmpty()) hit = merged.get(0);
            // 只有合并结果更全才替换，别把本来正常的单源结果换掉
            if (hit != null && (v == null || hit.lines.size() >= v.lines.size())) v = hit;
        }
        if (v == null) {
            String why = (Sources.byKey(src) == null) ? "no source" : "not found";
            sendJson(out, "{\"err\":\"" + why + "\"}");
            return;
        }
        sendJson(out, vodJson(v).toString());
    }

    /**
     * 播放：src + id + line（线路下标）。
     * 返回该线路下所有集的「代播放地址」= /proxy?u=...&r=...
     * 这样前端拿到的就是可以直接喂给 hls.js 的地址，不需要再拼。
     */
    private void apiPlay(Req r, OutputStream out) throws Exception {
        /* lid：流式线路附带的精确句柄，直接命中该条 Line 对象，毫秒级出选集，
           不经过合并大列表下标，绝不串线。 */
        String lid = r.q.get("lid");
        if (lid != null && lid.length() > 0) {
            LRef ref = LREFS.get(lid);
            if (ref != null && ref.line != null && ref.line.eps != null && !ref.line.eps.isEmpty()) {
                sendJson(out, lrefJson(lid, ref).toString());
                return;
            }
        }
        String src = r.q.containsKey("src") ? r.q.get("src") : "";
        String id = r.q.containsKey("id") ? r.q.get("id") : "";
        int line = 0;
        try { line = Integer.parseInt(r.q.containsKey("line") ? r.q.get("line") : "0"); }
        catch (Throwable t) {}

        String name = r.q.containsKey("name") ? r.q.get("name") : "";
        Sources.Vod v = resolve(src, id, name);
        if (v == null) {
            // 分两种情况给前端不同提示：源被删了，跟「源还在但这部片没了」。
            String why = (Sources.byKey(src) == null) ? "no source" : "not found";
            sendJson(out, "{\"err\":\"" + why + "\"}");
            return;
        }
        if (v.lines.isEmpty()) { sendJson(out, "{\"err\":\"no line\"}"); return; }
        if (line < 0 || line >= v.lines.size()) {
            /* 线路表变了：缓存丢了之后按 id 复原出来的是单源线路，条数往往比
               收藏/详情页上看到的合并线路少。以前这里默默归零继续播 —— 用户
               点的是「红牛·线路2」，播出来是「非凡线路1」，也就是老「A出B」。
               现在如实告诉前端，让它重新拉一次线路表。 */
            sendJson(out, "{\"err\":\"line changed\",\"lines\":" + v.lines.size() + "}");
            return;
        }

        Sources.Line l = v.lines.get(line);
        Sources.Src s = Sources.byKey(srcOf(v, l));
        String referer = (s == null) ? "" : s.referer;
        JSONArray eps = new JSONArray();
        for (Sources.Ep e : l.eps) {
            JSONObject o = new JSONObject();
            o.put("name", e.name);
            String full = Proxy.abs(playBase(v, l, e.url), e.url);
            o.put("u", full);
            o.put("r", referer);
            o.put("proxy", "/proxy?u=" + Sources.enc(full) + "&r=" + Sources.enc(referer));
            eps.put(o);
        }
        JSONObject j = new JSONObject();
        j.put("name", v.name);
        j.put("lineName", l.from);
        j.put("lines", v.lines.size());
        j.put("line", line);
        j.put("eps", eps);
        sendJson(out, j.toString());
    }

    /** 这条线路到底属于哪个源：合并后的线路自带 src，裸线路才回落到条目自身的 src */
    static String srcOf(Sources.Vod v, Sources.Line l) {
        if (l != null && l.src != null && l.src.length() > 0) return l.src;
        return v.src;
    }

    /** 相对路径的集按源站域名补全（跨源合并后 base 必须取线路自己那个源） */
    static String playBase(Sources.Vod v, Sources.Line l, String url) {
        if (url.startsWith("http")) return url;
        Sources.Src s = Sources.byKey(srcOf(v, l));
        return (s == null) ? url : s.base;
    }

    /**
     * 添加离线任务：/api/dl/add?src=&id=&line=&ep=
     * 服务端自己回头查一遍选集，拿到真实 m3u8 地址和 Referer 再落任务，
     * 前端不用把这些东西传回来（省得参数对不上）。
     */
    private void apiDlAdd(Req r, OutputStream out) throws Exception {
        String src = r.q.containsKey("src") ? r.q.get("src") : "";
        String id = r.q.containsKey("id") ? r.q.get("id") : "";
        int line = 0, ep = 0;
        try { line = Integer.parseInt(r.q.get("line")); } catch (Throwable t) {}
        try { ep = Integer.parseInt(r.q.get("ep")); } catch (Throwable t) {}

        Sources.Vod v = Sources.cached(src, id);
        if (v == null) { sendJson(out, "{\"err\":\"片源信息已过期，重新搜索一次\"}"); return; }
        if (v.lines.isEmpty()) { sendJson(out, "{\"err\":\"没有可用线路\"}"); return; }
        if (line < 0 || line >= v.lines.size()) {
            sendJson(out, "{\"err\":\"线路已变化，重新进一次详情页\"}"); return;
        }
        Sources.Line l = v.lines.get(line);
        if (ep < 0 || ep >= l.eps.size()) { sendJson(out, "{\"err\":\"集号越界\"}"); return; }
        Sources.Src s = Sources.byKey(srcOf(v, l));
        String referer = (s == null) ? "" : s.referer;
        Sources.Ep e = l.eps.get(ep);

        DlStore.Task t = new DlStore.Task();
        t.id = String.valueOf(System.currentTimeMillis());
        t.src = src;
        t.vodId = id;
        t.vodName = v.name;
        t.pic = v.pic;
        t.epIdx = ep;
        t.epName = e.name;
        t.referer = referer;
        t.playlist = Proxy.abs(playBase(v, l, e.url), e.url);
        t.baseUrl = t.playlist;
        t.state = 0;
        t.ts = System.currentTimeMillis();
        DlStore.init();
        DlStore.add(t);
        DlService.start();

        JSONObject j = new JSONObject();
        j.put("ok", 1);
        j.put("id", t.id);
        j.put("name", t.vodName + " " + t.epName);
        sendJson(out, j.toString());
    }

    private void apiDlList(OutputStream out) throws Exception {
        DlStore.init();
        JSONArray a = new JSONArray();
        for (DlStore.Task t : DlStore.all()) {
            JSONObject o = t.json();
            o.put("pct", t.pct());
            o.put("local", new java.io.File(DlStore.dirOf(t.id), "index.m3u8").exists());
            // 界面要实时显示：速度 / 并发数 / 预计剩余时间（2026-12-26 用户要求）
            o.put("conn", DlService.limit());
            o.put("spd", Math.round(DlService.speed() * 100) / 100.0);
            a.put(o);
        }
        JSONObject j = new JSONObject();
        j.put("list", a);
        sendJson(out, j.toString());
    }

    private void apiDlDel(Req r, OutputStream out) throws Exception {
        String id = r.q.containsKey("id") ? r.q.get("id") : "";
        DlStore.init();
        DlStore.remove(id);
        // 顺手删文件
        try {
            java.io.File d = new java.io.File(DlStore.dirOf(id).getParentFile(), id);
            if (d.exists()) {
                java.io.File[] fs = d.listFiles();
                if (fs != null) for (java.io.File f : fs) f.delete();
                d.delete();
            }
        } catch (Throwable t) {}
        sendJson(out, "{\"ok\":1}");
    }

    private void apiDlRetry(Req r, OutputStream out) throws Exception {
        String id = r.q.containsKey("id") ? r.q.get("id") : "";
        DlStore.init();
        DlStore.Task t = DlStore.get(id);
        if (t != null) { t.state = 0; t.err = ""; DlStore.save(); DlService.start(); }
        sendJson(out, "{\"ok\":1}");
    }

    /** 离线任务的本地清单：分片地址改写成 /localseg */
    private void localPlaylist(Req r, OutputStream out) throws Exception {
        String id = r.q.containsKey("t") ? r.q.get("t") : "";
        DlStore.init();
        java.io.File f = new java.io.File(DlStore.dirOf(id), "index.m3u8");
        if (!f.exists()) { send(out, 404, "text/plain", "no local".getBytes("UTF-8"), null); return; }
        String text = new String(Net.readAll(new java.io.FileInputStream(f)), "UTF-8");
        StringBuilder sb = new StringBuilder();
        for (String ln : text.split("\n")) {
            String s = ln.trim();
            if (s.length() == 0) { sb.append('\n'); continue; }
            if (s.startsWith("#")) { sb.append(s).append('\n'); continue; }
            if (s.endsWith(".ts")) {
                sb.append("/localseg?t=").append(Sources.enc(id)).append("&n=")
                  .append(Sources.enc(s)).append('\n');
            } else sb.append(s).append('\n');
        }
        send(out, 200, "application/vnd.apple.mpegURL", sb.toString().getBytes("UTF-8"),
                -1, 0, null, DLNA_HDR);
    }

    private void localSeg(Req r, OutputStream out) throws Exception {
        String id = r.q.containsKey("t") ? r.q.get("t") : "";
        String n = r.q.containsKey("n") ? r.q.get("n") : "";
        if (n.indexOf("..") >= 0 || n.indexOf('/') >= 0 || n.indexOf('\\') >= 0) {
            send(out, 400, "text/plain", "bad".getBytes("UTF-8"), null); return;
        }
        DlStore.init();
        java.io.File f = new java.io.File(DlStore.dirOf(id), n);
        if (!f.exists()) { send(out, 404, "text/plain", "no seg".getBytes("UTF-8"), null); return; }
        byte[] b = Net.readAll(new java.io.FileInputStream(f));
        send(out, 200, "video/mp2t", b, null);
    }

    static boolean castOk(Req r) {
        String k = r.q.containsKey("k") ? r.q.get("k") : "";
        String t = CAST_TOKEN;
        return t != null && t.length() > 0 && t.equals(k);
    }

    /**
     * 投屏响应的 DLNA 头。
     *
     * 少了这几行，不少电视（尤其老款）会认为「这不是一个可播放的媒体」，
     * 明明拿到 200 也直接黑屏 —— 这是 DLNA 的经典坑，不是代码逻辑问题。
     * 电视收到 transferMode=Streaming 才知道要边下边播；
     * contentFeatures 里的 OP=01 表示支持 Range，seek 才有意义。
     */
    static final String DLNA_HDR =
            "transferMode.dlna.org: Streaming\r\n"
          + "contentFeatures.dlna.org: DLNA.ORG_OP=01;DLNA.ORG_CI=0;"
          + "DLNA.ORG_FLAGS=01700000000000000000000000000000\r\n"
          + "Accept-Ranges: bytes\r\n";
    /* 这里以前还有一行 Access-Control-Allow-Origin，而 send() 自己也会加一行，
       结果响应里出现两个同名头。浏览器（WebView / Chromium 内核的接收端）
       遇到重复的 ACAO 直接判 CORS 失败 —— 电视端表现就是「地址拿到了但黑屏」。
       所以 ACAO 只在 send() 里加一次。 */

    /**
     * /api/cast/url2?src=&id=&line=&ep=&mode=hls|ts
     *
     * 和 /api/cast/url 的区别：**只收「哪部片、第几线路、第几集」，地址由这里自己解析**。
     * 旧接口要前端把 m3u8 地址和 Referer 传过来，一旦前端某个分支拿到 undefined，
     * 电视就会收到 /cast/proxy?u=undefined&r=undefined，然后黑屏（实测发生过）。
     * 现在地址不让前端碰，这类错误从根上没了。
     */
    private void apiCastUrl2(Req r, OutputStream out) throws Exception {
        String src = r.q.containsKey("src") ? r.q.get("src") : "";
        String id = r.q.containsKey("id") ? r.q.get("id") : "";
        int line = 0, ep = 0;
        try { line = Integer.parseInt(r.q.get("line")); } catch (Throwable t) {}
        try { ep = Integer.parseInt(r.q.get("ep")); } catch (Throwable t) {}
        String mode = r.q.containsKey("mode") ? r.q.get("mode") : "hls";

        JSONObject j = new JSONObject();
        if (CAST_TOKEN == null) CAST_TOKEN = newToken();
        String ip = Platform.lanIp();
        if (ip == null) { j.put("err", "没连上 WiFi"); sendJson(out, j.toString()); return; }

        Sources.Vod v = Sources.cached(src, id);
        if (v == null) { j.put("err", "片源信息已过期，回 App 重新进一次详情"); sendJson(out, j.toString()); return; }
        if (v.lines.isEmpty()) { j.put("err", "没有可用线路"); sendJson(out, j.toString()); return; }
        if (line < 0 || line >= v.lines.size()) {
            j.put("err", "线路已变化，回 App 重新进一次详情");
            sendJson(out, j.toString()); return;
        }
        Sources.Line l = v.lines.get(line);
        if (l.eps == null || l.eps.isEmpty()) { j.put("err", "这条线路没有可播的集"); sendJson(out, j.toString()); return; }
        if (ep < 0 || ep >= l.eps.size()) ep = 0;
        Sources.Ep e = l.eps.get(ep);
        Sources.Src s = Sources.byKey(srcOf(v, l));
        String referer = (s == null) ? "" : s.referer;
        String full = Proxy.abs(playBase(v, l, e.url), e.url);

        String base = "http://" + ip + ":" + PORT;
        String url;
        if ("ts".equals(mode)) {
            url = base + "/cast/single?u=" + Sources.enc(full)
                    + "&r=" + Sources.enc(referer) + "&k=" + CAST_TOKEN;
        } else {
            url = base + "/cast/proxy?u=" + Sources.enc(full)
                    + "&r=" + Sources.enc(referer) + "&k=" + CAST_TOKEN;
        }
        j.put("url", url);
        j.put("ip", ip);
        j.put("mode", mode);
        j.put("epName", e.name == null ? "" : e.name);
        j.put("eps", l.eps.size());
        j.put("line", line);
        sendJson(out, j.toString());
    }

    static String newToken() {
        StringBuilder sb = new StringBuilder();
        java.util.Random rd = new java.util.Random();
        for (int i = 0; i < 20; i++) sb.append("0123456789abcdef".charAt(rd.nextInt(16)));
        return sb.toString();
    }

    /**
     * /cast/single?u=<m3u8>&r=<Referer>&k=<token>  ——「转封装」模式
     *
     * 给不认 HLS(.m3u8) 的老电视用：把整集的 TS 分片按顺序拼成**一条 MPEG-TS 流**，
     * 直接以 video/mp2t 推给电视。不做转码，只是把本来就是 MPEG-TS 的分片首尾相接，
     * 所以画面质量一点不掉、CPU 几乎不占（解码还是电视自己干）。
     *
     * 代价：这是「一条流」，没法按字节 Range 定位，所以**拖进度条会回到开头**。
     * 能播 vs 能拖，老电视只能二选一，界面上让用户自己选。
     */
    private void castSingle(Req r, OutputStream out) throws Exception {
        if (!castOk(r)) { send(out, 403, "text/plain", "forbidden".getBytes("UTF-8"), null); return; }
        String u = r.q.containsKey("u") ? r.q.get("u") : "";
        String ref = r.q.containsKey("r") ? r.q.get("r") : "";
        if (u.length() == 0 || "undefined".equals(u) || "null".equals(u)) {
            send(out, 400, "text/plain", "no u".getBytes("UTF-8"), null);
            return;
        }
        // 先解析出真正的分片清单（主清单 -> 子清单 -> 分片数组）
        List<String> segs = null;
        String ref2 = ref;
        Net.Resp resp = Net.get(u, ref, null, 0, 15000);
        if (!resp.ok() || resp.body == null) { send(out, 502, "text/plain", "upstream".getBytes("UTF-8"), null); return; }
        String t1 = resp.text().trim();
        if (t1.startsWith("<")) {
            String inner = Proxy.extractM3u8(t1, u);
            if (inner != null && !inner.equals(u)) {
                try { java.net.URL pu = new java.net.URL(u);
                    ref2 = pu.getProtocol() + "://" + pu.getHost() + "/"; } catch (Throwable th) {}
                u = inner;
                resp = Net.get(u, ref2, null, 0, 15000);
                if (resp.ok() && resp.body != null) t1 = resp.text().trim();
            }
        }
        if (t1.startsWith("#EXTM3U") && t1.indexOf("#EXTINF") < 0) {
            // 还是主清单：取第一条变体
            String inner = Proxy.firstVariant(t1, u);
            if (inner != null) {
                resp = Net.get(inner, ref2, null, 0, 15000);
                if (resp.ok() && resp.body != null) { u = inner; t1 = resp.text().trim(); }
            }
        }
        if (!t1.startsWith("#EXTM3U") || t1.indexOf("#EXTINF") < 0) {
            send(out, 502, "text/plain", "not a segment playlist".getBytes("UTF-8"), null);
            return;
        }
        segs = Proxy.segUrls(t1, u);
        Log.i("castSingle segs=" + segs.size() + " u=" + u);

        // 拼流：不写 Content-Length（长度要先把全部分片 heads 一遍，太贵），
        // 用 chunked 传给电视。DLNA 头照给。
        StringBuilder h = new StringBuilder();
        h.append("HTTP/1.1 200 OK\r\n");
        h.append("Content-Type: video/mp2t\r\n");
        h.append("Transfer-Encoding: chunked\r\n");
        // 这条路径是手写响应头、不走 send()，所以 CORS 头要在这里补（只补一次）
        h.append("Access-Control-Allow-Origin: *\r\n");
        h.append(DLNA_HDR);
        h.append("Connection: close\r\n\r\n");
        out.write(h.toString().getBytes("UTF-8"));
        int sent = 0;
        long t0 = System.currentTimeMillis();
        for (String seg : segs) {
            // 整条流最多推 20 分钟，防止某个源站卡住时这条连接一直挂着占线程
            if (System.currentTimeMillis() - t0 > 20 * 60 * 1000L) {
                Log.w("castSingle timeout");
                break;
            }
            byte[] b = Proxy.getCache(seg);
            if (b == null || b.length == 0) {
                Net.Resp rs = Net.get(seg, ref2, null, 0, 15000);
                if (!rs.ok() || rs.body == null || rs.body.length == 0) continue;
                b = rs.body;
                Proxy.putCache(seg, b);
            }
            try {
                out.write((Integer.toHexString(b.length) + "\r\n").getBytes("UTF-8"));
                out.write(b);
                out.write("\r\n".getBytes("UTF-8"));
                out.flush();
            } catch (Throwable w) {
                // 电视那头断开了（换台、关机、用户取消），立刻收工别再拉后面的分片
                Log.i("castSingle client gone at seg " + sent);
                break;
            }
            sent++;
        }
        out.write("0\r\n\r\n".getBytes("UTF-8"));
        out.flush();
        Log.i("castSingle done segs=" + sent);
    }

    /** 给前端一个可以直接丢给电视的地址：http://<局域网IP>:8686/cast/local?t=xx&k=yy */
    private void apiCastUrl(Req r, OutputStream out) throws Exception {
        String id = r.q.containsKey("t") ? r.q.get("t") : "";
        String onUrl = r.q.containsKey("u") ? r.q.get("u") : "";
        String onRef = r.q.containsKey("r") ? r.q.get("r") : "";
        if (CAST_TOKEN == null) {
            StringBuilder sb = new StringBuilder();
            java.util.Random rd = new java.util.Random();
            for (int i = 0; i < 20; i++) sb.append("0123456789abcdef".charAt(rd.nextInt(16)));
            CAST_TOKEN = sb.toString();
        }
        String ip = Platform.lanIp();
        JSONObject j = new JSONObject();
        if (ip == null) { j.put("err", "没连上 WiFi"); sendJson(out, j.toString()); return; }
        if (onUrl.length() > 0) {
            j.put("url", "http://" + ip + ":" + PORT + "/cast/proxy?u=" + Sources.enc(onUrl)
                    + "&r=" + Sources.enc(onRef) + "&k=" + CAST_TOKEN);
        } else {
            j.put("url", "http://" + ip + ":" + PORT + "/cast/local?t=" + Sources.enc(id) + "&k=" + CAST_TOKEN);
        }
        j.put("ip", ip);
        sendJson(out, j.toString());
    }

    private void castLocal(Req r, OutputStream out) throws Exception {
        if (!castOk(r)) { send(out, 403, "text/plain", "forbidden".getBytes("UTF-8"), null); return; }
        String id = r.q.containsKey("t") ? r.q.get("t") : "";
        String k = r.q.get("k");
        DlStore.init();
        java.io.File f = new java.io.File(DlStore.dirOf(id), "index.m3u8");
        if (!f.exists()) { send(out, 404, "text/plain", "no local".getBytes("UTF-8"), null); return; }
        String text = new String(Net.readAll(new java.io.FileInputStream(f)), "UTF-8");
        StringBuilder sb = new StringBuilder();
        for (String ln : text.split("\n")) {
            String s = ln.trim();
            if (s.length() == 0) { sb.append('\n'); continue; }
            if (s.startsWith("#")) { sb.append(s).append('\n'); continue; }
            if (s.endsWith(".ts")) {
                sb.append("/cast/seg?t=").append(Sources.enc(id))
                  .append("&n=").append(Sources.enc(s))
                  .append("&k=").append(k).append('\n');
            } else sb.append(s).append('\n');
        }
        send(out, 200, "application/vnd.apple.mpegURL", sb.toString().getBytes("UTF-8"),
                -1, 0, null, DLNA_HDR);
    }

    /**
     * 在线投屏代理。和 /proxy 一样要带 Referer 去源站取，
     * 区别是清单里的分片地址必须改写成 /cast/proxy（同样带 token），
     * 否则电视去请求 /proxy 会被 403。
     */
    /** 投屏清单里给电视的地址前缀。相对路径（/cast/proxy?...）部分电视解析不对，
     *  统一补成绝对地址，电视拿到就能直接请求。 */
    private String castBase() {
        return "http://" + Platform.lanIp() + ":" + PORT;
    }

    private void castProxy(Req r, OutputStream out) throws Exception {
        if (!castOk(r)) { send(out, 403, "text/plain", "forbidden".getBytes("UTF-8"), null); return; }
        String u = r.q.containsKey("u") ? r.q.get("u") : "";
        String ref = r.q.containsKey("r") ? r.q.get("r") : "";
        String k = r.q.get("k");
        if (u.length() == 0) { send(out, 400, "text/plain", "no u".getBytes("UTF-8"), null); return; }
        // 只有带投屏令牌的请求才可能指向内网（自己的分片地址），其余一律拒。
        if (isPrivateUrl(u) && !r.q.containsKey("k")) {
            send(out, 403, "text/plain", "private host blocked".getBytes("UTF-8"), null);
            return;
        }

        // 分片先吃手机侧缓存。投屏和本机播放最大的差别就在这里：
        // 电视没有分片下载器、不会并发预取，它只会有一下没一下地发单连接请求。
        // 如果这里无脑回源，那前面 prefetch 攒的 22 片等于白攒，电视端必然卡。
        String low = u.toLowerCase();
        boolean maybeList = low.indexOf(".m3u8") >= 0 || low.indexOf("m3u8?") >= 0;
        if (!maybeList) {
            Proxy.noteSeg(u, ref);
            byte[] hit = Proxy.getCache(u);
            if (hit != null && hit.length > 0) {
                String ct0 = u.endsWith(".ts") ? "video/mp2t" : "application/octet-stream";
                long st0 = parseRange(r.range);
                if (st0 > 0 && st0 < hit.length) {
                    int n0 = (int) (hit.length - st0);
                    byte[] cut0 = new byte[n0];
                    System.arraycopy(hit, (int) st0, cut0, 0, n0);
                    send(out, 206, ct0, cut0, hit.length, st0);
                } else {
                    send(out, 200, ct0, hit, null);
                }
                return;
            }
        }

        Net.Resp resp = null;
        if (!maybeList) {
            byte[] sb = Proxy.fetchShared(u, ref, 24000);
            if (sb != null && sb.length > 0) {
                resp = new Net.Resp();
                resp.code = 200; resp.body = sb; resp.ctype = ctOf(u, "");
            }
        }
        if (resp == null) resp = Net.get(u, ref, null, 0, 20000);
        if (!resp.ok() || resp.body == null || resp.body.length == 0) {
            send(out, 502, "text/plain", "upstream fail".getBytes("UTF-8"), null);
            return;
        }
        String body = resp.text();
        String bt = body.trim();
        if (bt.startsWith("#EXTM3U")) {
            String rw = Proxy.rewrite(bt, u, ref);
            rw = rw.replace("/proxy?u=", castBase() + "/cast/proxy?k=" + k + "&u=");
            if (bt.indexOf("#EXTINF") >= 0) {
                Proxy.registerPlaylist(u, bt, ref);
            }
            send(out, 200, "application/vnd.apple.mpegURL", rw.getBytes("UTF-8"),
                    -1, 0, null, DLNA_HDR);
            return;
        }
        // HTML 播放页：挖出真 m3u8 再来一次
        if (bt.startsWith("<") || resp.ctype.indexOf("html") >= 0) {
            String inner = Proxy.extractM3u8(bt, u);
            if (inner != null && !inner.equals(u)) {
                String ref2 = ref;
                try {
                    java.net.URL pu = new java.net.URL(u);
                    ref2 = pu.getProtocol() + "://" + pu.getHost() + "/";
                } catch (Throwable t2) {}
                Net.Resp r2 = Net.get(inner, ref2, null, 0, 20000);
                if (r2.ok() && r2.body != null) {
                    String t2 = r2.text().trim();
                    if (t2.startsWith("#EXTM3U")) {
                        String rw = Proxy.rewrite(t2, inner, ref2);
                        rw = rw.replace("/proxy?u=", castBase() + "/cast/proxy?k=" + k + "&u=");
                        if (t2.indexOf("#EXTINF") >= 0) {
                            Proxy.registerPlaylist(inner, t2, ref2);
                        }
                        send(out, 200, "application/vnd.apple.mpegURL", rw.getBytes("UTF-8"),
                                -1, 0, null, DLNA_HDR);
                        return;
                    }
                }
            }
        }
        // 分片：原样吐
        String ct = resp.ctype.length() > 0 ? resp.ctype : "application/octet-stream";
        if (u.endsWith(".ts")) ct = "video/mp2t";
        Proxy.putCache(u, resp.body);
        send(out, 200, ct, resp.body, null);
    }

    private void castSeg(Req r, OutputStream out) throws Exception {
        if (!castOk(r)) { send(out, 403, "text/plain", "forbidden".getBytes("UTF-8"), null); return; }
        String id = r.q.containsKey("t") ? r.q.get("t") : "";
        String n = r.q.containsKey("n") ? r.q.get("n") : "";
        if (n.indexOf("..") >= 0 || n.indexOf('/') >= 0 || n.indexOf('\\') >= 0) {
            send(out, 400, "text/plain", "bad".getBytes("UTF-8"), null); return;
        }
        DlStore.init();
        java.io.File f = new java.io.File(DlStore.dirOf(id), n);
        if (!f.exists()) { send(out, 404, "text/plain", "no seg".getBytes("UTF-8"), null); return; }
        byte[] b = Net.readAll(new java.io.FileInputStream(f));
        send(out, 200, "video/mp2t", b, null);
    }

    // ── 无障碍调试接口 ──────────────────────────────────────────────────────
    //
    // 这几个接口存在的唯一理由：这个 App 的界面是 WebView，uiautomator / adb 看不到
    // 里面任何一个按钮。换人接手时想复现"点这里会怎样"，只能靠节点树。
    // 它们跟播放、下载、投屏完全无关，删掉也不影响任何用户功能。

    private void apiA11yState(OutputStream out) throws Exception {
        JSONObject j = new JSONObject();
        boolean on = KxAccessibility.enabled();
        j.put("on", on);
        j.put("lastPkg", KxAccessibility.lastPkg);
        long t = KxAccessibility.lastEventAt;
        j.put("lastEventAgo", t <= 0 ? -1 : (System.currentTimeMillis() - t));
        // 把"怎么打开"直接写进返回里，省得接手的人去翻文档
        j.put("howto", on ? "" : "设置 → 辅助功能 → 无障碍 → 下载服务 → 找到「看剧」并打开");
        sendJson(out, j.toString());
    }

    /**
     * /api/a11y/dump?clickable=1&max=1500&sleep=0
     * 导出当前界面的无障碍节点树。sleep>0 时先等一会儿再读（界面刚切完页用得上）。
     */
    private void apiA11yDump(Req r, OutputStream out) throws Exception {
        if (!KxAccessibility.enabled()) {
            sendJson(out, "{\"ok\":false,\"err\":\"a11y_off\",\"howto\":"
                    + "\"设置 → 辅助功能 → 无障碍 → 下载服务 → 找到「看剧」并打开\"}");
            return;
        }
        try {
            int sl = Integer.parseInt(r.q.get("sleep"));
            if (sl > 0 && sl < 5000) Thread.sleep(sl);
        } catch (Throwable t) { }
        boolean clk = "1".equals(r.q.get("clickable")) || "true".equals(r.q.get("clickable"));
        int max = 0;
        try { max = Integer.parseInt(r.q.get("max")); } catch (Throwable t) { }
        String s = KxAccessibility.I.dump(clk, max);
        sendJson(out, s);
    }

    /** /api/a11y/tap?text=播放   或   /api/a11y/tap?x=300&y=800 */
    private void apiA11yTap(Req r, OutputStream out) throws Exception {
        if (!KxAccessibility.enabled()) { sendJson(out, "{\"ok\":false,\"err\":\"a11y_off\"}"); return; }
        String text = r.q.get("text");
        if (text != null && text.length() > 0) {
            sendJson(out, KxAccessibility.I.tapText(text));
            return;
        }
        float x, y;
        try {
            x = Float.parseFloat(r.q.get("x"));
            y = Float.parseFloat(r.q.get("y"));
        } catch (Throwable t) {
            sendJson(out, "{\"ok\":false,\"err\":\"need_text_or_xy\"}");
            return;
        }
        boolean ok = KxAccessibility.I.tapXY(x, y);
        sendJson(out, "{\"ok\":" + ok + ",\"how\":\"gesture\"}");
    }

    /**
     * /api/dom?max=600&depth=14
     * 导出页面 DOM 结构（WebView 里的元素在无障碍树上读不到，只能问页面自己）。
     * 返回里的坐标是 CSS 像素，乘 dpr 就是屏幕物理像素。
     */
    private void apiDom(Req r, OutputStream out) throws Exception {
        sendJson(out, DomDump.run(4000));
    }

    /** /api/a11y/scroll?dir=down|up */
    private void apiA11yScroll(Req r, OutputStream out) throws Exception {
        if (!KxAccessibility.enabled()) { sendJson(out, "{\"ok\":false,\"err\":\"a11y_off\"}"); return; }
        boolean down = !"up".equals(r.q.get("dir"));
        boolean ok = KxAccessibility.I.scroll(down);
        sendJson(out, "{\"ok\":" + ok + ",\"dir\":\"" + (down ? "down" : "up") + "\"}");
    }


    /**
     * /api/pics?q=名字|名字@2024|…  →  {"map":{"名字":"https://…"}}
     *
     * 采集站有些片子没有 vod_pic，卡片上只剩首字灰块。前端把这类片名一次性丢过来，
     * 这里按「豆瓣 > 猫眼」顺序找海报（见 Poster），找到的写回 map。
     * 并发 8 路；最多认 80 个名字，避免有人刷。
     */
    private void apiPics(Req r, OutputStream out) throws Exception {
        String q = r.q.containsKey("q") ? r.q.get("q") : "";
        JSONObject map = new JSONObject();
        if (q.length() > 0) {
            String[] arr = q.split("\\|");
            final java.util.concurrent.ConcurrentHashMap<String, String> res =
                    new java.util.concurrent.ConcurrentHashMap<String, String>();
            java.util.concurrent.ExecutorService ex = java.util.concurrent.Executors.newFixedThreadPool(8);
            int n = 0;
            for (String it : arr) {
                if (n++ >= 80) break;
                final String raw = it.trim();
                if (raw.length() == 0) continue;
                final String nm, yr;
                int at = raw.indexOf("@@");
                if (at > 0) { nm = raw.substring(0, at); yr = raw.substring(at + 2); }
                else { nm = raw; yr = ""; }
                ex.submit(new Runnable() {
                    public void run() {
                        try {
                            String u = Poster.find(nm, yr);
                            if (u.length() > 0) res.put(raw, u);
                        } catch (Throwable t) {}
                    }
                });
            }
            ex.shutdown();
            try { ex.awaitTermination(12, java.util.concurrent.TimeUnit.SECONDS); } catch (Throwable t) {}
            for (String k : res.keySet()) map.put(k, res.get(k));
        }
        JSONObject j = new JSONObject();
        j.put("map", map);
        sendJson(out, j.toString());
    }


    /** DLNA 的 SOAP 控制入口（手机 / 电视遥控器打过来） */
    private void dlnaCtl(Req r, OutputStream out) throws Exception {
        String body = r.body == null ? "" : r.body;
        String ua = r.headers.containsKey("user-agent") ? r.headers.get("user-agent") : "";
        String action = DlnaRenderer.soap(body, ua);
        if (action == null) {
            String xml = "<?xml version=\"1.0\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\">"
                    + "<s:Body><s:Fault><faultcode>401</faultcode><faultstring>Invalid Action</faultstring></s:Fault></s:Body></s:Envelope>";
            send(out, 500, "text/xml; charset=utf-8", xml.getBytes("UTF-8"), null);
            return;
        }
        String xml = DlnaRenderer.envelope(action, "");
        send(out, 200, "text/xml; charset=utf-8", xml.getBytes("UTF-8"), null);
    }

    private void apiStat(OutputStream out) throws Exception {
        JSONObject j = new JSONObject();
        j.put("cache", Proxy.used());
        j.put("disk", DiskCache.used());
        j.put("diskUsed", human(DiskCache.used()));
        sendJson(out, j.toString());
    }

    // ---------- 分片/清单代理 ----------

    private void proxy(Req r, OutputStream out) throws Exception {
        String u = r.q.containsKey("u") ? r.q.get("u") : "";
        String ref = r.q.containsKey("r") ? r.q.get("r") : "";
        if (u.length() == 0) { send(out, 400, "text/plain", "no u".getBytes("UTF-8"), null); return; }
        // 本机/内网地址不代理：正常源站都是公网域名，这条不影响播放，
        // 但能挡住本机其它 App 借这个接口当跳板摸内网（SSRF）。
        if (isPrivateUrl(u)) {
            send(out, 403, "text/plain", "private host blocked".getBytes("UTF-8"), null);
            return;
        }

        long start = parseRange(r.range);

        // Range 请求（拖进度条）：优先从完整缓存里切，切不到就带 Range 回源
        if (start > 0) {
            byte[] full = Proxy.getCache(u);
            if (full != null && start < full.length) {
                int n = (int) (full.length - start);
                byte[] cut = new byte[n];
                System.arraycopy(full, (int) start, cut, 0, n);
                send(out, 206, "application/octet-stream", cut, full.length, start);
                return;
            }
            Net.Resp rr = Proxy.fetchSeg(u, ref, start, 20000);
            if (rr.ok() && rr.body != null) {
                send(out, 206, "application/octet-stream", rr.body, -1, start, rr.contentRange);
                return;
            }
            send(out, 502, "text/plain", "range fail".getBytes("UTF-8"), null);
            return;
        }

        // 清单还是分片？看内容判断，比猜后缀靠谱
        // 无论缓存是否命中都 noteSeg：告诉预取器当前播到第几片，让预取窗口跟着往后滚
        Proxy.noteSeg(u, ref);
        byte[] hit = Proxy.getCache(u);
        if (hit != null && hit.length > 0) {
            String htxt = new String(hit, "UTF-8").trim();
            if (htxt.startsWith("#EXTM3U")) { servePlaylist(htxt, u, ref, out, r); return; }
            send(out, 200, ctOf(u, ""), hit, null);
            return;
        }

        // 2026-12-26：fetchOnce = 「同一个地址同时只让一个线程去源站拉」。
        // prefetch 正在拉这一片的时候 hls.js 也来要，以前两边各拉一遍（首帧白等一轮）。
        byte[] once = Proxy.fetchShared(u, ref, 24000);
        if (once == null || once.length == 0) {
            // 有些老源播放页不是 m3u8，真清单在 /index.m3u8
            if (u.indexOf(".m3u8") < 0) {
                String alt = u.endsWith("/") ? (u + "index.m3u8") : (u + "/index.m3u8");
                Net.Resp r2 = Net.get(alt, ref, null, 0, 20000);
                if (r2.ok() && r2.body != null && r2.body.length > 0) {
                    String t = r2.text().trim();
                    if (t.startsWith("#EXTM3U")) { servePlaylist(t, alt, ref, out, r); return; }
                }
            }
            send(out, 502, "text/plain", "upstream fail".getBytes("UTF-8"), null);
            return;
        }

        String body = new String(once, "UTF-8");
        String btrim = body.trim();
        if (btrim.startsWith("#EXTM3U")) {
            servePlaylist(btrim, u, ref, out, r);
            return;
        }
        // HTML 播放页：真 m3u8 藏在页面里，挖出来再取一次
        if (btrim.startsWith("<")) {
            String inner = Proxy.extractM3u8(btrim, u);
            if (inner != null && !inner.equals(u)) {
                // 播放页换域名时，Referer 跟着换成播放页的 origin，防盗链才放行
                String ref2 = ref;
                try {
                    java.net.URL pu = new java.net.URL(u);
                    ref2 = pu.getProtocol() + "://" + pu.getHost() + "/";
                } catch (Throwable t2) {}
                Net.Resp r2 = Net.get(inner, ref2, null, 0, 20000);
                if (r2.ok() && r2.body != null) {
                    String t2 = r2.text().trim();
                    if (t2.startsWith("#EXTM3U")) {
                        servePlaylist(t2, inner, ref2, out, r);
                        return;
                    }
                }
                // 挖出来的地址本身还是播放页（套娃），再挖一层
                if (r2.body != null) {
                    String t3 = r2.text();
                    String inner2 = Proxy.extractM3u8(t3, inner);
                    if (inner2 != null && !inner2.equals(inner)) {
                        Net.Resp r3 = Net.get(inner2, ref2, null, 0, 20000);
                        if (r3.ok() && r3.body != null && r3.text().trim().startsWith("#EXTM3U")) {
                            servePlaylist(r3.text().trim(), inner2, ref2, out, r);
                            return;
                        }
                    }
                }
            }
        }
        // 不是清单 = 分片或图片，原样吐
        send(out, 200, ctOf(u, ""), once, null);
    }

    /** 清单：改写成走本地代理；如果是媒体清单，顺手预取前 8 片。 */
    private void servePlaylist(String text, String baseUrl, String ref,
                               OutputStream out, Req r) throws Exception {
        // ★ 2026-12-26：主清单只有一个变体流时，这里直接把它「下钻」掉 ——
        //   自己去把那个媒体清单拉回来，一次性回给播放器。
        //   以前是：播放器先要主清单（0.7~2.8 秒）→ 再要变体清单（1.4~1.9 秒）→ 才轮到分片，
        //   两次串行往返全是首帧延迟。采集站几乎都是单变体，下钻后少一整轮。
        if (text.indexOf("#EXT-X-STREAM-INF") >= 0) {
            List<String> vs = Proxy.variantUrls(text, baseUrl);
            if (vs.size() == 1) {
                byte[] vb = Proxy.fetchOnce(vs.get(0), ref, 20000);
                if (vb != null && vb.length > 0) {
                    String vt = new String(vb, "UTF-8").trim();
                    if (vt.startsWith("#EXTM3U") && vt.indexOf("#EXTINF") >= 0) {
                        servePlaylist(vt, vs.get(0), ref, out, r);
                        return;
                    }
                }
            }
        }
        String rw = Proxy.rewrite(text, baseUrl, ref);
        boolean mediaList = (text.indexOf("#EXTINF") >= 0);
        if (mediaList) {
            Proxy.registerPlaylist(baseUrl, text, ref);
        }
        send(out, 200, "application/vnd.apple.mpegURL", rw.getBytes("UTF-8"), null);
    }

    /** 分片/图片的 content-type：后缀优先，拿不到再退回上游给的 */
    static String ctOf(String u, String upstream) {
        String lower = (u == null) ? "" : u.toLowerCase();
        if (lower.endsWith(".ts")) return "video/mp2t";
        if (lower.endsWith(".m4s") || lower.endsWith(".mp4")) return "video/mp4";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png")) return "image/jpeg";
        return (upstream != null && upstream.length() > 0) ? upstream : "application/octet-stream";
    }

    static long parseRange(String h) {
        if (h == null || h.length() == 0) return 0;
        try {
            int i = h.indexOf("bytes=");
            if (i < 0) return 0;
            String t = h.substring(i + 6);
            int d = t.indexOf('-');
            if (d <= 0) return 0;
            return Long.parseLong(t.substring(0, d).trim());
        } catch (Throwable t) { return 0; }
    }

    // ---------- 响应 ----------

    static void sendJson(OutputStream out, String s) throws Exception {
        send(out, 200, "application/json; charset=utf-8", s.getBytes("UTF-8"), null);
    }

    static void send(OutputStream out, int code, String ct, byte[] body, String extra) throws Exception {
        send(out, code, ct, body, -1, 0, null);
    }

    static void send(OutputStream out, int code, String ct, byte[] body,
                     long total, long start) throws Exception {
        send(out, code, ct, body, total, start, null);
    }

    static void send(OutputStream out, int code, String ct, byte[] body,
                     long total, long start, String contentRange) throws Exception {
        send(out, code, ct, body, total, start, contentRange, null);
    }

    /** extra 是额外响应头（每行以 \r\n 结尾，含结尾换行），给 DLNA / 缓存头用。 */
    static void send(OutputStream out, int code, String ct, byte[] body,
                     long total, long start, String contentRange, String extra) throws Exception {
        StringBuilder h = new StringBuilder(256);
        h.append("HTTP/1.1 ").append(code).append(' ').append(reason(code)).append("\r\n");
        h.append("Content-Type: ").append(ct).append("\r\n");
        h.append("Content-Length: ").append(body == null ? 0 : body.length).append("\r\n");
        if (total > 0) {
            long end = start + (body == null ? 0 : body.length) - 1;
            h.append("Content-Range: bytes ").append(start).append('-').append(end)
             .append('/').append(total).append("\r\n");
            h.append("Accept-Ranges: bytes\r\n");
        } else if (contentRange != null && contentRange.length() > 0) {
            h.append("Content-Range: ").append(contentRange).append("\r\n");
            h.append("Accept-Ranges: bytes\r\n");
        }
        h.append("Access-Control-Allow-Origin: *\r\n");
        h.append("Cache-Control: no-store\r\n");
        if (extra != null && extra.length() > 0) h.append(extra);
        h.append("Connection: close\r\n\r\n");
        out.write(h.toString().getBytes("UTF-8"));
        if (body != null && body.length > 0) out.write(body);
    }

    static String reason(int c) {
        switch (c) {
            case 200: return "OK";
            case 206: return "Partial Content";
            case 400: return "Bad Request";
            case 404: return "Not Found";
            case 502: return "Bad Gateway";
            default: return "OK";
        }
    }

    // ============================================================
    // SSE 流式接口：线路与搜索「一个源回来就推一批」，不用等全网凑齐
    // ============================================================

    static void sseHead(OutputStream out) throws Exception {
        String h = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream; charset=utf-8\r\n"
                + "Cache-Control: no-store, no-cache\r\nAccess-Control-Allow-Origin: *\r\n"
                + "X-Accel-Buffering: no\r\nConnection: close\r\n\r\n";
        out.write(h.getBytes("UTF-8"));
        out.flush();
    }

    /** 客户端断开（前端 abort）返回 false，调用方应立即停止推送。 */
    static boolean sseSend(OutputStream out, JSONObject j) {
        try {
            byte[] b = ("data: " + j.toString() + "\n\n").getBytes("UTF-8");
            synchronized (out) {
                out.write(b);
                out.flush();
            }
            return true;
        } catch (Throwable t) { return false; }
    }

    /** 一条精确线路的引用：持有源内原始 Line（eps 已解析在内存），免二次网络请求。 */
    static final class LRef {
        String lsrc = "";
        String dispFrom = "";
        Sources.Vod vod;
        Sources.Line line;
    }

    static final java.util.Map<String, LRef> LREFS =
        java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<String, LRef>(512, 0.75f, true) {
            protected boolean removeEldestEntry(java.util.Map.Entry<String, LRef> e) { return size() > 4000; }
        });
    static final java.util.concurrent.atomic.AtomicInteger LSEQ = new java.util.concurrent.atomic.AtomicInteger(0);

    static JSONObject lrefJson(LRef ref) {
        JSONObject o = new JSONObject();
        o.put("from", ref.dispFrom);
        o.put("n", ref.line.eps.size());
        o.put("lsrc", ref.lsrc);
        return o;
    }

    static String regLine(Sources.Vod sv, Sources.Line l) {
        LRef r = new LRef();
        r.lsrc = sv.src;
        r.vod = sv;
        r.line = l;
        r.dispFrom = Sources.srcName(sv.src) + "·" + l.from;
        String lid = "L" + (System.currentTimeMillis() % 10000000L) + "_" + LSEQ.incrementAndGet();
        LREFS.put(lid, r);
        return lid;
    }

    static JSONObject lrefJson(String lid, LRef ref) throws Exception {
        Sources.Src s = Sources.byKey(ref.lsrc);
        String referer = s == null ? "" : s.referer;
        JSONArray eps = new JSONArray();
        for (Sources.Ep e : ref.line.eps) {
            JSONObject o = new JSONObject();
            o.put("name", e.name);
            String full = Proxy.abs(playBase(ref.vod, ref.line, e.url), e.url);
            o.put("u", full);
            o.put("r", referer);
            o.put("proxy", "/proxy?u=" + Sources.enc(full) + "&r=" + Sources.enc(referer));
            eps.put(o);
        }
        JSONObject j = new JSONObject();
        j.put("name", ref.vod.name);
        j.put("lineName", ref.dispFrom);
        j.put("line", 0);
        j.put("lid", lid);
        j.put("lsrc", ref.lsrc);
        j.put("eps", eps);
        return j;
    }

    static final class SrcSearchRes {
        String key = "";
        String sname = "";
        List<Sources.Vod> vods;
    }

    /** 挑一个源搜索返回里「真的是目标片」的条目：完全同名优先，其次前缀包含且长度接近。 */
    static List<Sources.Vod> matchTitle(List<Sources.Vod> vods, String nk) {
        List<Sources.Vod> exact = new ArrayList<Sources.Vod>();
        if (nk == null || nk.length() == 0) return exact;
        for (Sources.Vod v : vods) {
            if (v.normTitle().equals(nk)) exact.add(v);
        }
        if (!exact.isEmpty()) return exact;
        List<Sources.Vod> near = new ArrayList<Sources.Vod>();
        for (Sources.Vod v : vods) {
            String vn = v.normTitle();
            if (vn.length() > 0 && (vn.startsWith(nk) || nk.startsWith(vn)) && Math.abs(vn.length() - nk.length()) <= 3) {
                near.add(v);
            }
        }
        return near;
    }

    /**
     * 流式线路：/api/lines/stream?src=&id=&name=
     * 先推本地已知线路（0ms），再并发搜所有可用源，哪个源先回来就把它的线路推给前端。
     */
    private void apiLinesStream(Req r, OutputStream out) throws Exception {
        final String src = r.q.containsKey("src") ? r.q.get("src") : "";
        final String id = r.q.containsKey("id") ? r.q.get("id") : "";
        final String name = r.q.containsKey("name") ? r.q.get("name") : "";
        long t0 = System.currentTimeMillis();

        List<Sources.Src> picks = new ArrayList<Sources.Src>();
        for (Sources.Src s : Sources.ALL) {
            if (!Sources.alive(s) || Sources.searchBad(s)) continue;
            picks.add(s);
        }
        sseHead(out);
        JSONObject st = new JSONObject();
        st.put("type", "start");
        st.put("srcTotal", picks.size());
        if (!sseSend(out, st)) return;

        final Set<String> seen = new HashSet<String>();
        // ① 立刻推内存里已有的当前源线路（若有），让用户马上看到东西
        if (src.length() > 0 && id.length() > 0) {
            Sources.Vod cv = Sources.cached(src, id);
            if (cv != null && cv.lines != null && !cv.lines.isEmpty()) {
                JSONArray items = new JSONArray();
                for (int i = 0; i < cv.lines.size(); i++) {
                    Sources.Line l = cv.lines.get(i);
                    String k = src + "|" + l.from;
                    if (seen.contains(k)) continue;
                    seen.add(k);
                    // cached 里可能是合并对象，只有纯当前源的线路才用 l 直接注册（l.src==src 或空）
                    String lsrc = (l.src != null && l.src.length() > 0) ? l.src : src;
                    if (!lsrc.equals(src)) continue;
                    Sources.Vod single = new Sources.Vod();
                    single.src = src; single.name = cv.name; single.id = cv.id;
                    Sources.Line plain = new Sources.Line();
                    plain.from = l.from; plain.src = src; plain.eps = l.eps;
                    String lid = regLine(single, plain);
                    JSONObject o = new JSONObject();
                    o.put("lid", lid);
                    o.put("lsrc", src);
                    o.put("from", Sources.srcName(src) + "·" + l.from);
                    o.put("n", l.eps.size());
                    items.put(o);
                }
                if (items.length() > 0) {
                    JSONObject m = new JSONObject();
                    m.put("type", "lines");
                    m.put("items", items);
                    m.put("doneSrc", 0);
                    m.put("srcTotal", picks.size());
                    m.put("found", seen.size());
                    m.put("ms", System.currentTimeMillis() - t0);
                    if (!sseSend(out, m)) return;
                }
            }
        }

        // ② 并发搜全部源，CompletionService 谁先完成先收谁的
        if (name.length() == 0) {
            JSONObject d = new JSONObject();
            d.put("type", "done"); d.put("count", seen.size()); d.put("ms", System.currentTimeMillis() - t0);
            sseSend(out, d);
            return;
        }
        final String nk = Sources.norm(name);
        java.util.concurrent.ExecutorCompletionService<SrcSearchRes> ecs =
                new java.util.concurrent.ExecutorCompletionService<SrcSearchRes>(Sources.POOL);
        for (final Sources.Src s : picks) {
            ecs.submit(new java.util.concurrent.Callable<SrcSearchRes>() {
                public SrcSearchRes call() {
                    SrcSearchRes r = new SrcSearchRes();
                    r.key = s.key; r.sname = s.name;
                    r.vods = Sources.searchOne(s, name, 6000);
                    return r;
                }
            });
        }

        int doneCnt = 0, totalPicks = picks.size();
        long deadline = t0 + 9500L;
        while (doneCnt < totalPicks) {
            long remain = deadline - System.currentTimeMillis();
            if (remain <= 0) break;
            java.util.concurrent.Future<SrcSearchRes> f;
            try { f = ecs.poll(remain, java.util.concurrent.TimeUnit.MILLISECONDS); }
            catch (Throwable t) { break; }
            if (f == null) break;
            // 顺手把同一瞬间已经完成的一并取走合并推送，减少前端重绘次数
            List<SrcSearchRes> batch = new ArrayList<SrcSearchRes>();
            try { batch.add(f.get()); } catch (Throwable t) {}
            ecs.poll();
            java.util.concurrent.Future<SrcSearchRes> more;
            while ((more = ecs.poll()) != null) {
                try { batch.add(more.get()); } catch (Throwable t) {}
            }
            doneCnt += batch.size();
            JSONArray items = new JSONArray();
            for (SrcSearchRes sr : batch) {
                if (sr.vods == null) continue;
                List<Sources.Vod> hits = matchTitle(sr.vods, nk);
                for (Sources.Vod sv : hits) {
                    if (sv.lines == null) continue;
                    for (int li = 0; li < sv.lines.size(); li++) {
                        Sources.Line l = sv.lines.get(li);
                        if (l.eps == null || l.eps.isEmpty()) continue;
                        String dk = sr.key + "|" + l.from;
                        if (seen.contains(dk)) continue;
                        seen.add(dk);
                        String lid = regLine(sv, l);
                        JSONObject o = new JSONObject();
                        o.put("lid", lid);
                        o.put("lsrc", sr.key);
                        o.put("from", sr.sname + "·" + l.from);
                        o.put("n", l.eps.size());
                        items.put(o);
                    }
                }
            }
            JSONObject m = new JSONObject();
            m.put("type", "lines");
            m.put("items", items);
            m.put("doneSrc", doneCnt);
            m.put("srcTotal", totalPicks);
            m.put("found", seen.size());
            m.put("ms", System.currentTimeMillis() - t0);
            if (!sseSend(out, m)) return;
        }
        JSONObject d = new JSONObject();
        d.put("type", "done");
        d.put("count", seen.size());
        d.put("doneSrc", doneCnt);
        d.put("srcTotal", totalPicks);
        d.put("ms", System.currentTimeMillis() - t0);
        sseSend(out, d);
    }

    /**
     * 流式搜索：/api/search/stream?kw=&only=0|1
     * 一个源搜到就先推一次合并后的列表，前端边收边渲染；只收与关键词相关的条目，滤掉源站顺带塞来的杂项。
     */
    private void apiSearchStream(Req r, OutputStream out) throws Exception {
        String kw = r.q.containsKey("kw") ? r.q.get("kw") : "";
        final String kwt = kw.trim();
        if (kwt.length() == 0) { sendJson(out, "{\"list\":[]}"); return; }
        final boolean onlyUser = "1".equals(r.q.get("only"));
        long t0 = System.currentTimeMillis();

        List<Sources.Src> picks = new ArrayList<Sources.Src>();
        if (onlyUser) {
            for (Sources.Src s : Sources.ALL) if (Sources.isCustom(s) && Sources.alive(s)) picks.add(s);
            for (Sources.Src o : Sources.OPT) if (Sources.optLive(o) == null && Sources.alive(o)) picks.add(o);
        } else {
            for (Sources.Src s : Sources.ALL) {
                if (Sources.alive(s) && !Sources.searchBad(s)) picks.add(s);
            }
        }
        sseHead(out);
        JSONObject st = new JSONObject();
        st.put("type", "start");
        st.put("srcTotal", picks.size());
        st.put("ms", 0);
        if (!sseSend(out, st)) return;

        final String nk = Sources.norm(kwt);
        java.util.concurrent.ExecutorCompletionService<List<Sources.Vod>> ecs =
                new java.util.concurrent.ExecutorCompletionService<List<Sources.Vod>>(Sources.POOL);
        for (final Sources.Src s : picks) {
            ecs.submit(new java.util.concurrent.Callable<List<Sources.Vod>>() {
                public List<Sources.Vod> call() { return Sources.searchOne(s, kwt, 6000); }
            });
        }

        final List<Sources.Vod> rawKeep = new ArrayList<Sources.Vod>();
        int doneCnt = 0, totalPicks = picks.size();
        long deadline = t0 + 9500L;
        List<Sources.Vod> lastMerged = new ArrayList<Sources.Vod>();
        while (doneCnt < totalPicks) {
            long remain = deadline - System.currentTimeMillis();
            if (remain <= 0) break;
            java.util.concurrent.Future<List<Sources.Vod>> f;
            try { f = ecs.poll(remain, java.util.concurrent.TimeUnit.MILLISECONDS); }
            catch (Throwable t) { break; }
            if (f == null) break;
            List<List<Sources.Vod>> group = new ArrayList<List<Sources.Vod>>();
            try { group.add(f.get()); } catch (Throwable t) {}
            java.util.concurrent.Future<List<Sources.Vod>> more;
            while ((more = ecs.poll()) != null) {
                try { group.add(more.get()); } catch (Throwable t) {}
            }
            doneCnt += group.size();
            for (List<Sources.Vod> one : group) {
                if (one == null) continue;
                for (Sources.Vod v : one) {
                    if (v.lines != null && !v.lines.isEmpty() && Sources.relevant(v, kwt, nk)) rawKeep.add(v);
                }
            }
            lastMerged = Sources.merge(new ArrayList<Sources.Vod>(rawKeep), kwt);
            JSONArray a = new JSONArray();
            for (Sources.Vod v : lastMerged) a.put(vodJson(v));
            JSONObject m = new JSONObject();
            m.put("type", "list");
            m.put("list", a);
            m.put("doneSrc", doneCnt);
            m.put("srcTotal", totalPicks);
            m.put("ms", System.currentTimeMillis() - t0);
            if (!sseSend(out, m)) return;
        }
        JSONObject d = new JSONObject();
        d.put("type", "done");
        d.put("count", lastMerged.size());
        d.put("doneSrc", doneCnt);
        d.put("srcTotal", totalPicks);
        d.put("ms", System.currentTimeMillis() - t0);
        sseSend(out, d);
    }
}
