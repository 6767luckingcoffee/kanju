package com.dfy.kx;

/** 桌面版没有无障碍服务（安卓专用调试接口），全部返回未开启。 */
public class KxAccessibility {
    public static String lastPkg = "";
    public static long lastEventAt = 0;
    public static boolean enabled() { return false; }
    public static KxAccessibility I = new KxAccessibility();
    public String dump(boolean clk, int max) { return "{}"; }
    public String tapText(String t) { return "{\"ok\":false,\"err\":\"a11y_off\"}"; }
    public boolean tapXY(float x, float y) { return false; }
    public boolean scroll(boolean down) { return false; }
}
