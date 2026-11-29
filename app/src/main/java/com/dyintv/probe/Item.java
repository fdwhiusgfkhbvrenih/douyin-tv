package com.dyintv.probe;

import java.util.ArrayList;
import java.util.List;

/**
 * 一条可播放的视频。
 *
 * 只保留播放和显示需要的东西：原始 aweme JSON 一条 20~60KB，
 * 压成这个结构约 400 字节，队列里放 30 条也只有十几 KB。
 */
public class Item {

    public final String id;
    public String desc = "";
    public String author = "";
    /** 完整播放地址（带签名参数，有时效，不能长期缓存） */
    public String playUrl;
    /**
     * 同一档画质的全部镜像地址，按优先级排列。
     *
     * 抖音一条视频通常给 3~4 个 CDN 镜像，命中率各不相同；
     * 第一个失败时换下一个，比"整条放弃"的成片率高得多。
     * playUrl 恒等于 urls.get(0)，保留它是为了让调用方不用判空。
     */
    public List<String> urls = new ArrayList<>();
    /** 当前正在试第几个镜像，失败换下一个 */
    public int urlCursor = 0;
    public String coverUrl;
    public long durationMs;
    public int width;
    public int height;

    public Item(String id) {
        this.id = id;
    }

    /** 竖屏内容（9:16），需要左右补背景 */
    public boolean isPortrait() {
        return height > width;
    }

    public float aspect() {
        if (width <= 0 || height <= 0) return 9f / 16f;
        return (float) width / (float) height;
    }

    /** 换到下一个镜像；没有了返回 false */
    public boolean nextMirror() {
        if (urlCursor + 1 >= urls.size()) return false;
        urlCursor++;
        playUrl = urls.get(urlCursor);
        return true;
    }

    /** 按外部给出的优先顺序重排镜像，并回到第一个 */
    public void setUrls(List<String> ordered) {
        if (ordered == null || ordered.isEmpty()) return;
        urls = ordered;
        urlCursor = 0;
        playUrl = urls.get(0);
    }
}
