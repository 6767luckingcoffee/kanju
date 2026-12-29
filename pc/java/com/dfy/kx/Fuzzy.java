package com.dfy.kx;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 模糊搜索（2026-12-26 加）。
 *
 * 为什么要有：采集站的 wd= 是死板的后端 LIKE '%关键词%'，用户打错一个字
 * （流浪地求 / 庆于年 / 绝命读师）就是 0 条结果 —— 用户原话「一个字错了就都搜不到」。
 * 这里给前端在「精确搜完了、一条没有」的时候再打一发的 fuzzy 通道：
 *
 *   ① 纠错：豆瓣 rexxar 搜索对错别字很宽容（实测 流浪地求→流浪地球、庆于年→庆余年、
 *      复健者联盟→复仇者联盟），拿它的候选片名，挑跟原词最像的那个重新搜；
 *      它限流凶（连打十几次就 403），一旦失败冷却 90 秒，期间跳过。
 *   ② 豆瓣不行就试必应拼写建议（api.bing.com/osjson.aspx，实测 绝命读师→绝命毒师）。
 *   ③ 都纠不出来：把关键词截短（去尾字 / 去首字 / 前两字）再搜一次，本地按相似度筛。
 *
 * 相似度用「最长公共子序列 / 较长那个的长度」：中文错字场景下比编辑距离宽容，
 * 顺序对了就算像（庆典余年 vs 庆余年 之类）。
 */
public class Fuzzy {

    /** 最长公共子序列长度 */
    static int lcs(String a, String b) {
        if (a == null || b == null || a.length() == 0 || b.length() == 0) return 0;
        int[] dp = new int[b.length() + 1];
        for (int i = 0; i < a.length(); i++) {
            char ca = a.charAt(i);
            int prev = 0;
            for (int j = 0; j < b.length(); j++) {
                int t = dp[j + 1];
                dp[j + 1] = (ca == b.charAt(j)) ? prev + 1 : Math.max(dp[j], dp[j + 1]);
                prev = t;
            }
        }
        return dp[b.length()];
    }

    /** 相似度 0~1（先 norm：去标点空格、全角转半角）。流浪地求 vs 流浪地球 = 0.75 */
    static double sim(String a, String b) {
        String x = Sources.norm(a), y = Sources.norm(b);
        if (x.length() == 0 || y.length() == 0) return 0;
        return lcs(x, y) / (double) Math.max(x.length(), y.length());
    }

    /**
     * 从候选片名里挑最像 kw 的那个；没有合适的返回 null。
     *  · 等于原词的不要（那是精确命中，不需要纠错）
     *  · 以原词开头的不要（「流浪地求」→「流浪地求助」那是补全联想，不是纠错）
     *  · 相似度 < 0.5 的不要（宁可不纠，也别拿不相干的片名顶上来）
     */
    static String pick(String kw, List<String> cands) {
        if (cands == null) return null;
        String nk = Sources.norm(kw);
        String best = null;
        double bs = 0.5;
        for (String c : cands) {
            if (c == null) continue;
            String nc = Sources.norm(c);
            if (nc.length() == 0 || nc.equals(nk)) continue;
            if (nc.startsWith(nk)) continue;
            double s = sim(nk, nc);
            if (s > bs) { bs = s; best = c; }
        }
        return best;
    }

