package com.dyintv.probe;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Iterator;
import java.util.LinkedHashSet;

/**
 * 跨启动的"推过就不再推"记录。
 *
 * 之前只有内存里的 seen，进程一退就清空，所以每次打开抖音给的第一批
 * 冷启动推荐（同一批热门）又原样进队列。这里把它落到 SharedPreferences，
 * 只存 aweme_id，一条 19 字节，2000 条约 40KB，可以忽略。
 *
 * 用 LinkedHashSet 是为了有序：超上限时丢最早的那条。
 */
public class WatchHistory {

    private static final String PREF = "dytv_history";
    private static final String KEY = "ids";
    /** 上限。刷得再猛，一周内也不会重复到这个数 */
    private static final int MAX = 2000;
    /** 写盘节流：连刷时每 3 秒才落一次，避免频繁 IO */
    private static final long FLUSH_GAP = 3000;

    private final SharedPreferences sp;
    private final LinkedHashSet<String> ids = new LinkedHashSet<>();

    private boolean dirty = false;
    private long lastFlush = 0;

    public WatchHistory(Context c) {
        sp = c.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
        String raw = sp.getString(KEY, "");
        if (!raw.isEmpty()) {
            for (String s : raw.split(",")) {
                if (!s.isEmpty()) ids.add(s);
            }
        }
    }

    public synchronized boolean contains(String id) {
        return id != null && ids.contains(id);
    }

    /** 记一条；返回 false 表示之前就记过 */
    public synchronized boolean add(String id) {
        if (id == null || id.isEmpty()) return false;
        if (!ids.add(id)) return false;
        dirty = true;
        trim();
        long now = System.currentTimeMillis();
        if (now - lastFlush >= FLUSH_GAP) flush();
        return true;
    }

    public synchronized int size() {
        return ids.size();
    }

    private void trim() {
        Iterator<String> it = ids.iterator();
        while (ids.size() > MAX && it.hasNext()) {
            it.next();
            it.remove();
        }
    }

    /** 退出前手动调一次，把最后 3 秒内的记录也落下去 */
    public synchronized void flush() {
        if (!dirty) return;
        StringBuilder sb = new StringBuilder(ids.size() * 20);
        for (String s : ids) {
            if (sb.length() > 0) sb.append(',');
            sb.append(s);
        }
        sp.edit().putString(KEY, sb.toString()).apply();
        dirty = false;
        lastFlush = System.currentTimeMillis();
    }

    public synchronized void clear() {
        ids.clear();
        dirty = false;
        sp.edit().remove(KEY).apply();
    }
}
