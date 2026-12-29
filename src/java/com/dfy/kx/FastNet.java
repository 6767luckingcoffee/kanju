package com.dfy.kx;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * 「指定 IP 去连」的 HTTP 客户端（带 Keep-Alive 长连接池）。
 *
 * 为什么要有它：HttpURLConnection 只能按域名走系统 DNS，没法挑「最快的那个
 * 边缘 IP」。这里自己开 socket、写 Host/SNI，TCP 连到我们指定的优选 IP。
 *
 * 2026-12-27 深夜重构（治播放卡顿）：
 * 1) Keep-Alive 连接池：以前每拉一个分片都新建 TCP+TLS（Connection: close），
 *    高延迟节点光握手就 0.8~1.5 秒，还容易被源站按新建连接数限流。
 *    现在同一 (ip, port, host) 最多池化 32 条空闲连接循环复用；
 *    只有「完整读满 Content-Length 的 body」的连接才归还池，绝不串包。
 * 2) 超时拆细：connect 超时、read 空闲超时、整片总预算 deadline 分开，
 *    杜绝「每次 read 超时 20 秒、对方每秒滴 1KB 就永远拖不死」的假活连接。
 * 3) 支持外部 Ctl 取消：对冲下载输家立即 close socket 停止抢带宽。
 * 4) 陈旧连接自动重试：池里拿到的连接若服务端已静默关闭（0 响应字节 EOF/RST），
 *    自动重开一条新连接重试一次。
 */
public class FastNet {

    /** 取消句柄：外部可 set cancelled 并关闭当前 socket 立即中断下载 */
    public static final class Ctl {
        public volatile Socket sock;
        public volatile boolean cancelled;
        public void cancel() {
            cancelled = true;
            try { Socket s = sock; if (s != null) s.close(); } catch (Throwable t) {}
        }
    }

    private static final ConcurrentHashMap<String, ConcurrentLinkedQueue<Socket>> POOL =
            new ConcurrentHashMap<String, ConcurrentLinkedQueue<Socket>>();
    private static final int POOL_PER_KEY = 32;
    private static volatile int totalIdle = 0;
    private static final int TOTAL_IDLE_MAX = 192;

    static String keyOf(String host, int port, String ip) { return ip + ":" + port + ":" + host; }

    static Socket borrow(String host, int port, String ip, boolean https, int connectTimeoutMs, int readIdleMs) throws Exception {
        String k = keyOf(host, port, ip);
        ConcurrentLinkedQueue<Socket> q = POOL.get(k);
        if (q != null) {
            Socket s;
            while ((s = q.poll()) != null) {
                totalIdle--;
                if (!s.isClosed()) {
                    try { s.setSoTimeout(readIdleMs); return s; } catch (Throwable t) { closeQuiet(s); }
                }
            }
        }
        Socket raw = new Socket();
        raw.setTcpNoDelay(true);
        raw.setKeepAlive(true);
        raw.connect(new InetSocketAddress(ip, port), connectTimeoutMs);
        raw.setSoTimeout(readIdleMs);
        Socket s = raw;
        if (https) {
            SSLSocketFactory f = (SSLSocketFactory) HttpsURLConnection.getDefaultSSLSocketFactory();
            SSLSocket ss = (SSLSocket) f.createSocket(raw, host, port, true);
            ss.setSoTimeout(readIdleMs);
            try {
                SSLParameters sp = ss.getSSLParameters();
                List<javax.net.ssl.SNIServerName> sn = new ArrayList<javax.net.ssl.SNIServerName>();
                sn.add(new SNIHostName(host));
                sp.setServerNames(sn);
                ss.setSSLParameters(sp);
            } catch (Throwable t) {}
            ss.startHandshake();
            s = ss;
        }
        return s;
    }

    static void giveBack(String host, int port, String ip, Socket s) {
        if (s == null || s.isClosed()) return;
        try {
            String k = keyOf(host, port, ip);
            ConcurrentLinkedQueue<Socket> q = POOL.get(k);
            if (q == null) { q = new ConcurrentLinkedQueue<Socket>(); POOL.putIfAbsent(k, q); q = POOL.get(k); }
            if (q.size() < POOL_PER_KEY && totalIdle < TOTAL_IDLE_MAX) {
                q.offer(s);
                totalIdle++;
                return;
            }
        } catch (Throwable t) {}
        closeQuiet(s);
    }

    static void closeQuiet(Socket s) {
        if (s != null) try { s.close(); } catch (Throwable t) {}
    }

    public static Net.Resp fetch(String url, String ip, String referer, String range, int timeoutMs) {
        int total = Math.max(1200, timeoutMs);
        int conn = Math.min(total, 4500);
        int idle = Math.min(total, Math.max(3000, total / 2));
        return fetch(url, ip, referer, range, conn, idle, total, null);
    }

