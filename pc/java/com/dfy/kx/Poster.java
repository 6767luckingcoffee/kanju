package com.dfy.kx;

import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 海报兜底（2026-12-26 用户要求）。
 *
 * 采集站里有一部分片子根本没有 vod_pic（或者是空的），界面上就只剩一个首字灰块。
 * 用户定的优先级：豆瓣 > 猫眼 > 其他。
 *
 *   ① 豆瓣 rexxar 搜索（m.douban.com/rexxar/api/v2/search/subjects）—— 最对口，带 cover_url
 *   ② 豆瓣 subject_suggest（movie.douban.com/j/subject_suggest）—— 就一个 img 字段，快
 *   ③ 猫眼搜索（m.maoyan.com/ajax/search）—— 华语新片/院线片比豆瓣全
 *
 * 命中缓存一轮（内存 6 小时）；查不到也记一笔失败，免得同一部片反复打接口。
 * 豆瓣限流凶：403 就冷却 60 秒，期间直接跳到下一级。
 */
public class Poster {

    static final ConcurrentHashMap<String, String> MEM = new ConcurrentHashMap<String, String>();
    static final ConcurrentHashMap<String, Long> MISS = new ConcurrentHashMap<String, Long>();
    static final long MISS_TTL = 6L * 3600 * 1000;

    static volatile long DB_BLOCK = 0L;

    static String key(String name, String year) {
        return Sources.norm(name) + "|" + (year == null ? "" : year.trim());
    }

    /** 返回海报地址，找不到返回 ""（结果会缓存）。 */
    public static String find(String name, String year) {
        String nm = name == null ? "" : name.trim();
        if (nm.length() == 0) return "";
        // 去掉「HD」「第1集」这类尾巴再查，采集站片名常常带
        nm = clean(nm);
        String k = key(nm, year);
        String hit = MEM.get(k);
        if (hit != null) return hit;
        Long mt = MISS.get(k);
        if (mt != null && System.currentTimeMillis() - mt < MISS_TTL) return "";

        String u = "";
        try { u = doubanSearch(nm, year); } catch (Throwable t) {}
        if (u.length() == 0) { try { u = doubanSuggest(nm, year); } catch (Throwable t) {} }
        if (u.length() == 0) { try { u = maoyan(nm, year); } catch (Throwable t) {} }

        u = stable(u);
        if (u.length() == 0) { MISS.put(k, System.currentTimeMillis()); return ""; }
        MEM.put(k, u);
        return u;
    }

    /** 豆瓣搜索给的是签名地址（带 sa_cv/sa_ct，会过期）。换成稳定的小图地址 pXXXX.jpg */
    static String stable(String u) {
        if (u == null) return "";
        if (u.indexOf("doubanio.com") < 0) return u;
        int i = u.indexOf("/public/p");
        if (i < 0) return u;
        String tail = u.substring(i + 8);            // pXXXX.jpg[?...]
        int q = tail.indexOf('?');
        if (q > 0) tail = tail.substring(0, q);
        int d = tail.indexOf('.');
        if (d > 0) tail = tail.substring(0, d);
        return "https://img1.doubanio.com/view/photo/s_ratio_poster/public/" + tail + ".jpg";
    }

    /** 去掉「HD中字」「TC」「第12集」之类的后缀/前缀 */
    static String clean(String s) {
        String t = s.trim();
        t = t.replaceAll("[（(]\\s*(HD|TC|TS|BD|DVD|高清|超清|蓝光|中字|国语|粤语)[^）)]*[）)]", "");
        t = t.replaceAll("\\s+(HD|TC|TS|BD|DVD|高清|超清|蓝光|中字)[中文字]*$", "");
        int i = t.indexOf('第');
        if (i > 1 && (t.endsWith("集") || t.endsWith("季"))) t = t.substring(0, i);
        t = t.replaceAll("[\\s\\u3000]+$", "");
        return t.trim().length() == 0 ? s.trim() : t.trim();
    }

    static boolean yearOk(String a, String b) {
        if (a == null || b == null) return false;
        a = a.trim(); b = b.trim();
        return a.length() >= 4 && b.length() >= 4 && a.substring(0, 4).equals(b.substring(0, 4));
    }

