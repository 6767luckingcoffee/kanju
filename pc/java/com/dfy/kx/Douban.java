package com.dfy.kx;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 豆瓣榜单（排行榜的数据源）。
 *
 * 为什么去豆瓣拿：采集站的 vod_douban_score 字段实测全是 0.0（魔都源有字段没数据），
 * 靠它们做不出排行榜。豆瓣自己的 rexxar 接口能直接给出「Top250」「实时热门」这类
 * 榜单，每条都带评分，正好当排行榜用。
 *
 * 注意：这里只拿「片名 / 评分 / 年份 / 海报」，不拿播放地址。播放地址还得靠采集站，
 * 由 /api/rank/play 按片名去搜。
 */
public class Douban {

    public static class Coll {
        public final String id;
        public final String name;
        public Coll(String id, String name) { this.id = id; this.name = name; }
    }

    /** 实测全部 200 的榜单。顺序就是界面上的顺序。 */
    public static final Coll[] COLLS = new Coll[]{
            new Coll("movie_top250", "豆瓣电影Top250"),
            new Coll("movie_showing", "正在上映"),
            new Coll("movie_real_time_hotest", "实时热门电影"),
            new Coll("movie_weekly_best", "一周口碑电影"),
            new Coll("tv_real_time_hotest", "实时热门剧集"),
            new Coll("tv_chinese_best_weekly", "华语口碑剧集"),
            new Coll("tv_global_best_weekly", "全球口碑剧集"),
            new Coll("show_chinese_best_weekly", "华语口碑综艺")
    };

    public static class Item {
        public String name = "";
        public String year = "";
        public String pic = "";
        public String dbId = "";
        public String url = "";
        public String type = "";
        public String card = "";
        public double score = -1;
        public int rank = 0;
    }

    static final String UA = "Mozilla/5.0 (iPhone; CPU iPhone OS 16_0 like Mac OS X) "
            + "AppleWebKit/605.1.15 (KHTML, like Gecko) Version/16.0 Mobile/15E148 Safari/604.1";
    static final String REF = "https://m.douban.com/subject_collection/";

    static class Cache {
        long ts;
        List<Item> list;
    }

    static final Map<String, Cache> MEM = new HashMap<String, Cache>();
    /** 10 分钟。榜单本身一天才动几次，刷太勤只会被豆瓣掐。 */
    static final long TTL = 10 * 60 * 1000L;

    static Object lock() { return MEM; }

    public static String base(String coll) {
        for (Coll c : COLLS) if (c.id.equals(coll)) return c.name;
        return coll;
    }

    public static boolean valid(String coll) {
        for (Coll c : COLLS) if (c.id.equals(coll)) return true;
        return false;
    }

    /** 取某个榜单的前 n 条。失败返回空表（不抛异常，界面显示「取不到」就行）。 */
    public static List<Item> items(String coll, int n) {
        if (!valid(coll)) coll = COLLS[0].id;
        if (n < 1) n = 20;
        if (n > 250) n = 250;
        String key = coll + ":" + n;
        synchronized (lock()) {
            Cache c = MEM.get(key);
            if (c != null && System.currentTimeMillis() - c.ts < TTL) return c.list;
        }
        // 内存没有 -> 看磁盘（上次启动留下的，最长认 2 小时）。
        // 这样重开 App 进排行榜是 0 等待，不会每回都去等豆瓣。
        List<Item> disk = loadDisk(coll, n);
        if (disk != null) {
            synchronized (lock()) {
                Cache c = new Cache();
                c.ts = System.currentTimeMillis();
                c.list = disk;
                MEM.put(key, c);
            }
            prefetchPic(disk);
            return disk;
        }
        List<Item> out = fetch(coll, n);
        if (out != null && out.size() > 0) {
            synchronized (lock()) {
                Cache c = new Cache();
                c.ts = System.currentTimeMillis();
                c.list = out;
                MEM.put(key, c);
            }
            saveDisk(coll, n, out);
            return out;
        }
        // 拉失败时把旧缓存拿出来顶着，总比空手强
        synchronized (lock()) {
            Cache c = MEM.get(key);
            if (c != null) return c.list;
        }
        return new ArrayList<Item>();
    }

