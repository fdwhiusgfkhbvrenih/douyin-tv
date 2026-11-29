package com.dyintv.probe;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebView;

/**
 * 遥控器当鼠标用。
 *
 * 起因：登录页是个网页，抖音的登录弹窗全是 div + JS 点击事件，
 * 键盘/遥控器根本"聚焦"不到，按什么键都没反应，而电视上又插不了鼠标。
 *
 * 做法：在屏幕上画一个小箭头，方向键移动它，OK 就在箭头位置向 WebView
 * 派发一对真实的 ACTION_DOWN / ACTION_UP —— 对网页来说和手指点了一下
 * 没有区别，不需要页面配合，也不需要鼠标。
 *
 * 坐标不用换算：webView 和 host 都是铺满屏幕、左上角对齐的，
 * 唯一要处理的是两者可能存在的偏移（这里算了一次，防止以后改布局踩坑）。
 */
public class RemotePointer {

    /** 拿当前 WebView，可能为空（页面还没建好） */
    public interface Source {
        WebView webView();
    }

    /** 指针顶到边、用户还在往那个方向按时调用（dx/dy 为 -1/0/1，rx/ry 为 0..1 的相对位置） */
    public interface PanSink {
        void pan(int dx, int dy, float rx, float ry);
    }

    private final ViewGroup host;
    private final Source src;
    private final Cursor cursor;
    private PanSink sink;

    private float x, y;
    private boolean visible = false;

    public RemotePointer(Context ctx, ViewGroup host, Source src) {
        this.host = host;
        this.src = src;
        this.cursor = new Cursor(ctx);
        cursor.setVisibility(View.GONE);
        host.addView(cursor, new ViewGroup.LayoutParams(dp(ctx, 72), dp(ctx, 72)));
    }

    public boolean isVisible() {
        return visible;
    }

    /** 指针在屏幕上的相对位置（0..1），给页面端定位用 */
    public float ratioX() {
        int w = host.getWidth();
        return w <= 0 ? 0.5f : Math.max(0f, Math.min(1f, x / w));
    }

    public float ratioY() {
        int h = host.getHeight();
        return h <= 0 ? 0.5f : Math.max(0f, Math.min(1f, y / h));
    }

    /** 指针挪到屏幕正中并显示 */
    public void show() {
        if (host.getWidth() == 0) {          // 还没量完尺寸，等一帧
            host.post(this::show);
            return;
        }
        if (!visible) {
            x = host.getWidth() / 2f;
            y = host.getHeight() / 2f;
        }
        moveTo(x, y);
        cursor.setVisibility(View.VISIBLE);
        cursor.bringToFront();
        visible = true;
    }

    public void hide() {
        cursor.setVisibility(View.GONE);
        visible = false;
    }

    public void setPanSink(PanSink s) {
        this.sink = s;
    }

    /**
     * 箭头实际占的尺寸（px）。热点在左上角，所以能走到的最大 x 是
     * 「屏宽 - 箭头宽」，否则箭头会顶出屏幕——用户看到的就是"鼠标跑到屏幕外了"。
     */
    private float[] span() {
        float k = Math.max(1f, host.getResources().getDisplayMetrics().widthPixels / 1280f);
        return new float[]{14f * k + 6f, 22f * k + 6f};
    }

    public void moveTo(float nx, float ny) {
        int w = host.getWidth(), h = host.getHeight();
        if (w <= 0 || h <= 0) return;
        float[] s = span();
        x = Math.max(0, Math.min(Math.max(0, w - s[0]), nx));
        y = Math.max(0, Math.min(Math.max(0, h - s[1]), ny));
        cursor.setX(x);
        cursor.setY(y);
    }

    /**
     * 在指针位置点一下。
     * DOWN 和 UP 之间隔 60ms：WebView 判定"点击"需要它俩在同一个点上、
     * 且间隔超过触摸阈值一点点，太急会被当成抖动丢掉。
     */
    public void click() {
        final WebView wv = src.webView();
        if (wv == null) return;

        int[] wh = new int[2];
        int[] hh = new int[2];
        wv.getLocationOnScreen(wh);
        host.getLocationOnScreen(hh);
        final float lx = x + hh[0] - wh[0];
        final float ly = y + hh[1] - wh[1];

        cursor.flash();

        long t0 = SystemClock.uptimeMillis();
        MotionEvent down = MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, lx, ly, 0);
        wv.dispatchTouchEvent(down);
        down.recycle();