    // ---------- ① 豆瓣 rexxar 搜索 ----------
    static String doubanSearch(String nm, String year)  throws java.io.UnsupportedEncodingException {
        long now = System.currentTimeMillis();
        if (now < DB_BLOCK) return "";
        String body = Fuzzy.get("https://m.douban.com/rexxar/api/v2/search/subjects?q="
                + URLEncoder.encode(nm, "UTF-8") + "&count=8", "https://m.douban.com/");
        if (body == null || body.length() < 20) { DB_BLOCK = now + 60000L; return ""; }
        try {
            JSONObject o = new JSONObject(body);
            JSONObject sub = o.optJSONObject("subjects");
            JSONArray items = sub == null ? null : sub.optJSONArray("items");
            if (items == null) return "";
            String want = Sources.norm(nm);
            String best = ""; double bs = 0;
            for (int i = 0; i < items.length(); i++) {
                JSONObject it = items.optJSONObject(i);
                if (it == null) continue;
                JSONObject tg = it.optJSONObject("target");
                if (tg == null) continue;
                String t = tg.optString("title", "");
                String y = tg.optString("year", "");
                String pic = Douban.pickPic(tg);
                if (pic.length() == 0) continue;
                String nt = Sources.norm(t);
                if (nt.equals(want)) {
                    // 同名有多部（系列片）：年份对得上的优先
                    if (yearOk(y, year)) return pic;
                    if (best.length() == 0) best = pic;
                    bs = 1.0;
                } else if (bs < 1.0) {
                    double s = Fuzzy.sim(want, nt);
                    if (yearOk(y, year)) s += 0.1;
                    if (s > bs && s >= 0.75) { bs = s; best = pic; }
                }
            }
            return best == null ? "" : best;
        } catch (Throwable t) { Log.w("poster doubanSearch " + t); return ""; }
    }

    // ---------- ② 豆瓣 subject_suggest ----------
    static String doubanSuggest(String nm, String year)  throws java.io.UnsupportedEncodingException {
        String body = Fuzzy.get("https://movie.douban.com/j/subject_suggest?q="
                + URLEncoder.encode(nm, "UTF-8"), "https://movie.douban.com/");
        if (body == null || body.length() < 10) return "";
        try {
            JSONArray a = new JSONArray(body);
            String want = Sources.norm(nm);
            String best = ""; double bs = 0;
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                if (o == null) continue;
                String t = o.optString("title", "");
                String img = o.optString("img", "");
                if (img == null || img.length() == 0) continue;
                String nt = Sources.norm(t);
                double s = nt.equals(want) ? 1.0 : Fuzzy.sim(want, nt);
                if (s > bs && s >= 0.75) { bs = s; best = Douban.smallPic(img); }
            }
            return best;
        } catch (Throwable t) { return ""; }
    }

    // ---------- ③ 猫眼搜索 ----------
    static String maoyan(String nm, String year)  throws java.io.UnsupportedEncodingException {
        String body = Fuzzy.get("https://m.maoyan.com/ajax/search?kw="
                + URLEncoder.encode(nm, "UTF-8") + "&cityId=1&stype=-1", "https://m.maoyan.com/");
        if (body == null || body.length() < 10) return "";
        try {
            JSONObject j = new JSONObject(body);
            JSONObject mv = j.optJSONObject("movies");
            JSONArray a = mv == null ? null : mv.optJSONArray("list");
            if (a == null) return "";
            String want = Sources.norm(nm);
            String best = ""; double bs = 0;
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                if (o == null) continue;
                String t = o.optString("nm", "");
                String img = o.optString("img", "");
                if (img.length() == 0) continue;
                String rt = o.optString("rt", "");
                String nt = Sources.norm(t);
                double s = nt.equals(want) ? 1.0 : Fuzzy.sim(want, nt);
                if (yearOk(rt, year)) s += 0.1;
                if (s > bs && s >= 0.75) {
                    bs = s;
                    best = imgWithTail(img);
                }
            }
            return best;
        } catch (Throwable t) { return ""; }
    }

    /** 猫眼图床必须带 imageMogr2 尾巴（砍了 query 直接 400），顺手缩到 300 宽 */
    static String imgWithTail(String img) {
        int q = img.indexOf('?');
        if (q > 0) img = img.substring(0, q);
        return img + "?imageMogr2/thumbnail/300x/quality/80";
    }
}
