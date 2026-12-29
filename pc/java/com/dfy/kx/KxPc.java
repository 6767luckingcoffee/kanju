package com.dfy.kx;

import java.io.File;

/**
 * 桌面版看剧的主入口（后台服务）。
 *
 * 只做三件事：定根目录 → 载入自定义源 → 起本地 HTTP（127.0.0.1:8686）。
 * 界面（PySide6 窗口）加载 http://127.0.0.1:8686/ ，跟手机上是同一套页面。
 */
public class KxPc {

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].length() > 0) {
            Platform.ROOT = new File(args[0]);
        }
        Platform.ROOT.mkdirs();
        Platform.filesDir();
        Platform.extFilesDir();
        System.out.println("KXROOT=" + Platform.ROOT.getAbsolutePath());

        try { DiskCache.init(new File(Platform.ROOT, "cache")); } catch (Throwable t) { Log.w("DiskCache.init " + t); }
        Sources.loadCustom();
        DlStore.init();

        try { DlnaRenderer.start(); } catch (Throwable t) { Log.w("dlna start " + t); }

        CoreServer s = new CoreServer();
        int port = s.start();
        System.out.println("KXPORT=" + port);
        System.out.flush();
        if (port < 0) System.exit(2);

        // 后台预热（不阻塞启动）
        new Thread(new Runnable() { public void run() {
            try { Thread.sleep(500); } catch (Throwable t) {}
            try { Cats.warm(); } catch (Throwable t) { Log.w("warm cats " + t); }
            try { Douban.warm(); } catch (Throwable t) { Log.w("warm douban " + t); }
        } }, "warm").start();

        // 下载服务：有未完成的任务就自动接着下
        try { DlService.inst().kick(); } catch (Throwable t) {}

        while (true) { Thread.sleep(600000); }
    }
}
