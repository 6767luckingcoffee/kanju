package com.dfy.kx;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Enumeration;

/**
 * 桌面版平台层：替代 Android 的 Context / AssetManager。
 * 目录结构：<home>/app_data/{assets, files, cache, dl}
 */
public class Platform {
    public static File ROOT = new File(System.getProperty("kx.home", System.getProperty("user.home") + "/kanju-pc"));

    public static File filesDir() {
        File f = new File(ROOT, "files");
        if (!f.exists()) f.mkdirs();
        return f;
    }

    public static File extFilesDir() {
        File f = new File(ROOT, "data");
        if (!f.exists()) f.mkdirs();
        return f;
    }

    public static File assetsDir() {
        File f = new File(ROOT, "assets");
        if (new File(f, "index.html").exists()) return f;
        // 开发版：assets 在工程根（app_data 的上一级）
        File up = new File(ROOT.getParentFile(), "assets");
        if (new File(up, "index.html").exists()) return up;
        f.mkdirs();
        return f;
    }

    public static InputStream openAsset(String name) throws Exception {
        return new FileInputStream(new File(assetsDir(), name));
    }

    /** 本机在局域网里的 IPv4（替代 Android 的 WifiManager 版本） */
    public static String lanIp() {
        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            while (nis != null && nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> as = ni.getInetAddresses();
                while (as.hasMoreElements()) {
                    InetAddress a = as.nextElement();
                    if (a.isLoopbackAddress()) continue;
                    String h = a.getHostAddress();
                    if (h != null && h.indexOf('.') > 0 && !h.startsWith("169.254")) return h;
                }
            }
        } catch (Throwable t) {}
        return null;
    }
}
