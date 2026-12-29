package com.dfy.kx;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.text.SimpleDateFormat;
import java.util.Date;

/** 桌面版日志：写 <home>/server.log，同时打一份到 stdout */
public class Log {
    static final String TAG = "KX";
    static PrintWriter w;
    static synchronized PrintWriter out() {
        if (w == null) {
            try {
                File f = new File(Platform.ROOT, "server.log");
                f.getParentFile().mkdirs();
                w = new PrintWriter(new OutputStreamWriter(new FileOutputStream(f, true), "UTF-8"), true);
            } catch (Throwable t) { w = new PrintWriter(System.out, true); }
        }
        return w;
    }
    static void p(String lv, String m) {
        String s = new SimpleDateFormat("MM-dd HH:mm:ss").format(new Date()) + " " + lv + "/" + TAG + ": " + m;
        try { out().println(s); } catch (Throwable t) {}
    }
    public static void i(String m) { p("I", m); }
    public static void w(String m) { p("W", m); }
    public static void e(String m) { p("E", m); }
}
