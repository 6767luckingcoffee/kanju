package com.dfy.kx;

/** 桌面版：投屏到电视（DLNA 发送端）不提供，只保留接口形状让页面不报错。 */
public class CastCtl {
    public static String stateJson() {
        return "{\"on\":false,\"name\":\"\",\"pos\":0,\"dur\":0,\"vol\":0,\"playing\":false,\"seeking\":false,\"online\":false}";
    }
    public static boolean ctl(String op, String arg) { return false; }
    public static boolean active() { return false; }
}
