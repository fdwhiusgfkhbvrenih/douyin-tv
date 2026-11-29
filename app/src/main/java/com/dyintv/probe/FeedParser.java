package com.dyintv.probe;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 纯解析：一段 aweme JSON 响应 -> 一组可播放的 Item。
 *
 * 刻意不依赖任何 Android 类，这样能在 JVM 上直接跑单元测试。
 * 这段代码一旦写错，用户那边的表现是"一条都没有"，排查成本极高，
 * 所以它值得被单独测。
 */
public final class FeedParser {

    private FeedParser() {}

    /** 从响应体里抠出所有可播放的条目；不可播的（图文、无地址）直接丢弃 */
    public static List<Item> parse(String body) {
        List<Item> out = new ArrayList<>();
        if (body == null || body.length() < 32) return out;

        JSONArray list = extractList(body);
        if (list == null) return out;

        for (int i = 0; i < list.length(); i++) {
            JSONObject a = list.optJSONObject(i);
            if (a == null) continue;
            String id = a.optString("aweme_id", "");
            if (id.isEmpty()) continue;

            Item it = fromJson(a, id);
            if (it != null) out.add(it);
        }
        return out;
    }

    private static JSONArray extractList(String body) {
        try {
            JSONObject root = new JSONObject(body);
            JSONArray l = root.optJSONArray("aweme_list");
            if (l != null) return l;

            JSONObject data = root.optJSONObject("data");
            if (data != null) {
                l = data.optJSONArray("aweme_list");
                if (l != null) return l;
            }
            return root.optJSONArray("data");
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 单条转换。返回 null 表示这条不该进队列：
     *   · 图文帖（没有 video 对象）
     *   · 直播 / 广告 / 权限受限（拿不到 play_addr）
     */
    public static Item fromJson(JSONObject a, String id) {
        JSONObject v = a.optJSONObject("video");
        if (v == null) return null;

        List<String> urls = pickPlayUrls(v);
        if (urls.isEmpty()) return null;

        Item it = new Item(id);
        it.desc = a.optString("desc", "");

        JSONObject au = a.optJSONObject("author");
        if (au != null) it.author = au.optString("nickname", "");

        it.durationMs = v.optLong("duration", 0);
        it.width = v.optInt("width", 0);
        it.height = v.optInt("height", 0);
        it.urls = urls;
        it.playUrl = urls.get(0);
        it.urlCursor = 0;

        JSONObject cover = v.optJSONObject("cover");
        if (cover == null) cover = v.optJSONObject("origin_cover");
        if (cover != null) it.coverUrl = firstUrl(cover.optJSONArray("url_list"));

        return it;
    }

    /**
     * 挑一档画质的全部镜像地址，优先 H.264。
     *
     * 电视 SoC 的硬件解码通道对 H.265 支持参差不齐，选错就掉进软解，
     * 4K 屏上直接变成幻灯片。宁可清晰度低一点，也要走硬解。
     *
     * 返回的是"同一档画质的所有镜像"，不是单个地址：
     * 抖音一条视频通常给 3~4 个 CDN 域名，某个域名在某个网络下不通很常见，
     * 留着备用能在播放失败时原地换一个，而不是整条跳过。
     */
    public static List<String> pickPlayUrls(JSONObject v) {
        if (v == null) return new ArrayList<>();

        // 1) 显式 h264
        List<String> urls = urlsOf(urlList(v.optJSONObject("play_addr_h264")));
        if (!urls.isEmpty()) return urls;

        JSONArray rates = v.optJSONArray("bit_rate");

        // 2) 码率列表里挑一个明确不是 HEVC 的档位
        //    注意：不能只认"带 264 字样"的 gear_name，抖音有很多档位叫
        //    normal_1080_0 这种，光看名字判断不出来，得靠 is_h265 标志。
        if (rates != null) {
            for (int i = 0; i < rates.length(); i++) {
                JSONObject r = rates.optJSONObject(i);
                if (r == null) continue;
                if (isHevc(r)) continue;
                urls = urlsOf(urlList(r.optJSONObject("play_addr")));
                if (!urls.isEmpty()) return urls;
            }
        }

        // 3) 默认地址（web 端大多数情况就是 h264）
        urls = urlsOf(urlList(v.optJSONObject("play_addr")));
        if (!urls.isEmpty()) return urls;

        // 4) 兜底：全站只有 HEVC 时也得给个地址，能播不能播交给播放器去试
        if (rates != null && rates.length() > 0) {
            JSONObject r = rates.optJSONObject(0);
            if (r != null) return urlsOf(urlList(r.optJSONObject("play_addr")));
        }
        return new ArrayList<>();
    }

    /** 兼容旧调用：只要一个地址 */
    public static String pickPlayUrl(JSONObject v) {
        List<String> l = pickPlayUrls(v);
        return l.isEmpty() ? null : l.get(0);
    }

    /** 判断某个码率档位是不是 HEVC(H.265)。电视硬解对它的支持不稳定，优先避开。 */
    private static boolean isHevc(JSONObject r) {
        if ("1".equals(r.optString("is_h265", ""))) return true;
        String gear = r.optString("gear_name", "").toLowerCase();
        return gear.contains("h265") || gear.contains("hevc") || gear.contains("bytevc1");
    }

    private static JSONArray urlList(JSONObject addr) {
        return addr == null ? null : addr.optJSONArray("url_list");
    }

    /**
     * 取出全部镜像地址，https 排前面、http 排后面（明文虽然允许，但更容易被中间设备干扰）。
     *
     * **不改写协议。** 早先这里会把 http 强行改成 https，结果对不提供 443 的
     * CDN 节点必然 TLS 握手失败，ExoPlayer 把它归成 ERROR_CODE_IO_UNSPECIFIED(2004)，
     * 表面看是"播不了"，实际是自己把地址改坏了。签名是跟着原始 URL 走的，动协议没有意义。
     */
    public static List<String> urlsOf(JSONArray urls) {
        List<String> https = new ArrayList<>();
        List<String> http = new ArrayList<>();
        if (urls == null) return https;

        for (int i = 0; i < urls.length(); i++) {
            String u = urls.optString(i, "");
            if (u == null || u.isEmpty()) continue;
            if (u.startsWith("https://")) {
                if (!https.contains(u)) https.add(u);
            } else if (u.startsWith("http://")) {
                if (!http.contains(u)) http.add(u);
            }
        }

        List<String> out = new ArrayList<>(https);
        for (String h : http) if (!out.contains(h)) out.add(h);

        // 备用协议：https 连不上时（证书链、TLS 版本、IPv6 路由问题），
        // 同一台 CDN 的 80 口往往还能用，签名在 query 里，换协议不影响。
        // 只在完全没给 http 地址时补，避免列表过长、失败时逐个超时。
        if (http.isEmpty() && !https.isEmpty()) {
            for (String h : https) {
                if (out.size() >= 6) break;
                String alt = "http://" + h.substring(8);
                if (!out.contains(alt)) out.add(alt);
            }
        }
        return out;
    }

    /** 取第一个可用地址（保留给封面图等不参与重试的地方） */
    public static String firstUrl(JSONArray urls) {
        List<String> l = urlsOf(urls);
        return l.isEmpty() ? null : l.get(0);
    }
}