        cursor.postDelayed(() -> {
            long t1 = SystemClock.uptimeMillis();
            MotionEvent up = MotionEvent.obtain(t0, t1, MotionEvent.ACTION_UP, lx, ly, 0);
            wv.dispatchTouchEvent(up);
            up.recycle();
        }, 60);
    }

    /**
     * 按住不放时略快一点，否则从屏幕一头走到另一头要按几十下。
     * 加速幅度收着给：原来最高 4.2 倍，按住时箭头是"窜"过去的（0.1 秒横穿半屏），
     * 现在最高 2.2 倍，配合 130ms 的补发间隔约 0.3 屏/秒，能看清它走到哪。
     * 顶到边还继续按 = 让网页往那个方向滚（电视上常见的"贴边滚动"手感）。
     */
    public void step(int dx, int dy, int repeatCount) {
        if (!visible) return;
        float base = Math.max(8f, host.getWidth() / 90f);
        float k = 1f + Math.min(repeatCount, 6) * 0.2f;

        float px = x, py = y;
        moveTo(x + dx * base * k, y + dy * base * k);

        // 判"顶住"要看「移动之后有没有真的挪动」，不能看「原来是不是在边上」。
        // 改之前：箭头已经贴边时，这一下按下去什么都不发生，要按第二下才滚——
        // 用户点按一次，看到的就是"完全不滚"。
        boolean stuckX = dx != 0 && Math.abs(x - px) < 0.5f;
        boolean stuckY = dy != 0 && Math.abs(y - py) < 0.5f;
        if ((stuckX || stuckY) && sink != null) {
            int w = host.getWidth(), h = host.getHeight();
            sink.pan(stuckX ? Integer.signum(dx) : 0,
                     stuckY ? Integer.signum(dy) : 0,
                     w <= 0 ? 0.5f : x / w,
                     h <= 0 ? 0.5f : y / h);
        }
    }

    /**
     * 贴边滚动的第二通道：派发一串真实的触摸滑动。
     *
     * JS 的 scrollLeft 只能滚"overflow 容器"，页面若用 transform 位移
     * 或自定义拖拽来移动内容，JS 那条路就是死的。触摸滑动对网页来说
     * 和手指划屏完全一样，能走到页面自己的逻辑里。
     *
     * 方向：想看右边（dx>0）= 内容左移 = 手指从右往左划。
     */
    public void swipe(int dx, int dy) {
        final WebView wv = src.webView();
        if (wv == null) return;
        int w = host.getWidth(), h = host.getHeight();
        if (w <= 0 || h <= 0) return;

        int[] wh = new int[2];
        int[] hh = new int[2];
        wv.getLocationOnScreen(wh);
        host.getLocationOnScreen(hh);
        float ox = hh[0] - wh[0];
        float oy = hh[1] - wh[1];

        // 起点放在指针那一侧的内侧，终点反向走 8% 屏宽（或高）。
        // 原来 32% 太远：一次滑动就带惯性滑出去半屏，连发几次直接飞到另一边。
        float x0 = dx > 0 ? w * 0.80f : (dx < 0 ? w * 0.20f : w * 0.5f);
        float y0 = dy > 0 ? h * 0.80f : (dy < 0 ? h * 0.20f : h * 0.5f);
        float x1 = x0 - dx * w * 0.08f;
        float y1 = y0 - dy * h * 0.08f;

        final long t0 = SystemClock.uptimeMillis();
        final int steps = 8;
        sendTouch(wv, t0, t0, MotionEvent.ACTION_DOWN, x0 + ox, y0 + oy);
        for (int i = 1; i <= steps; i++) {
            float f = i / (float) steps;
            long t = t0 + i * 16L;
            sendTouch(wv, t0, t, MotionEvent.ACTION_MOVE, x0 + (x1 - x0) * f + ox, y0 + (y1 - y0) * f + oy);
        }
        // 终点再"按住不动"两帧才抬手：手指速度归零，网页就不会判成甩动，
        // 不会有 fling 惯性继续往前冲。
        sendTouch(wv, t0, t0 + (steps + 2) * 16L, MotionEvent.ACTION_MOVE, x1 + ox, y1 + oy);
        sendTouch(wv, t0, t0 + (steps + 3) * 16L, MotionEvent.ACTION_UP, x1 + ox, y1 + oy);

        cursor.flash();
    }

    private static void sendTouch(WebView wv, long downTime, long time, int action, float x, float y) {
        MotionEvent ev = MotionEvent.obtain(downTime, time, action, x, y, 0);
        try {
            wv.dispatchTouchEvent(ev);
        } catch (Throwable ignored) {
        }
        ev.recycle();
    }

    /** 这个键是不是"指针专用"（方向 + OK） */
    public static boolean isPointerKey(int kc) {
        return kc == KeyEvent.KEYCODE_DPAD_UP || kc == KeyEvent.KEYCODE_DPAD_DOWN
                || kc == KeyEvent.KEYCODE_DPAD_LEFT || kc == KeyEvent.KEYCODE_DPAD_RIGHT
                || kc == KeyEvent.KEYCODE_DPAD_CENTER || kc == KeyEvent.KEYCODE_ENTER;
    }

    /** true 表示这个键归指针处理，Activity 不要再往下传 */
    public boolean handleKey(KeyEvent ev) {
        int kc = ev.getKeyCode();
        boolean down = ev.getAction() == KeyEvent.ACTION_DOWN;

        switch (kc) {
            case KeyEvent.KEYCODE_DPAD_UP:
                if (down) step(0, -1, ev.getRepeatCount());
                return true;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                if (down) step(0, 1, ev.getRepeatCount());
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
                if (down) step(-1, 0, ev.getRepeatCount());
                return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                if (down) step(1, 0, ev.getRepeatCount());
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
                if (down && ev.getRepeatCount() == 0) click();
                return true;
            default:
                return false;
        }
    }

    private static int dp(Context c, int v) {
        return (int) (v * c.getResources().getDisplayMetrics().density + 0.5f);
    }

    // ------------------------------------------------------------------

    /** 白色小箭头，点一下会闪一下黄，用来确认"这一下点到了" */
    private static class Cursor extends View {

        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private long flashAt = 0;

        Cursor(Context c) {
            super(c);
            fill.setStyle(Paint.Style.FILL);
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setColor(0xCC000000);
            stroke.setStrokeWidth(dp(c, 3));
            setClickable(false);
            setFocusable(false);
        }

        void flash() {
            flashAt = SystemClock.uptimeMillis();
            invalidate();
        }

        @Override
        protected void onDraw(Canvas cv) {
            // 箭头按屏幕宽度缩放：1080p 上约 30px 高，4K 上自动翻倍
            float dw = getResources().getDisplayMetrics().widthPixels;
            float k = Math.max(1f, dw / 1280f);

            // 经典鼠标箭头轮廓（热点在左上角）
            path.reset();
            path.moveTo(0, 0);
            path.lineTo(0, 19 * k);
            path.lineTo(4.8f * k, 14.6f * k);
            path.lineTo(8.0f * k, 21.4f * k);
            path.lineTo(11.0f * k, 19.8f * k);
            path.lineTo(7.9f * k, 13.2f * k);
            path.lineTo(13.8f * k, 13.2f * k);
            path.close();

            boolean hot = SystemClock.uptimeMillis() - flashAt < 200;
            fill.setColor(hot ? 0xFFFFD84D : Color.WHITE);

            cv.drawPath(path, fill);
            cv.drawPath(path, stroke);

            // 热点圆圈，方便看清到底指在哪一点
            Paint dot = stroke;
            dot.setStyle(Paint.Style.FILL);
            dot.setColor(hot ? 0xFFFFD84D : Color.WHITE);
            cv.drawCircle(0, 0, 2.4f * k, dot);
            dot.setStyle(Paint.Style.STROKE);

            if (hot) postInvalidateDelayed(220);
        }
    }
}