    public static Net.Resp fetch(String url, String ip, String referer, String range, int connectTimeoutMs, int readIdleMs, int totalMs) {
        return fetch(url, ip, referer, range, connectTimeoutMs, readIdleMs, totalMs, null);
    }

    public static Net.Resp fetch(String url, String ip, String referer, String range, int connectTimeoutMs, int readIdleMs, int totalMs, Ctl ctl) {
        long deadline = System.currentTimeMillis() + totalMs;
        String curUrl = url;
        String curIp = (ip != null && ip.length() > 0) ? ip : null;
        for (int hop = 0; hop <= 3; hop++) {
            Net.Resp r = fetchOnce(curUrl, curIp, referer, range, connectTimeoutMs, readIdleMs, deadline, ctl);
            if (r.code == 301 || r.code == 302 || r.code == 303 || r.code == 307 || r.code == 308) {
                if (r.location == null || r.location.length() == 0 || ctl != null && ctl.cancelled) return r;
                try {
                    URL nu = new URL(new URL(curUrl), r.location);
                    String oldHost = new URL(curUrl).getHost();
                    curUrl = nu.toString().replace(" ", "%20");
                    if (!nu.getHost().equals(oldHost)) curIp = null;  // 跨域跳转不硬塞旧 IP
                    continue;
                } catch (Throwable t) { return r; }
            }
            return r;
        }
        return fetchOnce(curUrl, curIp, referer, range, connectTimeoutMs, readIdleMs, deadline, ctl);
    }

    private static Net.Resp fetchOnce(String url, String ip, String referer, String range,
                                      int connectTimeoutMs, int readIdleMs, long deadline, Ctl ctl) {
        Net.Resp fail = new Net.Resp();
        fail.code = -1;
        fail.body = new byte[0];
        try {
            URL u = new URL(url.replace(" ", "%20"));
            String host = u.getHost();
            boolean https = "https".equalsIgnoreCase(u.getProtocol());
            int port = u.getPort() > 0 ? u.getPort() : (https ? 443 : 80);
            String target = (ip != null && ip.length() > 0) ? ip : host;

            for (int attempt = 0; attempt < 2; attempt++) {
                if (ctl != null && ctl.cancelled) return fail;
                long left = deadline - System.currentTimeMillis();
                if (left <= 200) return fail;
                int idleMs = (int) Math.min(readIdleMs, left);
                String k = keyOf(host, port, target);
                ConcurrentLinkedQueue<Socket> q = POOL.get(k);
                boolean fromPool = (q != null && !q.isEmpty());
                Socket s = null;
                boolean bodyComplete = false;
                try {
                    s = borrow(host, port, target, https, (int) Math.min(connectTimeoutMs, Math.max(300, left)), idleMs);
                    if (ctl != null) { ctl.sock = s; if (ctl.cancelled) { closeQuiet(s); return fail; } }
                    s.setSoTimeout(idleMs);

                    String path = u.getFile();
                    if (path == null || path.length() == 0) path = "/";
                    String hostHdr = (port == 80 || port == 443) ? host : (host + ":" + port);
                    StringBuilder rq = new StringBuilder(256);
                    rq.append("GET ").append(path).append(" HTTP/1.1\r\n");
                    rq.append("Host: ").append(hostHdr).append("\r\n");
                    rq.append("User-Agent: ").append(Net.UA).append("\r\n");
                    rq.append("Accept: */*\r\n");
                    rq.append("Accept-Language: zh-CN,zh;q=0.9\r\n");
                    rq.append("Accept-Encoding: identity\r\n");
                    if (referer != null && referer.length() > 0) rq.append("Referer: ").append(referer).append("\r\n");
                    if (range != null && range.length() > 0) rq.append("Range: ").append(range).append("\r\n");
                    rq.append("Connection: keep-alive\r\n\r\n");
                    OutputStream o = s.getOutputStream();
                    o.write(rq.toString().getBytes("UTF-8"));
                    o.flush();

                    InputStream in = s.getInputStream();
                    ByteArrayOutputStream hb = new ByteArrayOutputStream(1024);
                    int b, state = 0;
                    boolean anyHead = false;
                    while (true) {
                        b = in.read();
                        if (b < 0) break;
                        anyHead = true;
                        hb.write(b);
                        if (b == '\r') { if (state == 0) state = 1; else if (state == 2) state = 3; }
                        else if (b == '\n') { if (state == 1 || state == 3) state++; else state = 0; }
                        else state = 0;
                        if (state >= 4) break;
                        if (hb.size() > 32768) throw new IOException("header too big");
                        if (System.currentTimeMillis() > deadline) throw new SocketTimeoutException("deadline header");
                    }
                    String hs = new String(hb.toByteArray(), "ISO-8859-1");
                    if (!anyHead || hs.trim().length() == 0) {
                        // 池里陈旧连接被服务端关掉了：换新连接再来一次
                        closeQuiet(s);
                        if (fromPool && attempt == 0) continue;
                        return fail;
                    }
                    String[] lines = hs.split("\r\n");
                    Net.Resp r = new Net.Resp();
                    try { r.code = Integer.parseInt(lines[0].split(" ")[1].trim()); }
                    catch (Throwable t2) { closeQuiet(s); if (fromPool && attempt == 0) continue; return fail; }

                    Map<String, String> hm = new HashMap<String, String>();
                    for (int i = 1; i < lines.length; i++) {
                        int p = lines[i].indexOf(':');
                        if (p > 0) hm.put(lines[i].substring(0, p).trim().toLowerCase(), lines[i].substring(p + 1).trim());
                    }
                    r.headers.putAll(hm);
                    r.ctype = hm.containsKey("content-type") ? hm.get("content-type") : "";
                    r.location = hm.containsKey("location") ? hm.get("location") : "";
                    r.contentRange = hm.containsKey("content-range") ? hm.get("content-range") : "";

                    // 非 2xx：直接关连接（不归还），响应体不进池子避免脏连接
                    if (r.code < 200 || r.code >= 300) {
                        bodyComplete = false;
                        return r;
                    }

                    boolean chunked = hm.containsKey("transfer-encoding")
                            && hm.get("transfer-encoding").toLowerCase().contains("chunked");
                    long clen = -1;
                    if (hm.containsKey("content-length")) {
                        try { clen = Long.parseLong(hm.get("content-length")); } catch (Throwable t2) {}
                    }
                    r.len = clen;
                    if (chunked) {
                        r.body = readChunked(in, deadline);
                        bodyComplete = false;   // trailer 边界不池化，用完即关最稳
                    } else if (clen >= 0 && clen < 200L * 1024 * 1024) {
                        r.body = readN(in, (int) clen, deadline);   // 内部读不满直接抛异常
                        bodyComplete = true;
                    } else {
                        r.body = readAllUntilEof(in, deadline);
                        bodyComplete = false;   // EOF 关闭型不能复用
                    }
                    if (r.body == null) r.body = new byte[0];
                    return r;
                } catch (Throwable t) {
                    closeQuiet(s);
                    return fail;
                } finally {
                    if (bodyComplete) giveBack(host, port, target, s);
                    else closeQuiet(s);
                    if (ctl != null) ctl.sock = null;
                }
            }
        } catch (Throwable t) {}
        return fail;
    }

