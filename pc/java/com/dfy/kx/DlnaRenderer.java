package com.dfy.kx;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.json.JSONObject;

/**
 * DLNA 接收端（MediaRenderer）—— 2026-12-26 用户要求「电脑上要内置一个 DLNA 接收」。
 *
 * 干三件事：
 *   ① SSDP：监听 239.255.255.250:1900，回 M-SEARCH，让手机端的投屏发现得了这台电脑；
 *   ② 描述文档：/dlna/desc.xml，写明自己是 MediaRenderer + AVTransport + RenderingControl；
 *   ③ SOAP 控制：/dlna/ctl 收 SetAVTransportURI / Play / Pause / Stop / Seek，
 *      把「要播的地址」记下来，前端轮询 /api/dlna/state 后在窗口里播。
 *
 * 为什么播放交给前端：页面里已经有 hls.js 和播放器那一整套（m3u8 代理、断点、倍速），
 * Java 这边只要把地址接住再交给它就行；用 Java 自己起播放器得另外带一套解码。
 */
public class DlnaRenderer {

    static final String URN_DEV = "urn:schemas-upnp-org:device:MediaRenderer:1";
    static final String URN_AVT = "urn:schemas-upnp-org:service:AVTransport:1";
    static final String URN_RCS = "urn:schemas-upnp-org:service:RenderingControl:1";

    public static final int PORT = CoreServer.PORT;
    static volatile boolean running = false;
    static MulticastSocket ms;

    /** 当前状态（前端 1.5 秒轮询一次） */
    static volatile String uri = "";
    static volatile String title = "";
    static volatile boolean playing = false;
    static volatile int vol = 80;
    static volatile long seekMs = 0;
    static volatile long posMs = 0;
    static volatile long posAt = 0;
    static volatile boolean hasMedia = false;
    static volatile String who = "";         // 哪台设备投过来的（UA 里取）

    static int base() { return CoreServer.PORT; }

    static String lanIp() {
        String ip = Platform.lanIp();
        return ip == null ? "127.0.0.1" : ip;
    }

    static volatile List<NetworkInterface> joinedIfs = new ArrayList<NetworkInterface>();

    public static void start() {
        if (running) return;
        running = true;
        Thread t = new Thread(new Runnable() { public void run() { ssdpLoop(); } }, "dlna-ssdp");
        t.setDaemon(true);
        t.start();
        Thread nt = new Thread(new Runnable() { public void run() { notifyLoop(); } }, "dlna-notify");
        nt.setDaemon(true);
        nt.start();
        Log.i("dlna renderer ssdp up");
    }

