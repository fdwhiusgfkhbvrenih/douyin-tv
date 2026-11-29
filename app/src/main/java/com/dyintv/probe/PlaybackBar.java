package com.dyintv.probe;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;

/**
 * 进度条：一条线上叠"已缓冲"和"已播放"两段，末端一颗小圆点，可拖动。
 *
 * 不用系统 SeekBar 的原因：SeekBar 自带焦点和触摸逻辑，在电视上会和
 * 遥控器焦点系统抢事件，在手机上又会跟整屏滑动手势打架。这里自己画、
 * 自己收触摸，判定逻辑全部交给上层。
 *
 * View 本身给到 40dp 高：3dp 的细线好看，但手指按不准，真正的触摸热区
 * 是这 40dp。
 */
public class PlaybackBar extends View {

    private final Paint pBase = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pBuf = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pPlay = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pKnob = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();

    private float played = 0f;
    private float buffered = 0f;

    /** 线的一半高度：常态 1.5dp，拖动时 4dp，粗细变化本身就是"手已经抓住了"的反馈 */
    private final float lineHalf;
    private final float dragHalf;
    private final float knobR;
    private final float knobDragR;

    private boolean dragging = false;

    public PlaybackBar(Context c) {
        super(c);

        pBase.setColor(0x4DFFFFFF);   // 底：整条轨道
        pBuf.setColor(0x80FFFFFF);    // 已缓冲：稍亮，能看出"后面还有多少"
        pPlay.setColor(0xF2FFFFFF);   // 已播放：最亮
        pKnob.setColor(0xFFFFFFFF);

        float d = c.getResources().getDisplayMetrics().density;
        lineHalf = 1.5f * d;
        dragHalf = 4f * d;
        knobR = 3f * d;
        knobDragR = 6f * d;

        // 自己收触摸，不依赖 Activity 层层传递
        setClickable(true);
    }

    /** 0..1 */
    public void setProgress(float playedRatio, float bufferedRatio) {
        float p = clamp(playedRatio);
        float b = clamp(bufferedRatio);

        // 只在视觉上有变化时才重绘，省掉 4K 上无谓的合成
        if (Math.abs(p - played) < 0.002f && Math.abs(b - buffered) < 0.01f) return;

        played = p;
        // 注意不是 max(b, p)：拖动预览时播放头会跑到缓冲段前面去，
        // 强行拉平会让"已缓冲"看起来一下满了，反而误导。
        buffered = b;
        invalidate();
    }

    public void setDragging(boolean d) {
        if (dragging == d) return;
        dragging = d;
        invalidate();
    }

    public boolean isDragging() {
        return dragging;
    }

    /** 把 x 坐标换算成 0..1 的进度 */
    public float ratioAt(float x) {
        int w = getWidth();
        if (w <= 0) return 0f;
        return clamp(x / (float) w);
    }

    private static float clamp(float v) {
        if (Float.isNaN(v) || v < 0f) return 0f;
        return Math.min(v, 1f);
    }

    @Override
    protected void onDraw(Canvas c) {
        float w = getWidth();
        float h = getHeight();
        if (w <= 0 || h <= 0) return;

        float cy = h / 2f;
        float r = Math.min(dragging ? dragHalf : lineHalf, h / 2f);

        rect.set(0, cy - r, w, cy + r);
        c.drawRoundRect(rect, r, r, pBase);

        if (buffered > 0) {
            rect.set(0, cy - r, w * buffered, cy + r);
            c.drawRoundRect(rect, r, r, pBuf);
        }

        if (played > 0) {
            rect.set(0, cy - r, w * played, cy + r);
            c.drawRoundRect(rect, r, r, pPlay);
        }

        // 末端圆点：拖动时放大，手指在哪一眼就能看到
        float kr = dragging ? knobDragR : knobR;
        float kx = Math.max(kr, Math.min(w - kr, w * played));
        c.drawCircle(kx, cy, kr, pKnob);

        // 拖动时在圆点外面加一圈描边，4K 远看也认得出"正在拖"
        if (dragging) {
            pKnob.setStyle(Paint.Style.STROKE);
            pKnob.setStrokeWidth(Math.max(1f, knobDragR * 0.45f));
            pKnob.setColor(0x66FFFFFF);
            c.drawCircle(kx, cy, kr * 2.1f, pKnob);
            pKnob.setStyle(Paint.Style.FILL);
            pKnob.setColor(0xFFFFFFFF);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        // 拖动期间也要把事件吃下来，否则手指滑出这条 40dp 就断了
        return dragging || super.onTouchEvent(ev);
    }
}
