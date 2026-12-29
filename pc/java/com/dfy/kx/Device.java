package com.dfy.kx;

import org.json.JSONObject;

/** 桌面版设备信息（/api/device）——安卓那份是机型/ROM，这边给 OS 和内存。 */
public class Device {
    public static String json() {
        JSONObject j = new JSONObject();
        try {
            j.put("platform", "windows");
            j.put("os", System.getProperty("os.name", "") + " " + System.getProperty("os.version", ""));
            j.put("java", System.getProperty("java.version", ""));
            j.put("cores", Runtime.getRuntime().availableProcessors());
            j.put("maxMemMB", Runtime.getRuntime().maxMemory() / 1048576L);
            j.put("lanIp", String.valueOf(Platform.lanIp()));
            j.put("app", "kanju-pc");
            j.put("ver", "5.4.0");
        } catch (Throwable t) {}
        return j.toString();
    }
}