    static byte[] readChunked(InputStream in, long deadline) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream(16384);
        try {
            while (true) {
                if (System.currentTimeMillis() > deadline) throw new SocketTimeoutException("deadline chunk");
                StringBuilder sb = new StringBuilder();
                int b;
                while ((b = in.read()) >= 0 && b != '\n') {
                    if (b != '\r') sb.append((char) b);
                    if (System.currentTimeMillis() > deadline) throw new SocketTimeoutException("deadline chunk-size");
                }
                if (b < 0) break;
                String ln = sb.toString().trim();
                if (ln.length() == 0) continue;
                int semi = ln.indexOf(';');
                if (semi >= 0) ln = ln.substring(0, semi).trim();
                int n;
                try { n = Integer.parseInt(ln, 16); } catch (Throwable t) { break; }
                if (n == 0) break;
                byte[] buf = new byte[16384];
                int left = n;
                while (left > 0) {
                    if (System.currentTimeMillis() > deadline) throw new SocketTimeoutException("deadline chunk-body");
                    int got = in.read(buf, 0, Math.min(buf.length, left));
                    if (got < 0) throw new IOException("chunk EOF");
                    bo.write(buf, 0, got);
                    left -= got;
                }
                in.read();
                in.read();
            }
        } catch (Throwable t) {}
        return bo.toByteArray();
    }

    static byte[] readN(InputStream in, int n, long deadline) throws IOException {
        byte[] out = new byte[n];
        int off = 0;
        byte[] buf = new byte[32768];
        while (off < n) {
            if (System.currentTimeMillis() > deadline) throw new SocketTimeoutException("deadline body");
            int want = Math.min(buf.length, n - off);
            int got = in.read(buf, 0, want);
            if (got < 0) throw new IOException("EOF at " + off + "/" + n);
            System.arraycopy(buf, 0, out, off, got);
            off += got;
        }
        return out;
    }

    static byte[] readAllUntilEof(InputStream in, long deadline) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream(65536);
        byte[] buf = new byte[32768];
        int n;
        while ((n = in.read(buf)) >= 0) {
            bo.write(buf, 0, n);
            if (System.currentTimeMillis() > deadline) throw new SocketTimeoutException("deadline eof-body");
        }
        return bo.toByteArray();
    }
}