    /* ---------------- 磁盘缓存（排行榜秒开） ---------------- */
    static String dkey(String coll, int n) { return "dbrank:" + coll + ":" + n; }

    static String packItems(List<Item> list) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < list.size(); i++) {
            Item it = list.get(i);
            if (i > 0) sb.append(',');
            sb.append("{\"n\":\"").append(esc(it.name)).append('"')
              .append(",\"y\":\"").append(esc(it.year)).append('"')
              .append(",\"p\":\"").append(esc(it.pic)).append('"')
              .append(",\"s\":").append(it.score)
              .append(",\"i\":\"").append(esc(it.dbId)).append('"')
              .append(",\"c\":\"").append(esc(it.card)).append('"')
              .append(",\"t\":\"").append(esc(it.type)).append('"')
              .append(",\"r\":").append(it.rank).append('}');
        }
        return sb.append(']').toString();
    }

    static List<Item> unpackItems(String s) {
        List<Item> out = new ArrayList<Item>();
        try {
            JSONArray a = new JSONArray(s);
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                if (o == null) continue;
                Item it = new Item();
                it.name = nz(o.optString("n"));
                it.year = nz(o.optString("y"));
                it.pic = nz(o.optString("p"));
                it.score = o.optDouble("s", -1);
                it.dbId = nz(o.optString("i"));
                it.card = nz(o.optString("c"));
                it.type = nz(o.optString("t"));
                it.rank = o.optInt("r", i + 1);
                if (it.name.length() > 0) out.add(it);
            }
        } catch (Throwable t) {
            Log.w("douban unpack " + t);
        }
        return out;
    }

    static void saveDisk(String coll, int n, List<Item> list) {
        try {
            String s = System.currentTimeMillis() + "\n" + packItems(list);
            DiskCache.put(dkey(coll, n), s.getBytes("UTF-8"));
        } catch (Throwable t) {}
    }

    static List<Item> loadDisk(String coll, int n) {
        try {
            byte[] b = DiskCache.get(dkey(coll, n));
            if (b == null || b.length == 0) return null;
            String s = new String(b, "UTF-8");
            int p = s.indexOf('\n');
            if (p < 0) return null;
            long ts = Long.parseLong(s.substring(0, p).trim());
            if (System.currentTimeMillis() - ts > 2L * 60 * 60 * 1000) return null;
            List<Item> l = unpackItems(s.substring(p + 1));
            return (l == null || l.isEmpty()) ? null : l;
        } catch (Throwable t) {
            return null;
        }
    }

    /* ---------------- 海报预热 ---------------- */
    static final java.util.concurrent.ExecutorService PICPOOL =
            java.util.concurrent.Executors.newFixedThreadPool(4);

    /**
     * 把榜单的海报提前抓进 /img 的缓存（key 和 CoreServer.img 里用的同一个）。
     * 否则点开排行榜后 30 张图同时打 /img，每张都要现场去豆瓣取，看着就是「封面上得很慢」。
     */
    static void prefetchPic(final List<Item> list) {
        if (list == null || list.isEmpty()) return;
        for (final Item it : list) {
            final String u = it.pic;
            if (u == null || u.length() == 0) continue;
            final String key = "img:" + u;
            try {
                if (Proxy.getCache(key) != null) continue;
                PICPOOL.submit(new Runnable() {
                    public void run() {
                        try {
                            if (Proxy.getCache(key) != null) return;
                            Map<String, String> hd = new HashMap<String, String>();
                            hd.put("Accept", "image/avif,image/webp,image/*,*/*;q=0.8");
                            Net.Resp r = Net.get(u, "https://movie.douban.com/", hd, 0, 9000);
                            if (r.ok() && r.body != null && r.body.length > 0) Proxy.putCache(key, r.body);
                        } catch (Throwable t) {}
                    }
                });
            } catch (Throwable t) {}
        }
    }

    /** App 启动后后台把所有榜单拉一遍（顺带把海报灌进缓存），进排行榜就是秒开。 */
    static volatile boolean warmed = false;
    public static void warm() {
        if (warmed) return;
        warmed = true;
        Thread t = new Thread(new Runnable() {
            public void run() {
                for (Coll c : COLLS) {
                    try { items(c.id, 30); } catch (Throwable th) {}
                }
                Log.i("douban warm done");
            }
        }, "douban-warm");
        t.setDaemon(true);
        t.start();
    }

    static List<Item> fetch(String coll, int n) {
        List<Item> out = new ArrayList<Item>();
        String u = "https://m.douban.com/rexxar/api/v2/subject_collection/"
                + coll + "/items?start=0&count=" + n;
        String body = http(u);
        if (body == null || body.length() < 30) {
            // 偶尔被豆瓣弹一下（限流/抖动）：隔 250ms 再试一次，别一次失败就整榜空着
            try { Thread.sleep(250); } catch (InterruptedException ie) {}
            body = http(u);
        }
        if (body == null) {
            Log.w("douban " + coll + " fetch fail");
            return out;
        }
        try {
            JSONObject j = new JSONObject(body);
            JSONArray a = j.optJSONArray("subject_collection_items");
            if (a == null) return out;
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                if (o == null) continue;
                Item it = new Item();
                it.name = nz(o.optString("title"));
                it.card = nz(o.optString("card_subtitle"));
                it.pic = pickPic(o);
                it.dbId = nz(o.optString("id"));
                it.url = nz(o.optString("url"));
                it.type = nz(o.optString("type"));
                it.rank = o.optInt("rank", i + 1);
                JSONObject rt = o.optJSONObject("rating");
                if (rt != null) it.score = rt.optDouble("value", -1);
                it.year = yearOf(it.card);
                if (it.name.length() > 0) out.add(it);
            }
        } catch (Throwable t) {
            Log.w("douban parse " + t);
        }
        Log.i("douban " + coll + " n=" + out.size());
        prefetchPic(out);
        return out;
    }

    /**
     * 豆瓣同一套接口，不同榜单的海报字段长得不一样（实测）：
     *   Top250 / 一周口碑        -> cover_url: "https://img3.doubanio.com/..."
     *   正在上映 / 实时热门      -> cover: {url, width, height, shape}
     *   实时热门（另有）         -> pic: {large, normal}
     * 只认 cover_url 会让「正在上映 / 实时热门电影 / 实时热门剧集」三个榜
     * 整排没有海报，所以这里按优先级挨个试。
     */
    static String pickPic(JSONObject o) {
        String s = nz(o.optString("cover_url")).trim();
        if (s.length() == 0) {
            JSONObject cv = o.optJSONObject("cover");
            if (cv != null) s = nz(cv.optString("url")).trim();
        }
        if (s.length() == 0) {
            JSONObject p = o.optJSONObject("pic");
            if (p != null) {
                s = nz(p.optString("large")).trim();
                if (s.length() == 0) s = nz(p.optString("normal")).trim();
            }
        }
        if (s.length() == 0) {
            String p2 = nz(o.optString("pic")).trim();
            if (p2.startsWith("http")) s = p2;
        }
        return smallPic(s);
    }

    /**
     * 把豆瓣的大海报换成小海报。m_ratio 是 4000x6000 那种原图（实测单张 83KB 起，
     * 榜单卡片才 60x90），换 s_ratio 只要 19KB，一屏 30 张能省 2MB。
     * 换不到就原样返回，不影响功能。
     */
    static String smallPic(String u) {
        if (u == null) return "";
        if (u.indexOf("/m_ratio_poster/") > 0) return u.replace("/m_ratio_poster/", "/s_ratio_poster/");
        if (u.indexOf("/l_ratio_poster/") > 0) return u.replace("/l_ratio_poster/", "/s_ratio_poster/");
        return u;
    }

    /** card_subtitle 形如 "1994 / 美国 / 剧情 犯罪 / 导演 / 主演"，第一个字段是年份 */
    static String yearOf(String card) {
        if (card == null) return "";
        int i = card.indexOf('/');
        String y = (i > 0 ? card.substring(0, i) : card).trim();
        if (y.length() == 4) {
            boolean digits = true;
            for (int k = 0; k < 4; k++) if (!Character.isDigit(y.charAt(k))) digits = false;
            if (digits) return y;
        }
        return "";
    }

    static String nz(String s) { return s == null ? "" : s; }

    static String http(String u) { return httpRef(u, REF); }

    static String httpRef(String u, String ref) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(10000);
            c.setRequestProperty("User-Agent", UA);
            c.setRequestProperty("Referer", ref);
            c.setRequestProperty("Accept", "application/json, text/plain, */*");
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) {
                Log.w("douban http " + code);
                return null;
            }
            InputStream in = c.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            int r;
            while ((r = in.read(b)) > 0) bo.write(b, 0, r);
            in.close();
            return new String(bo.toByteArray(), "UTF-8");
        } catch (Throwable t) {
            Log.w("douban http " + t);
            return null;
        }
    }

    /** 榜单 JSON（给 /api/rank 用） */
    public static String json(String coll, int n, long ms) {
        List<Item> list = items(coll, n);
        StringBuilder sb = new StringBuilder();
        sb.append("{\"coll\":\"").append(esc(coll)).append("\",\"title\":\"")
          .append(esc(base(coll))).append("\",\"ms\":").append(ms).append(",\"list\":[");
        for (int i = 0; i < list.size(); i++) {
            Item it = list.get(i);
            if (i > 0) sb.append(',');
            sb.append("{\"name\":\"").append(esc(it.name)).append('"')
              .append(",\"year\":\"").append(esc(it.year)).append('"')
              .append(",\"pic\":\"").append(esc(it.pic)).append('"')
              .append(",\"score\":").append(it.score)
              .append(",\"dbId\":\"").append(esc(it.dbId)).append('"')
              .append(",\"card\":\"").append(esc(it.card)).append('"')
              .append(",\"rank\":").append(it.rank)
              .append('}');
        }
        sb.append("]}");
        return sb.toString();
    }

    public static String collsJson() {
        StringBuilder sb = new StringBuilder("{\"colls\":[");
        for (int i = 0; i < COLLS.length; i++) {
            if (i > 0) sb.append(',');
            sb.append("{\"id\":\"").append(esc(COLLS[i].id)).append("\",\"name\":\"")
              .append(esc(COLLS[i].name)).append("\"}");
        }
        sb.append("]}");
        return sb.toString();
    }

    static String esc(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': break;
                case '\t': sb.append(' '); break;
                default:
                    if (c < 0x20) sb.append(' ');
                    else sb.append(c);
            }
        }
        return sb.toString();
    }

    /**
     * 随机池：把几个榜单混在一起，去重。给「不知道看什么」用。
     * 只取前 60 条，够随机了，也不至于把豆瓣刷爆。
     */
    public static List<Item> pool() {
        List<Item> all = new ArrayList<Item>();
        Map<String, Boolean> seen = new HashMap<String, Boolean>();
        String[] use = new String[]{"movie_top250", "movie_showing", "movie_real_time_hotest",
                "tv_real_time_hotest", "tv_chinese_best_weekly", "tv_global_best_weekly"};
        for (String c : use) {
            for (Item it : items(c, 40)) {
                String k = norm(it.name);
                if (k.length() == 0 || seen.containsKey(k)) continue;
                seen.put(k, Boolean.TRUE);
                all.add(it);
            }
        }
        return all;
    }

    static String norm(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') sb.append(c);
            else if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) sb.append(Character.toLowerCase(c));
            else if (c >= 0x4e00 && c <= 0x9fa5) sb.append(c);
        }
        return sb.toString();
    }

    /* ============================================================
       按演员找片：/api/actor?kw=周星驰

       思路（2026-12-26 实测通的接口）：
         1) movie.douban.com/j/subject_suggest?q=<名字>  → 候选（带 type=celebrity 的是人物）
         2) m.douban.com/rexxar/api/v2/celebrity/<id>/works?start=0&count=60&sortby=time
            → 这个人的全部作品（片名/年份/海报/评分/饰演角色）
       找到作品后由前端拿片名去采集站搜（复用 openByName）。
       ============================================================ */
    /* ============================================================
       豆瓣推荐：/api/rec?tag=喜剧&n=20

       实测（2026-12-26）：m.douban.com/rexxar/api/v2/movie/recommend 直接 200、0.3 秒。
       不带 tag 给的是豆瓣「猜你喜欢」的 6 部；带 tag 给该类型的 20 部。
       返回里混着「片单/广告」，只认 card=="subject" 的才是一部片子。
       首页横条拿它当「豆瓣推荐」，点一下按片名去采集站找片（前端 openByName）。
       ============================================================ */
    static final Map<String, Cache> RCACHE = new HashMap<String, Cache>();
    static final long REC_TTL = 10 * 60 * 1000L;

    public static List<Item> recommend(String tag, int n) {
        return recommend(tag, n, 0, false);
    }

    public static List<Item> recommend(String tag, int n, int start) {
        return recommend(tag, n, start, false);
    }

    /** 2026-12-26：加 start，用于「换一批」。实测 start=18 返回的是完全不同的一批片。
     *  tv=true 时打的是剧集那条（/tv/recommend），字段结构和电影一样。 */
    public static List<Item> recommend(String tag, int n, int start, boolean tv) {
        String t = tag == null ? "" : tag.trim();
        if (start < 0) start = 0;
        String key = (tv ? "tv:" : "") + t + ":" + n + ":" + start;
        synchronized (RCACHE) {
            Cache c = RCACHE.get(key);
            if (c != null && System.currentTimeMillis() - c.ts < REC_TTL) return c.list;
        }
        List<Item> out = new ArrayList<Item>();
        try {
            String path = tv ? "/tv/" : "/movie/";
            String u = "https://m.douban.com/rexxar/api/v2" + path + "recommend?refresh=0&start=" + start
                    + "&count=" + n + "&selected_categories=%7B%7D&uncollect=false&tags="
                    + java.net.URLEncoder.encode(t, "UTF-8");
            String body = httpRef(u, "https://m.douban.com" + path);
            if (body == null) body = httpRef(u, "https://m.douban.com" + path);
            if (body != null) {
                JSONObject j = new JSONObject(body);
                JSONArray a = j.optJSONArray("items");
                if (a != null) {
                    for (int i = 0; i < a.length(); i++) {
                        JSONObject o = a.optJSONObject(i);
                        if (o == null) continue;
                        if (!"subject".equals(o.optString("card"))) continue;   // 片单 / 广告不是片子
                        Item it = new Item();
                        it.name = nz(o.optString("title"));
                        it.year = nz(o.optString("year"));
                        it.card = nz(o.optString("card_subtitle"));
                        if (it.year.length() == 0) it.year = yearOf(it.card);
                        it.pic = pickPic(o);
                        it.dbId = nz(o.optString("id"));
                        it.type = nz(o.optString("type"));
                        it.rank = i + 1;
                        JSONObject rt = o.optJSONObject("rating");
                        if (rt != null) it.score = rt.optDouble("value", -1);
                        if (it.name.length() > 0) out.add(it);
                    }
                }
            }
        } catch (Throwable t2) { Log.w("douban rec " + t2); }
        if (out.size() > 0) {
            synchronized (RCACHE) {
                Cache c = new Cache();
                c.ts = System.currentTimeMillis();
                c.list = out;
                RCACHE.put(key, c);
            }
            prefetchPic(out);
        }
        return out;
    }

    /* ============================================================
       猫眼·正在热映（2026-12-26 实测 200、0.37 秒，免签名）
       piaofang 那个 dashboard-ajax 只有片名票房、没有海报（首页上就是一片首字方块）。
       换成 m.maoyan.com/ajax/movieOnInfoList：带 img 海报、评分 sc、上映日 rt。
       ============================================================ */
    public static String maoyanJson(int n) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"tag\":\"猫眼热映\",\"list\":[");
        try {
            String u = "https://m.maoyan.com/ajax/movieOnInfoList?token=&optimus_uuid="
                    + "&optimus_risk_level=71&optimus_code=10";
            String body = httpRef(u, "https://m.maoyan.com/");
            if (body != null && body.length() > 10) {
                JSONObject j = new JSONObject(body);
                JSONArray a = j.optJSONArray("movieList");
                int k = 0;
                if (a != null) {
                    for (int i = 0; i < a.length() && k < n; i++) {
                        JSONObject o = a.optJSONObject(i);
                        if (o == null) continue;
                        String nm = nz(o.optString("nm"));
                        if (nm.length() == 0) continue;
                        String img = nz(o.optString("img"));
                        /* 猫眼图床的 URL 必须带 ?imageMogr2/... 尾巴，砍掉 query 直接 400
                           （实测 2026-12-26）。顺手改成 300 宽缩略，单张 27KB 而不是 900KB。 */
                        int q = img.indexOf('?');
                        if (q > 0) img = img.substring(0, q) + "?imageMogr2/thumbnail/300x/quality/80";
                        String rt = nz(o.optString("rt"));
                        String yr = rt.length() >= 4 ? rt.substring(0, 4) : "";
                        double sc = o.optDouble("sc", 0);
                        if (k > 0) sb.append(',');
                        sb.append("{\"name\":\"").append(esc(nm)).append('"')
                          .append(",\"year\":\"").append(esc(yr)).append('"')
                          .append(",\"pic\":\"").append(esc(img)).append('"')
                          .append(",\"score\":").append(sc > 0 ? sc : -1).append('}');
                        k++;
                    }
                }
            }
        } catch (Throwable t) { Log.w("maoyan " + t); }
        sb.append("]}");
        return sb.toString();
    }

    /** 猫眼·即将上映（2026-12-26 实测 200、0.33 秒）：m.maoyan.com/ajax/comingList */
    public static String maoyanComingJson(int n) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"tag\":\"猫眼即将上映\",\"list\":[");
        try {
            String u = "https://m.maoyan.com/ajax/comingList?ci=10&token=&optimus_uuid=&limit=" + n;
            String body = httpRef(u, "https://m.maoyan.com/");
            if (body != null && body.length() > 10) {
                JSONObject j = new JSONObject(body);
                JSONArray a = j.optJSONArray("coming");
                int k = 0;
                if (a != null) {
                    for (int i = 0; i < a.length() && k < n; i++) {
                        JSONObject o = a.optJSONObject(i);
                        if (o == null) continue;
                        String nm = nz(o.optString("nm"));
                        if (nm.length() == 0) continue;
                        String img = nz(o.optString("img"));
                        int q = img.indexOf('?');
                        if (q > 0) img = img.substring(0, q) + "?imageMogr2/thumbnail/300x/quality/80";
                        String rt = nz(o.optString("rt"));
                        String yr = rt.length() >= 4 ? rt.substring(0, 4) : "";
                        double sc = o.optDouble("sc", 0);
                        if (k > 0) sb.append(',');
                        sb.append("{\"name\":\"").append(esc(nm)).append('"')
                          .append(",\"year\":\"").append(esc(yr)).append('"')
                          .append(",\"pic\":\"").append(esc(img)).append('"')
                          .append(",\"score\":").append(sc > 0 ? sc : -1).append('}');
                        k++;
                    }
                }
            }
        } catch (Throwable t) { Log.w("maoyan coming " + t); }
        sb.append("]}");
        return sb.toString();
    }

    /** 猫眼·最受期待（2026-12-26 实测 200）：m.maoyan.com/ajax/mostExpected，字段 coming[].{nm,img,wish} */
    public static String maoyanExpectedJson(int n) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"tag\":\"猫眼最受期待\",\"list\":[");
        try {
            String u = "https://m.maoyan.com/ajax/mostExpected?ci=10&limit=" + n
                    + "&offset=0&token=&optimus_uuid=&optimus_risk_level=71&optimus_code=10";
            String body = httpRef(u, "https://m.maoyan.com/");
            if (body != null && body.length() > 10) {
                JSONObject j = new JSONObject(body);
                JSONArray a = j.optJSONArray("coming");
                int k = 0;
                if (a != null) {
                    for (int i = 0; i < a.length() && k < n; i++) {
                        JSONObject o = a.optJSONObject(i);
                        if (o == null) continue;
                        String nm = nz(o.optString("nm"));
                        if (nm.length() == 0) continue;
                        String img = nz(o.optString("img"));
                        int q = img.indexOf('?');
                        if (q > 0) img = img.substring(0, q) + "?imageMogr2/thumbnail/300x/quality/80";
                        if (k > 0) sb.append(',');
                        sb.append("{\"name\":\"").append(esc(nm)).append('"')
                          .append(",\"year\":\"\"")
                          .append(",\"pic\":\"").append(esc(img)).append('"')
                          .append(",\"score\":-1").append('}');
                        k++;
                    }
                }
            }
        } catch (Throwable t) { Log.w("maoyan expected " + t); }
        sb.append("]}");
        return sb.toString();
    }

    /** 任意豆瓣「片单/榜单」id 的条目（不走 valid() 白名单，给首页推荐用：movie_latest 等）。 */
    public static List<Item> collectionItems(String coll, int n) {
        return fetch(coll, n);
    }

    public static String recJson(String tag, int n) {
        long t0 = System.currentTimeMillis();
        List<Item> list = recommend(tag, n);
        StringBuilder sb = new StringBuilder();
        sb.append("{\"tag\":\"").append(esc(tag == null ? "" : tag)).append("\",\"ms\":")
          .append(System.currentTimeMillis() - t0).append(",\"list\":[");
        for (int i = 0; i < list.size(); i++) {
            Item it = list.get(i);
            if (i > 0) sb.append(',');
            sb.append("{\"name\":\"").append(esc(it.name)).append('"')
              .append(",\"year\":\"").append(esc(it.year)).append('"')
              .append(",\"pic\":\"").append(esc(it.pic)).append('"')
              .append(",\"score\":").append(it.score).append('}');
        }
        sb.append("]}");
        return sb.toString();
    }

    public static String actorJson(String kw) {
        String k = kw == null ? "" : kw.trim();
        StringBuilder sb = new StringBuilder();
        sb.append("{\"kw\":\"").append(esc(k)).append('"');
        if (k.length() == 0) { sb.append(",\"celebs\":[],\"works\":[]}"); return sb.toString(); }

        // 1) 人物候选
        String sug = null;
        try {
            sug = httpRef("https://movie.douban.com/j/subject_suggest?q="
                    + java.net.URLEncoder.encode(k, "UTF-8"), "https://movie.douban.com/");
        } catch (Throwable t) { Log.w("actor sug " + t); }

        StringBuilder celebs = new StringBuilder();
        String cid = "", cname = "", cimg = "";
        int ctot = 0;
        try {
            if (sug != null) {
                JSONArray a = new JSONArray(sug);
                for (int i = 0; i < a.length(); i++) {
                    JSONObject o = a.optJSONObject(i);
                    if (o == null) continue;
                    if (!"celebrity".equals(o.optString("type"))) continue;
                    String id = nz(o.optString("id"));
                    String nm = nz(o.optString("title"));
                    String im = nz(o.optString("img"));
                    if (id.length() == 0) continue;
                    if (ctot > 0) celebs.append(',');
                    celebs.append("{\"id\":\"").append(esc(id)).append("\",\"name\":\"")
                          .append(esc(nm)).append("\",\"img\":\"").append(esc(im)).append("\"}");
                    ctot++;
                    if (cid.length() == 0 || nm.equals(k)) { cid = id; cname = nm; cimg = im; }
                }
            }
        } catch (Throwable t) { Log.w("actor sug parse " + t); }

        sb.append(",\"celebs\":[").append(celebs).append(']');
        if (cid.length() == 0) {
            sb.append(",\"works\":[]}");
            return sb.toString();
        }
        sb.append(",\"cid\":\"").append(esc(cid)).append("\",\"name\":\"").append(esc(cname))
          .append("\",\"img\":\"").append(esc(cimg)).append('"');

        // 2) 作品。豆瓣一页最多给 50 条（实测 count=60/100 都只回 50），所以要翻页。
        StringBuilder ws = new StringBuilder();
        int total = 0;
        for (int page = 0; page < 3; page++) {
        String body = httpRef("https://m.douban.com/rexxar/api/v2/celebrity/" + cid
                + "/works?start=" + (page * 50) + "&count=50", "https://m.douban.com/");
        try {
            if (body != null && body.length() > 0) {
                JSONObject j = new JSONObject(body);
                if (page == 0) total = j.optInt("total", 0);
                JSONArray wa = j.optJSONArray("works");
                if (wa == null || wa.length() == 0) break;
                if (wa != null) {
                    for (int i = 0; i < wa.length(); i++) {
                        JSONObject o = wa.optJSONObject(i);
                        if (o == null) continue;
                        JSONObject w = o.optJSONObject("work");
                        if (w == null) continue;
                        String nm = nz(w.optString("title"));
                        if (nm.length() == 0) continue;
                        String yr = nz(w.optString("year"));
                        String pic = "";
                        JSONObject pj = w.optJSONObject("pic");
                        if (pj != null) pic = nz(pj.optString("normal"));
                        if (pic.length() == 0) pic = nz(w.optString("cover_url"));
                        pic = smallPic(pic);
                        double sc = -1;
                        JSONObject rt = w.optJSONObject("rating");
                        if (rt != null) sc = rt.optDouble("value", -1);
                        String sub = nz(w.optString("subtype"));
                        String roles = "";
                        JSONArray ra = o.optJSONArray("roles");
                        if (ra != null) {
                            for (int q = 0; q < ra.length() && q < 2; q++) {
                                String rr = nz(ra.optString(q));
                                if (rr.length() == 0) continue;
                                if (roles.length() > 0) roles += " / ";
                                roles += rr;
                            }
                        }
                        if (ws.length() > 0) ws.append(',');
                        ws.append("{\"name\":\"").append(esc(nm)).append('"')
                          .append(",\"year\":\"").append(esc(yr)).append('"')
                          .append(",\"pic\":\"").append(esc(pic)).append('"')
                          .append(",\"score\":").append(sc)
                          .append(",\"subtype\":\"").append(esc(sub)).append('"')
                          .append(",\"roles\":\"").append(esc(roles)).append("\"}");
                    }
                }
            }
        } catch (Throwable t) { Log.w("actor works " + t); }
            if (total > 0 && (page + 1) * 50 >= total) break;
        }
        sb.append(",\"total\":").append(total).append(",\"works\":[").append(ws).append("]}");
        return sb.toString();
    }
}
