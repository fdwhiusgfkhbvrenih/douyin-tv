package com.dyintv.probe;

import android.content.Context;
import android.content.SharedPreferences;

import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 记住哪个 CDN 域名在你的网络里能通。
 *
 * 抖音每条视频给 3~4 个镜像域名，但「哪个能通」对同一个宽带来说是稳定的：
 * 某运营商的 DNS 劫持、IPv6 路由缺失、节点被封，都是长期状态，不会一条视频一个样。
 *
 * 不记这个的话，每条视频都要先撞一次不通的域名再换线——用户看到的就是
 * 每次切视频都闪一下"换个线路"，而且首帧白等几百毫秒。
 *
 * 打分规则很简单：通了 +1，失败 -1，分数高的排前面。持久化保存，卸载前一直有效。
 */
public final class MirrorMemory {

    private static final String PREF = "mirror_score";
    private static final int MAX_KEYS = 40;

    private final SharedPreferences sp;

    public MirrorMemory(Context ctx) {
        sp = ctx.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    /** 按历史成功率重排：分数高的在前，同分保持原顺序（TimSort 稳定） */
    public List<String> order(List<String> urls) {
        if (urls == null || urls.size() < 2) return urls;
        List<String> copy = new ArrayList<>(urls);
        Collections.sort(copy, (a, b) -> Integer.compare(score(b), score(a)));
        return copy;
    }

    public void onSuccess(String url) {
        bump(url, +1);
    }

    public void onFail(String url) {
        bump(url, -1);
    }

    /** 仅有日志用途：当前该优先用哪个域名 */
    public String bestHost(List<String> urls) {
        List<String> l = order(urls);
        return l.isEmpty() ? "-" : host(l.get(0));
    }

    private int score(String url) {
        return sp.getInt(host(url), 0);
    }

    private void bump(String url, int delta) {
        String h = host(url);
        if (h == null || h.isEmpty() || "-".equals(h)) return;

        int cur = sp.getInt(h, 0);
        // 夹在 [-5, 5]，避免一条老记录把排序永久压死，也让情况变化后能自己纠正
        int next = Math.max(-5, Math.min(5, cur + delta));

        SharedPreferences.Editor e = sp.edit();
        if (sp.getAll().size() > MAX_KEYS && !sp.contains(h)) {
            e.clear();
        }
        e.putInt(h, next).apply();
    }

    private static String host(String url) {
        if (url == null) return "";
        try {
            String h = new URL(url).getHost();
            return h == null ? "" : h;
        } catch (Throwable t) {
            return "";
        }
    }
}
