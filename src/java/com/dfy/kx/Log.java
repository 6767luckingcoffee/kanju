package com.dfy.kx;

import android.content.Context;
import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 日志：logcat 一份 + 落文件一份（<app>/files/kx.log）。
 * 手机不在电脑上、没法看 logcat 时，用 adb 或文件管理器都能把 kx.log 捞出来看。
 * init() 还会挂全局未捕获异常处理器，Java 层崩了也会留下完整栈。
 */
public class Log {
    static final String TAG = "KX";
    static File file;
    static final long MAX_BYTES = 512 * 1024;

    /** 在 Activity.onCreate 最前面调一次。 */
    public static void init(Context ctx) {
        try {
            if (ctx != null) file = new File(ctx.getFilesDir(), "kx.log");
        } catch (Throwable t) {}
        try {
            final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
            Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
                public void uncaughtException(Thread th, Throwable e) {
                    try {
                        StringWriter sw = new StringWriter();
                        e.printStackTrace(new PrintWriter(sw));
                        write("E", "未捕获异常 @" + th.getName() + "\n" + sw.toString());
                    } catch (Throwable t) {}
                    if (prev != null) prev.uncaughtException(th, e);
                    else android.os.Process.killProcess(android.os.Process.myPid());
                }
            });
        } catch (Throwable t) {}
    }

    static synchronized void write(String lv, String m) {
        try {
            if (file == null) return;
            if (file.length() > MAX_BYTES) {
                File old = new File(file.getParentFile(), "kx.old.log");
                try { if (old.exists()) old.delete(); } catch (Throwable t) {}
                file.renameTo(old);
            }
            String ts = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(new Date());
            String line = ts + " " + lv + "/" + TAG + ": " + m + "\n";
            FileOutputStream fo = new FileOutputStream(file, true);
            try {
                fo.write(line.getBytes("UTF-8"));
                fo.flush();
            } finally {
                fo.close();
            }
        } catch (Throwable t) {}
    }

    public static void i(String m) { try { android.util.Log.i(TAG, m); } catch (Throwable t) {} write("I", m); }
    public static void w(String m) { try { android.util.Log.w(TAG, m); } catch (Throwable t) {} write("W", m); }
    public static void e(String m) { try { android.util.Log.e(TAG, m); } catch (Throwable t) {} write("E", m); }
}
