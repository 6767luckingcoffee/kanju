package com.dfy.kx;

/** 桌面版没有 WebView 里取 DOM 的需要（用 CDP 就能读），返回空对象。 */
public class DomDump {
    public static String run(int ms) { return "{}"; }
}
