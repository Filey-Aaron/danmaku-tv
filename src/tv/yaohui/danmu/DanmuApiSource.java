package tv.yaohui.danmu;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * 真实弹幕源：对接自建 danmu_api（兼容弹弹play v2 规范）。
 *
 * 流程：片名搜索剧集 → 选中对应第几集 → 拉该集弹幕。
 * 接口可能需要 token，放在路径前缀里：http://host:9321/{TOKEN}/api/v2/...
 */
public class DanmuApiSource implements DanmakuSource {

    private static final String TAG = "DanmuApi";
    /** 首次抓某一集时服务端要真去上游拉，8 秒根本不够，超时等于自己制造失败 */
    private static final int TIMEOUT = 25000;
    /** 同一集反复开（暂停、退出去看一眼、抖动重建）不必每次都去问服务器，公共实例有限流 */
    private static final java.util.LinkedHashMap<String, List<DanmakuItem>> CACHE =
            new java.util.LinkedHashMap<String, List<DanmakuItem>>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<String, List<DanmakuItem>> e) {
                    return size() > 12;
                }
            };

    /** 搜不到的也记一下，10 分钟内不再白跑一趟（这类请求最慢） */
    private static final java.util.LinkedHashMap<String, Long> MISS =
            new java.util.LinkedHashMap<String, Long>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<String, Long> e) {
                    return size() > 16;
                }
            };
    private static final long MISS_TTL = 600000L;

    private final String base;      // 不带尾部斜杠
    private final String token;

    public DanmuApiSource(String base, String token) {
        String b = base == null ? "" : base.trim();
        while (b.endsWith("/")) b = b.substring(0, b.length() - 1);
        if (!b.startsWith("http://") && !b.startsWith("https://")) b = "http://" + b;
        this.base = b;
        this.token = token == null ? "" : token.trim();
    }

    @Override
    public String name() {
        return "danmu_api";
    }

    /** base + [/{token}] + path */
    private String url(String path) {
        StringBuilder sb = new StringBuilder(base);
        if (token.length() > 0 && !"87654321".equals(token)) {
            sb.append('/').append(token);
        }
        sb.append(path);
        return sb.toString();
    }

    @Override
    public void load(final MediaInfo info, final Callback cb) {
        final String cacheKey = info.key();
        synchronized (CACHE) {
            List<DanmakuItem> hit = CACHE.get(cacheKey);
            if (hit != null && !hit.isEmpty()) {
                cb.onLoaded(hit, "缓存 · " + hit.size() + " 条");
                return;
            }
        }
        synchronized (MISS) {
            Long t = MISS.get(cacheKey);
            if (t != null && System.currentTimeMillis() - t < MISS_TTL) {
                cb.onError("数据源里还没有「" + info.title + "」");
                return;
            }
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    long epId = findEpisode(info);
                    if (epId <= 0) {
                        synchronized (MISS) { MISS.put(cacheKey, System.currentTimeMillis()); }
                        cb.onError("数据源里还没收录「" + info.title + "」");
                        return;
                    }
                    List<DanmakuItem> items = fetchComments(epId);
                    if (items.isEmpty()) {
                        cb.onError("该集没有弹幕（episodeId=" + epId + "）");
                        return;
                    }
                    synchronized (CACHE) {
                        CACHE.put(cacheKey, items);
                    }
                    cb.onLoaded(items, "danmu_api · " + items.size() + " 条");
                } catch (Throwable t) {
                    Log.w(TAG, "load failed", t);
                    cb.onError(shortErr(t));
                }
            }
        }, "danmu-api").start();
    }

    /** 搜索并挑出最匹配的一集，返回 episodeId（失败返回 -1）。 */
    private long findEpisode(MediaInfo info) throws Exception {
        String kw = info.title == null ? "" : info.title.trim();
        if (kw.isEmpty()) return -1L;
        // 先按原名搜；搜不到再去掉"剧场版/电影版"这类修饰词试一次
        for (String q : searchKeys(kw)) {
            long id = findEpisodeBy(q, info);
            if (id > 0) return id;
        }
        return -1L;
    }

    /**
     * 判断搜索结果里的一个作品，是不是能和当前播放的内容对上（严格匹配）。
     *
     * 背景：弹幕源里同一个片名常有多部作品，例如搜「新世界」会同时返回
     * 「新世界(2020)【国产剧】」「三人新世界(1990)【电影】」「天启Z：新世界(2026)【电影】」……
     * 旧逻辑只比片名文字相似度，结果把国产剧的弹幕糊到了韩国电影《新世界》上。
     *
     * 严格规则（宁缺勿滥，宁可不显示也不挂错）：
     *   1. 片名必须精确一致：把来源标题里的 (年份)、【类型】、from xxx 剥掉后，
     *      剩下的干净片名要和播放器标题相等（忽略大小写/空格/标点）。
     *      "新世界" ≠ "三人新世界" ≠ "天启Z：新世界"，一律拒绝。
     *   2. 年份：两边都带年份且不一致 → 拒绝（2013 电影 vs 2020 剧）。
     *   3. 类型：播放器无集号=电影，只认【电影】；有集号=剧集，只认剧集类。
     *   4. 季号：两边都带季号且不一致 → 拒绝。
     *
     * @return 打分；返回 Integer.MIN_VALUE 表示坚决不匹配（宁可不显示）
     */
    private static int strictScore(String kw, MediaInfo info, String animeTitle) {
        String clean = cleanTitle(animeTitle);
        String wanted = cleanTitle(kw);   // 播放器标题同样剥掉 (年份)/季号，两边口径一致
        if (clean.isEmpty() || wanted.isEmpty()) return Integer.MIN_VALUE;

        // 1) 干净片名必须精确相等
        if (!clean.equals(wanted)) return Integer.MIN_VALUE;

        // 2) 年份：两边都带且不一致 → 拒绝
        int srcYear = yearOf(animeTitle);
        int wantYear = yearOf(kw);
        if (srcYear > 0 && wantYear > 0 && srcYear != wantYear) return Integer.MIN_VALUE;

        // 3) 类型：无集号=电影只认电影；有集号=剧集不认电影
        boolean isMovie = isMovieTitle(animeTitle);
        if (info.episode <= 0) {
            // 播放器没报集号，当电影/单集处理：只要源明确标成剧集(多集)就拒绝
            if (isSeriesTitle(animeTitle)) return Integer.MIN_VALUE;
        } else {
            // 播放器报了集号，是剧集：源明确标成电影就拒绝
            if (isMovie) return Integer.MIN_VALUE;
        }

        // 4) 季号：两边都带且不一致 → 拒绝
        int srcSeason = parseSeason(animeTitle);
        if (info.season > 0 && srcSeason > 0 && srcSeason != info.season) return Integer.MIN_VALUE;

        return 100;
    }

    /** 剥掉来源标题的 (年份)、【类型】、from xxx、-"来源" 等后缀，留下干净片名 */
    private static String cleanTitle(String animeTitle) {
        if (animeTitle == null) return "";
        String s = animeTitle;
        s = s.replaceAll("\\s*from\\s+\\S.*$", "");            // from iqiyi / from 360
        s = s.replaceAll("[（(【\\[][^）)】\\]]*[）)】\\]]", " "); // (2020) 【国产剧】
        s = s.replaceAll("(?i)\\b(?:第\\s*[一二三四五六七八九十\\d]+\\s*季|season\\s*\\d+|s\\d{1,2})\\b.*$", " ");
        s = s.replaceAll("\\s*(?:19|20)\\d{2}\\s*$", "");       // 结尾裸年份 2020
        return norm(s);
    }

    /** 标题里明确带【电影】/【剧场版】/Movie 标记 → 电影 */
    private static boolean isMovieTitle(String t) {
        return t != null && t.matches("(?i).*(【电影】|【剧场版】|【电影版】|movie|剧场版).*");
    }

    /** 标题里明确带【电视剧】/【国产剧】/【动漫】/【综艺】/【纪录片】等 → 剧集 */
    private static boolean isSeriesTitle(String t) {
        return t != null && t.matches("(?i).*【(电视剧|国产剧|动漫|动画|综艺|纪录片|剧集)】.*");
    }

    /** 取 4 位年份；没有返回 0 */
    private static int yearOf(String t) {
        if (t == null) return 0;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(19\\d{2}|20\\d{2})").matcher(t);
        if (m.find()) { try { return Integer.parseInt(m.group(1)); } catch (Throwable ignored) { } }
        return 0;
    }

    /** 片名可能带平台自己的修饰词，逐级剥掉后再搜，命中率会高一些 */
    private static String[] searchKeys(String title) {
        java.util.LinkedHashSet<String> keys = new java.util.LinkedHashSet<String>();
        String t = title == null ? "" : title.trim();
        if (t.isEmpty()) return new String[0];
        keys.add(t);

        // 播放器有时把「第 1 集 基锡离奇身亡」整串当片名，先截到集号前再试
        String noEp = t.replaceAll("\\s*第\\s*\\d{1,4}\\s*[季集话期篇].*$", "")
                .replaceAll("\\s*[Ss]\\d{1,2}[Ee]\\d{1,3}.*$", "")
                .trim();
        if (!noEp.isEmpty()) keys.add(noEp);

        // 再去掉括号里的补充信息和平台修饰词
        for (String s : new java.util.ArrayList<String>(keys)) {
            String alt = s.replaceAll("[（(【\\[][^）)】\\]]*[）)】\\]]", " ")
                    .replaceAll("(剧场版|电影版|TV版|OVA|特别篇|剧场|国语版|粤语版|国语|粤语|完整版|未删减|蓝光|高清|4K|HD)", " ")
                    .replaceAll("\\s+", " ").trim();
            if (!alt.isEmpty()) keys.add(alt);
        }
        return keys.toArray(new String[0]);
    }

    private long findEpisodeBy(String kw, MediaInfo info) throws Exception {
        String u = url("/api/v2/search/episodes?anime=" + URLEncoder.encode(kw, "UTF-8"));
        JSONObject root = new JSONObject(get(u));
        JSONArray animes = root.optJSONArray("animes");
        if (animes == null) {
            JSONObject data = root.optJSONObject("data");
            if (data != null) animes = data.optJSONArray("animes");
        }
        if (animes == null || animes.length() == 0) return -1L;

        long best = -1L;
        int bestScore = Integer.MIN_VALUE;
        for (int i = 0; i < animes.length(); i++) {
            JSONObject a = animes.optJSONObject(i);
            if (a == null) continue;
            String animeTitle = a.optString("animeTitle", "");
            // 严格匹配：片子对不上就整条跳过，宁可不显示也不挂错弹幕
            int titleScore = strictScore(kw, info, animeTitle);
            if (titleScore == Integer.MIN_VALUE) continue;
            JSONArray eps = a.optJSONArray("episodes");
            if (eps == null && a.optLong("animeId", 0) > 0) {
                // 少数实现把剧集列表放在详情接口里
                eps = bangumiEpisodes(a.optLong("animeId"));
            }
            if (eps == null) continue;
            for (int j = 0; j < eps.length(); j++) {
                JSONObject e = eps.optJSONObject(j);
                if (e == null) continue;
                long id = e.optLong("episodeId", 0);
                if (id <= 0) continue;
                int num = e.optInt("episodeNumber", -1);
                if (num < 0) num = parseNum(e.optString("episodeTitle", ""));
                int score = titleScore;
                if (info.episode > 0 && num == info.episode) score += 100;
                else if (info.episode > 0 && num > 0) score -= Math.min(50, Math.abs(num - info.episode));
                if (score > bestScore) {
                    bestScore = score;
                    best = id;
                }
            }
        }
        return best;
    }

    private JSONArray bangumiEpisodes(long animeId) {
        try {
            JSONObject o = new JSONObject(get(url("/api/v2/bangumi/" + animeId)));
            JSONObject b = o.optJSONObject("bangumi");
            if (b == null) b = o;
            JSONArray eps = b.optJSONArray("episodes");
            if (eps != null) return eps;
            JSONObject data = b.optJSONObject("data");
            return data == null ? null : data.optJSONArray("episodes");
        } catch (Throwable t) {
            return null;
        }
    }

    private List<DanmakuItem> fetchComments(long episodeId) throws Exception {
        String u = url("/api/v2/comment/" + episodeId + "?format=json&duration=true&withRelated=true");
        JSONObject root = new JSONObject(get(u));
        JSONArray arr = root.optJSONArray("comments");
        if (arr == null) {
            JSONObject data = root.optJSONObject("data");
            if (data != null) arr = data.optJSONArray("comments");
        }
        List<DanmakuItem> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject c = arr.optJSONObject(i);
            if (c == null) continue;
            String text = clean(c.optString("m", c.optString("text", "")));
            if (text.length() == 0) continue;
            double sec = -1;
            int mode = 1;
            int color = 0xFFFFFF;
            String p = c.optString("p", "");
            if (p.length() > 0) {
                String[] f = p.split(",");
                try { sec = Double.parseDouble(f[0]); } catch (Throwable ignored) { }
                if (f.length > 1) try { mode = Integer.parseInt(f[1].trim()); } catch (Throwable ignored) { }
                if (f.length > 3 && isInt(f[3])) {
                    try { color = Integer.parseInt(f[3].trim()); } catch (Throwable ignored) { }
                }
            } else {
                sec = c.optDouble("time", -1);
            }
            if (sec < 0) continue;
            int type = (mode == 5) ? DanmakuItem.TYPE_TOP : DanmakuItem.TYPE_SCROLL;
            out.add(new DanmakuItem((long) (sec * 1000), text, 0xFF000000 | (color & 0xFFFFFF), type));
        }
        if (out.size() > 20000) {
            out = new ArrayList<>(out.subList(0, 20000));
        }
        Collections.sort(out, new Comparator<DanmakuItem>() {
            @Override
            public int compare(DanmakuItem a, DanmakuItem b) {
                return Long.compare(a.timeMs, b.timeMs);
            }
        });
        return out;
    }

    private String get(String u) throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(u).openConnection();
            conn.setConnectTimeout(TIMEOUT);
            conn.setReadTimeout(TIMEOUT);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", "DanmuCompanionTV/0.2");
            int code = conn.getResponseCode();
            InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String body = readAll(in);
            if (code >= 400) throw new IllegalStateException("HTTP " + code + " " + trim(body, 80));
            return body;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String readAll(InputStream in) throws Exception {
        if (in == null) return "";
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        in.close();
        return new String(bos.toByteArray(), "UTF-8");
    }

    private static String shortErr(Throwable t) {
        String m = t.getMessage();
        if (m == null) m = t.getClass().getSimpleName();
        if (t instanceof java.net.ConnectException) m = "连不上服务器（地址/端口对吗）";
        else if (t instanceof java.net.SocketTimeoutException) m = "请求超时";
        else if (t instanceof java.net.UnknownHostException) m = "域名解析失败";
        else if (t instanceof org.json.JSONException) m = "返回的不是预期 JSON：" + trim(m, 60);
        return m;
    }

    private static String trim(String s, int n) {
        if (s == null) return "";
        s = s.replace('\n', ' ').trim();
        return s.length() <= n ? s : s.substring(0, n) + "…";
    }

    private static String norm(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isLetterOrDigit(c)) sb.append(Character.toLowerCase(c));
        }
        return sb.toString();
    }

    private static boolean isInt(String s) {
        if (s == null) return false;
        s = s.trim();
        if (s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) if (!Character.isDigit(s.charAt(i))) return false;
        return true;
    }

    private static final String[] CN_NUM = {"零", "一", "二", "三", "四", "五", "六", "七", "八", "九", "十"};

    /** 从标题里抽季号：第2季 / 第二季 / Season 2 / S02 */
    private static int parseSeason(String title) {
        if (title == null) return 0;
        int i = title.indexOf("第");
        while (i >= 0) {
            int j = i + 1;
            StringBuilder num = new StringBuilder();
            while (j < title.length() && (Character.isDigit(title.charAt(j)) || "一二三四五六七八九十".indexOf(title.charAt(j)) >= 0)) {
                num.append(title.charAt(j));
                j++;
            }
            if (j < title.length() && title.charAt(j) == '季' && num.length() > 0) {
                return cnToInt(num.toString());
            }
            i = title.indexOf("第", i + 1);
        }
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?i)(?:season\\s*|s)(\\d{1,2})(?:\\s*e\\d+)?\\b").matcher(title);
        if (m.find()) {
            try { return Integer.parseInt(m.group(1)); } catch (Throwable ignored) { }
        }
        return 0;
    }

    private static int cnToInt(String s) {
        if (isInt(s)) {
            try { return Integer.parseInt(s); } catch (Throwable ignored) { return 0; }
        }
        int ten = s.indexOf('十');
        if (ten >= 0) {
            int hi = ten == 0 ? 1 : cnDigit(s.charAt(0));
            int lo = ten == s.length() - 1 ? 0 : cnDigit(s.charAt(ten + 1));
            return hi * 10 + lo;
        }
        return s.length() == 1 ? cnDigit(s.charAt(0)) : 0;
    }

    private static int cnDigit(char c) {
        for (int i = 0; i < CN_NUM.length; i++) if (CN_NUM[i].charAt(0) == c) return i;
        return 0;
    }

    /** 有的源正文带零宽空格、heights 空格、尾巴上的 ♡12 计数，清掉免得渲染成怪符号 */
    private static String clean(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\u200a' || c == '\u200b' || c == '\u200c' || c == '\u200d'
                    || c == '\uFEFF' || c == '\u00a0' || c < 0x20) continue;
            sb.append(c);
        }
        String out = sb.toString().trim();
        // 结尾的 ♡数字 是优酷的点赞数，不是弹幕内容
        out = out.replaceAll("[\\u2661\\u2665]\\s*\\d+$", "").trim();
        return out;
    }

    private static int parseNum(String s) {
        StringBuilder d = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isDigit(c)) d.append(c);
            else if (d.length() > 0) break;
        }
        try { return d.length() == 0 ? -1 : Integer.parseInt(d.toString()); }
        catch (Throwable t) { return -1; }
    }
}