    static String get(String u, String ref) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
            c.setConnectTimeout(3000);
            c.setReadTimeout(5000);
            c.setRequestProperty("User-Agent", Douban.UA);
            if (ref != null) c.setRequestProperty("Referer", ref);
            c.setRequestProperty("Accept", "application/json, text/plain, */*");
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) return null;
            InputStream in = c.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            int r;
            while ((r = in.read(b)) > 0) bo.write(b, 0, r);
            in.close();
            return new String(bo.toByteArray(), "UTF-8");
        } catch (Throwable t) {
            return null;
        }
    }

    static volatile long DB_BLOCK = 0L;

    /** 豆瓣 rexxar 搜索的候选片名（错别字容忍度最高）。403 后冷却 90 秒 */
    static List<String> doubanTitles(String kw, int n) {
        List<String> out = new ArrayList<String>();
        if (kw == null || kw.length() < 2) return out;
        long now = System.currentTimeMillis();
        if (now < DB_BLOCK) return out;
        try {
            String u = "https://m.douban.com/rexxar/api/v2/search/subjects?q="
                    + URLEncoder.encode(kw, "UTF-8") + "&count=" + n;
            String s = get(u, "https://m.douban.com/");
            if (s == null) { DB_BLOCK = now + 90000L; return out; }
            JSONObject o = new JSONObject(s);
            JSONObject sub = o.optJSONObject("subjects");
            JSONArray items = sub == null ? null : sub.optJSONArray("items");
            if (items == null) return out;
            for (int i = 0; i < items.length() && out.size() < n; i++) {
                JSONObject it = items.optJSONObject(i);
                if (it == null) continue;
                JSONObject tg = it.optJSONObject("target");
                if (tg == null) continue;
                String t = tg.optString("title", "").trim();
                if (t.length() > 0 && !out.contains(t)) out.add(t);
            }
        } catch (Throwable t) {
            Log.w("fuzzy douban " + t);
        }
        return out;
    }

    /** 必应拼写建议（osjson）：返回 ["原词", ["候选1","候选2",…]] */
    static List<String> bingTitles(String kw, int n) {
        List<String> out = new ArrayList<String>();
        if (kw == null || kw.length() < 2) return out;
        try {
            String u = "https://api.bing.com/osjson.aspx?query=" + URLEncoder.encode(kw, "UTF-8");
            String s = get(u, null);
            if (s == null) return out;
            JSONArray a = new JSONArray(s);
            if (a.length() < 2) return out;
            JSONArray arr = a.optJSONArray(1);
            if (arr == null) return out;
            for (int i = 0; i < arr.length() && out.size() < n; i++) {
                String t = arr.optString(i, "").trim();
                if (t.length() > 0 && !out.contains(t)) out.add(t);
            }
        } catch (Throwable t) {
            Log.w("fuzzy bing " + t);
        }
        return out;
    }

    /** 截短关键词的候选（按优先级）：去尾字 → 去首字 → 前2字 → 前3字 → 后2字 */
    static List<String> shrink(String kw) {
        List<String> out = new ArrayList<String>();
        String k = kw == null ? "" : kw.trim();
        int L = k.length();
        if (L >= 3) {
            out.add(k.substring(0, L - 1));
            out.add(k.substring(1));
            out.add(k.substring(0, 2));
        }
        if (L >= 4) {
            out.add(k.substring(0, 3));
            out.add(k.substring(L - 2));
        }
        List<String> uniq = new ArrayList<String>();
        for (String s : out) if (!uniq.contains(s)) uniq.add(s);
        return uniq;
    }

    /** 截短词搜回来的东西里只留真像原词的（否则「流浪地」会把一堆不相干的全捞回来），按相似度降序 */
    static List<Sources.Vod> filterBySim(List<Sources.Vod> list, String kw, final double min) {
        List<Sources.Vod> out = new ArrayList<Sources.Vod>();
        if (list == null) return out;
        for (Sources.Vod v : list) {
            if (v != null && sim(kw, v.name) >= min) out.add(v);
        }
        final String kk = kw;
        Collections.sort(out, new Comparator<Sources.Vod>() {
            public int compare(Sources.Vod a, Sources.Vod b) {
                double sa = sim(kk, a.name), sb = sim(kk, b.name);
                if (sa != sb) return sa > sb ? -1 : 1;
                int ca = a.epCount(), cb = b.epCount();
                if (ca != cb) return cb - ca;
                return a.name.compareTo(b.name);
            }
        });
        return out;
    }
}