    /** 本机真实局域网网卡（排除回环、未启用和 169.254 自动私有地址网卡） */
    static List<NetworkInterface> lanIfaces() {
        List<NetworkInterface> out = new ArrayList<NetworkInterface>();
        try {
            Enumeration<NetworkInterface> e = NetworkInterface.getNetworkInterfaces();
            while (e != null && e.hasMoreElements()) {
                NetworkInterface ni = e.nextElement();
                try {
                    if (!ni.isUp() || ni.isLoopback() || ni.isPointToPoint()) continue;
                    for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                        InetAddress a = ia.getAddress();
                        if (a instanceof java.net.Inet4Address && !a.isLoopbackAddress()
                                && !a.getHostAddress().startsWith("169.254")) {
                            out.add(ni);
                            break;
                        }
                    }
                } catch (Throwable ignore) {}
            }
        } catch (Throwable t) {}
        return out;
    }

    /** 该网卡上用于 DLNA 的 IPv4（优先选与发送方同网段的地址） */
    static String ipOnIface(NetworkInterface ni, InetAddress preferSender) {
        String fallback = null;
        try {
            String p1 = preferSender == null ? null : preferSender.getHostAddress();
            for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                InetAddress a = ia.getAddress();
                if (!(a instanceof java.net.Inet4Address) || a.isLoopbackAddress()) continue;
                String h = a.getHostAddress();
                if (h.startsWith("169.254")) continue;
                if (p1 != null && same24(h, p1)) return h;
                if (fallback == null) fallback = h;
            }
        } catch (Throwable ignore) {}
        return fallback;
    }

    static boolean same24(String a, String b) {
        if (a == null || b == null) return false;
        String[] x = a.split("\\."), y = b.split("\\.");
        return x.length == 4 && y.length == 4 && x[0].equals(y[0]) && x[1].equals(y[1]) && x[2].equals(y[2]);
    }

    /** 给某台发送方回 LOCATION 时用的本机 IP（和它同网段的那块网卡） */
    static String ipForPeer(InetAddress peer) {
        for (NetworkInterface ni : lanIfaces()) {
            String ip = ipOnIface(ni, peer);
            if (ip != null && same24(ip, peer == null ? "" : peer.getHostAddress())) return ip;
        }
        return lanIp();
    }

    static void ssdpLoop() {
        try {
            MulticastSocket s = new MulticastSocket(null);
            s.setReuseAddress(true);
            s.bind(new InetSocketAddress(1900));
            try { s.setTimeToLive(4); } catch (Throwable ignore) {}
            InetAddress grp = InetAddress.getByName("239.255.255.250");
            List<NetworkInterface> joined = new ArrayList<NetworkInterface>();
            // 必须逐块网卡显式 joinGroup：多网卡电脑上 joinGroup(grp) 默认加错网卡，
            // 结果 WiFi 上手机发来的 M-SEARCH 全被系统 SSDPSRV 收走，Java 一个也收不到。
            for (NetworkInterface ni : lanIfaces()) {
                try {
                    s.joinGroup(new InetSocketAddress(grp, 1900), ni);
                    joined.add(ni);
                    Log.i("ssdp joined on " + ni.getName() + " (" + ipOnIface(ni, null) + ")");
                } catch (Throwable t) {
                    Log.w("ssdp join " + ni.getName() + " " + t);
                }
            }
            if (joined.isEmpty()) {
                try { s.joinGroup(grp); } catch (Throwable t) { Log.w("ssdp fallback join " + t); }
            }
            joinedIfs = joined;
            ms = s;
            s.setSoTimeout(0);
            byte[] buf = new byte[4096];
            while (running) {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                try { s.receive(p); } catch (Throwable t) { continue; }
                String req = new String(p.getData(), 0, p.getLength(), "UTF-8");
                if (!req.toUpperCase().contains("M-SEARCH")) continue;
                String st = hdr(req, "ST");
                if (st == null) continue;
                st = st.trim();
                boolean want = st.equalsIgnoreCase("ssdp:all") || st.equalsIgnoreCase(URN_DEV)
                        || st.equalsIgnoreCase(URN_AVT) || st.equalsIgnoreCase(URN_RCS)
                        || st.equalsIgnoreCase("upnp:rootdevice")
                        || st.equalsIgnoreCase("uuid:kanju-pc-renderer");
                if (!want) continue;
                if (!LocalNet.sameLan(p.getAddress())) continue;   // 只答本网段，别给整个楼广播
                String localIp = ipForPeer(p.getAddress());
                String stOut = st;
                String usn = "uuid:kanju-pc-renderer"
                        + (stOut.equalsIgnoreCase("upnp:rootdevice") || stOut.startsWith("uuid:") ? "" : "::" + stOut);
                String resp = "HTTP/1.1 200 OK\r\n"
                        + "CACHE-CONTROL: max-age=1800\r\n"
                        + "EXT:\r\n"
                        + "LOCATION: http://" + localIp + ":" + base() + "/dlna/desc.xml\r\n"
                        + "SERVER: Windows/10 UPnP/1.0 kanju/5.4\r\n"
                        + "ST: " + stOut + "\r\n"
                        + "USN: " + usn + "\r\n"
                        + "Content-Length: 0\r\n\r\n";
                try {
                    byte[] out = resp.getBytes("UTF-8");
                    s.send(new DatagramPacket(out, out.length, p.getAddress(), p.getPort()));
                } catch (Throwable t) {}
            }
        } catch (Throwable t) {
            Log.w("ssdp loop " + t);
        }
    }

    /** 周期向局域网发 SSDP NOTIFY alive（很多投屏面板也靠被动监听发现设备） */
    static void notifyLoop() {
        MulticastSocket ns = null;
        try {
            ns = new MulticastSocket(0);
            ns.setTimeToLive(4);
            InetAddress grp = InetAddress.getByName("239.255.255.250");
            String[] nts = new String[]{"upnp:rootdevice", "uuid:kanju-pc-renderer", URN_DEV, URN_AVT, URN_RCS};
            int[] delays = new int[]{600, 1500, 3500};   // 启动连发三轮，刚打开投屏列表的手机马上能看到
            for (int round = 0; ; round++) {
                try { Thread.sleep(delays[Math.min(round, delays.length - 1)]); } catch (Throwable t) {}
                if (!running) return;
                List<NetworkInterface> ifs = lanIfaces();
                for (NetworkInterface ni : ifs) {
                    String ip = ipOnIface(ni, null);
                    if (ip == null) continue;
                    try { ns.setNetworkInterface(ni); } catch (Throwable ignore) {}
                    for (String nt : nts) {
                        String usn = "uuid:kanju-pc-renderer"
                                + (nt.startsWith("uuid:") || nt.equals("upnp:rootdevice") ? "" : "::" + nt);
                        String body = "NOTIFY * HTTP/1.1\r\n"
                                + "HOST: 239.255.255.250:1900\r\n"
                                + "CACHE-CONTROL: max-age=1800\r\n"
                                + "LOCATION: http://" + ip + ":" + base() + "/dlna/desc.xml\r\n"
                                + "NT: " + nt + "\r\n"
                                + "NTS: ssdp:alive\r\n"
                                + "SERVER: Windows/10 UPnP/1.0 kanju/5.4\r\n"
                                + "USN: " + usn + "\r\n\r\n";
                        try {
                            byte[] b = body.getBytes("UTF-8");
                            ns.send(new DatagramPacket(b, b.length, grp, 1900));
                        } catch (Throwable ignore) {}
                    }
                }
                try { Thread.sleep(25000); } catch (Throwable t) {}
            }
        } catch (Throwable t) {
            Log.w("ssdp notify " + t);
        } finally {
            try { if (ns != null) ns.close(); } catch (Throwable ignore) {}
        }
    }

    static String hdr(String req, String name) {
        Matcher m = Pattern.compile("(?im)^" + name + "\\s*:\\s*(.+)$").matcher(req);
        return m.find() ? m.group(1).trim() : null;
    }

    /** 设备描述文档 */
    public static String descXml() {
        String ip = lanIp();
        String base = "http://" + ip + ":" + base();
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
            + "<root xmlns=\"urn:schemas-upnp-org:device-1-0\">"
            + "<specVersion><major>1</major><minor>0</minor></specVersion>"
            + "<device>"
            + "<deviceType>" + URN_DEV + "</deviceType>"
            + "<friendlyName>看剧 · 这台电脑</friendlyName>"
            + "<manufacturer>kanju</manufacturer>"
            + "<manufacturerURL>https://github.com/dykx2026/kanju</manufacturerURL>"
            + "<modelDescription>看剧电脑版 DLNA 接收端</modelDescription>"
            + "<modelName>kanju-pc</modelName>"
            + "<modelNumber>5.4.0</modelNumber>"
            + "<UDN>uuid:kanju-pc-renderer</UDN>"
            + "<serviceList>"
            + "<service><serviceType>" + URN_AVT + "</serviceType>"
            + "<serviceId>urn:upnp-org:serviceId:AVTransport</serviceId>"
            + "<controlURL>" + base + "/dlna/ctl</controlURL>"
            + "<eventSubURL>" + base + "/dlna/evt</eventSubURL>"
            + "<SCPDURL>" + base + "/dlna/avt.xml</SCPDURL></service>"
            + "<service><serviceType>" + URN_RCS + "</serviceType>"
            + "<serviceId>urn:upnp-org:serviceId:RenderingControl</serviceId>"
            + "<controlURL>" + base + "/dlna/ctl</controlURL>"
            + "<eventSubURL>" + base + "/dlna/evt</eventSubURL>"
            + "<SCPDURL>" + base + "/dlna/rcs.xml</SCPDURL></service>"
            + "</serviceList>"
            + "</device></root>";
    }

    public static String scpd(String kind) {
        if ("rcs".equals(kind)) {
            return "<?xml version=\"1.0\"?><scpd xmlns=\"urn:schemas-upnp-org:service-1-0\">"
                + "<specVersion><major>1</major><minor>0</minor></specVersion>"
                + "<actionList>"
                + "<action><name>GetVolume</name><argumentList>"
                + "<argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>"
                + "<argument><name>Channel</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_Channel</relatedStateVariable></argument>"
                + "<argument><name>CurrentVolume</name><direction>out</direction><relatedStateVariable>Volume</relatedStateVariable></argument>"
                + "</argumentList></action>"
                + "<action><name>SetVolume</name><argumentList>"
                + "<argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>"
                + "<argument><name>Channel</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_Channel</relatedStateVariable></argument>"
                + "<argument><name>DesiredVolume</name><direction>in</direction><relatedStateVariable>Volume</relatedStateVariable></argument>"
                + "</argumentList></action>"
                + "</actionList>"
                + "<serviceStateTable>"
                + "<stateVariable sendEvents=\"no\"><name>Volume</name><dataType>ui2</dataType></stateVariable>"
                + "<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_InstanceID</name><dataType>ui4</dataType></stateVariable>"
                + "<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_Channel</name><dataType>string</dataType></stateVariable>"
                + "</serviceStateTable></scpd>";
        }
        return "<?xml version=\"1.0\"?><scpd xmlns=\"urn:schemas-upnp-org:service-1-0\">"
            + "<specVersion><major>1</major><minor>0</minor></specVersion>"
            + "<actionList>"
            + act("SetAVTransportURI", "CurrentURI", "in", "AVTransportURI")
            + act("Play", "Speed", "in", "TransportPlaySpeed")
            + act("Pause", null, null, null)
            + act("Stop", null, null, null)
            + "<action><name>Seek</name><argumentList>"
            + "<argument><name>Unit</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_SeekMode</relatedStateVariable></argument>"
            + "<argument><name>Target</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_SeekTarget</relatedStateVariable></argument>"
            + "</argumentList></action>"
            + act("GetTransportInfo", null, null, null)
            + act("GetPositionInfo", null, null, null)
            + "</actionList>"
            + "<serviceStateTable>"
            + "<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_InstanceID</name><dataType>ui4</dataType></stateVariable>"
            + "<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_SeekMode</name><dataType>string</dataType></stateVariable>"
            + "<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_SeekTarget</name><dataType>string</dataType></stateVariable>"
            + "<stateVariable sendEvents=\"no\"><name>AVTransportURI</name><dataType>string</dataType></stateVariable>"
            + "<stateVariable sendEvents=\"no\"><name>TransportPlaySpeed</name><dataType>string</dataType></stateVariable>"
            + "<stateVariable sendEvents=\"no\"><name>CurrentTransportState</name><dataType>string</dataType></stateVariable>"
            + "<stateVariable sendEvents=\"no\"><name>CurrentTransportStatus</name><dataType>string</dataType></stateVariable>"
            + "<stateVariable sendEvents=\"no\"><name>CurrentSpeed</name><dataType>string</dataType></stateVariable>"
            + "</serviceStateTable></scpd>";
    }

    static String act(String name, String a, String dir, String sv) {
        if (a == null) return "<action><name>" + name + "</name><argumentList></argumentList></action>";
        return "<action><name>" + name + "</name><argumentList>"
            + "<argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>"
            + "<argument><name>" + a + "</name><direction>" + dir + "</direction><relatedStateVariable>" + sv + "</relatedStateVariable></argument>"
            + "</argumentList></action>";
    }

    /** 处理一个 SOAP 请求，返回 SOAP 响应体（XML 字符串） */
    public static synchronized String soap(String body, String ua) {
        String action = "";
        Matcher m = Pattern.compile("#(\\w+)\"\\s*>\\s*$").matcher(body);
        // 动作名在 SOAPACTION 头里（<urn:...#Play>），这里从 body 里第一个元素名取更稳
        Matcher m2 = Pattern.compile("<(?:u:)?(SetAVTransportURI|Play|Pause|Stop|Seek|GetTransportInfo|GetPositionInfo|GetVolume|SetVolume)\\b").matcher(body);
        if (m2.find()) action = m2.group(1);
        if (action.length() == 0) return null;

        if (ua != null) who = ua;

        if (action.equals("SetAVTransportURI")) {
            String u = tag(body, "CurrentURI");
            if (u == null) u = "";
            uri = u;
            String md = tag(body, "CurrentURIMetaData");
            title = "";
            if (md != null) {
                String t = tag(md, "dc:title");
                if (t != null) title = t;
            }
            hasMedia = u.length() > 0;
            playing = false;
            durMs = 0;
            seekMs = 0; posMs = 0; posAt = System.currentTimeMillis();
            Log.i("dlna SetAVTransportURI " + u.substring(0, Math.min(80, u.length())));
            return "SetAVTransportURI";
        }
        if (action.equals("Play")) {
            if (hasMedia) { playing = true; posAt = System.currentTimeMillis(); }
            Log.i("dlna Play");
            return "Play";
        }
        if (action.equals("Pause")) { posMs = curPos(); playing = false; posAt = System.currentTimeMillis(); return "Pause"; }
        if (action.equals("Stop")) { hasMedia = false; playing = false; posMs = 0; seekMs = 0; posAt = 0; return "Stop"; }
        if (action.equals("Seek")) {
            String t = tag(body, "Target");
            seekMs = parseTime(t);
            posMs = seekMs; posAt = System.currentTimeMillis();
            seekMsState = seekMs;
            seekSeq++;
            return "Seek";
        }
        if (action.equals("GetVolume")) return "GetVolume";
        if (action.equals("SetVolume")) {
            try { vol = Integer.parseInt(tag(body, "DesiredVolume").trim()); } catch (Throwable t) {}
            return "SetVolume";
        }
        if (action.equals("GetTransportInfo")) return "GetTransportInfo";
        if (action.equals("GetPositionInfo")) return "GetPositionInfo";
        return action;
    }

    static volatile long durMs = 0;
    static volatile long seekSeq = 0;
    static volatile long seekMsState = 0;

    /** 前端播放器每 1.5 秒回报一次真实进度与总时长 */
    public static void reportPos(String tMs, String dMs) {
        try {
            long t = Long.parseLong(tMs == null ? "0" : tMs.trim());
            long d = Long.parseLong(dMs == null ? "0" : dMs.trim());
            if (t < 0) t = 0;
            if (d < 0) d = 0;
            posMs = t; posAt = System.currentTimeMillis();
            if (d > 0) durMs = d;
        } catch (Throwable ignore) {}
    }

    static long curPos() {
        if (!playing) return posMs;
        long base = Math.max(posMs, seekMs);
        long ref = posAt > 0 ? posAt : System.currentTimeMillis();
        return base + Math.max(0, System.currentTimeMillis() - ref);
    }

    static String fmtHms(long ms) {
        long p = Math.max(0, ms) / 1000L;
        return String.format("%02d:%02d:%02d", p / 3600, (p / 60) % 60, p % 60);
    }

    static String xmlEsc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    static long parseTime(String t) {
        if (t == null) return 0;
        String s = t.trim();
        String[] p = s.split(":");
        try {
            if (p.length == 3) {
                return (Long.parseLong(p[0]) * 3600 + Long.parseLong(p[1]) * 60
                        + Math.round(Double.parseDouble(p[2]))) * 1000L;
            }
            if (p.length == 2) return (Long.parseLong(p[0]) * 60 + Math.round(Double.parseDouble(p[1]))) * 1000L;
            return Long.parseLong(s);
        } catch (Throwable e) { return 0; }
    }

    static String tag(String xml, String name) {
        if (xml == null) return null;
        Matcher m = Pattern.compile("<(?:\\w+:)?(?:" + name + ")(?:\\s[^>]*)?>(.*?)</(?:\\w+:)?(?:" + name + ")>", Pattern.DOTALL).matcher(xml);
        if (!m.find()) return null;
        String v = m.group(1);
        return v.replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")
                .replace("&quot;", "\"").replace("&apos;", "'");
    }

    /** 包一层 SOAP Envelope 回给设备 */
    public static String envelope(String action, String inner) {
        String body;
        if ("GetTransportInfo".equals(action)) {
            String st = playing ? "PLAYING" : (hasMedia ? "PAUSED_PLAYBACK" : "NO_MEDIA_PRESENT");
            body = "<u:" + action + "Response xmlns:u=\"" + URN_AVT + "\">"
                 + "<CurrentTransportState>" + st + "</CurrentTransportState>"
                 + "<CurrentTransportStatus>OK</CurrentTransportStatus>"
                 + "<CurrentSpeed>1</CurrentSpeed></u:" + action + "Response>";
        } else if ("GetPositionInfo".equals(action)) {
            long p = curPos();
            body = "<u:" + action + "Response xmlns:u=\"" + URN_AVT + "\">"
                 + "<Track>1</Track><TrackDuration>" + fmtHms(durMs) + "</TrackDuration>"
                 + "<TrackURI>" + xmlEsc(uri) + "</TrackURI>"
                 + "<TrackMetaData></TrackMetaData>"
                 + "<RelTime>" + fmtHms(p) + "</RelTime>"
                 + "<AbsTime>" + fmtHms(p) + "</AbsTime>"
                 + "<RelCount>0</RelCount><AbsCount>0</AbsCount>"
                 + "</u:" + action + "Response>";
        } else if ("GetVolume".equals(action)) {
            body = "<u:" + action + "Response xmlns:u=\"" + URN_RCS + "\"><CurrentVolume>" + vol
                 + "</CurrentVolume></u:" + action + "Response>";
        } else if ("SetVolume".equals(action)) {
            body = "<u:" + action + "Response xmlns:u=\"" + URN_RCS + "\"></u:" + action + "Response>";
        } else {
            body = "<u:" + action + "Response xmlns:u=\"" + URN_AVT + "\"></u:" + action + "Response>";
        }
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?><s:Envelope "
            + "xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
            + "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">"
            + "<s:Body>" + body + "</s:Body></s:Envelope>";
    }

    /** 前端播完 / 用户关掉播放器后清状态 */
    public static synchronized void clear() {
        hasMedia = false; playing = false; uri = ""; title = ""; posMs = 0; seekMs = 0;
    }

    public static String stateJson() {
        JSONObject j = new JSONObject();
        try {
            j.put("on", true);
            j.put("play", playing);
            j.put("has", hasMedia);
            j.put("uri", uri);
            j.put("title", title);
            j.put("vol", vol);
            j.put("pos", curPos());
            j.put("dur", durMs);
            j.put("seekSeq", seekSeq);
            j.put("seekMs", seekMsState);
            j.put("who", who);
            j.put("ip", lanIp());
            j.put("port", PORT);
        } catch (Throwable t) {}
        return j.toString();
    }

    /** 简单判断：同网段（前两段相同）才回 SSDP */
    static class LocalNet {
        static boolean sameLan(InetAddress a) {
            if (a == null) return false;
            String me = lanIp();
            String him = a.getHostAddress();
            if (me == null || him == null) return false;
            if (a.isLoopbackAddress()) return true;
            String[] x = me.split("\\."), y = him.split("\\.");
            if (x.length != 4 || y.length != 4) return true;
            return x[0].equals(y[0]) && x[1].equals(y[1]);
        }
    }
}
