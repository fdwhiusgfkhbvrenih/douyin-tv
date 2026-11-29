package com.dyintv.probe;

import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 手机上的"虚拟遥控器"——只在手机出现，电视上不建。
 *
 * 存在的理由：改遥控器相关逻辑时，人往往手里只有手机。这个面板把按键
 * 合成成真的 {@link KeyEvent} 打进 {@code Activity.dispatchKeyEvent}，
 * 走的是和遥控器**完全同一条**路径（包括登录页那层拦截）。
 * 所以在这里测通的，在电视上也是通的；反过来也一样。
 *
 * 如果为了省事直接调 next()/showPanel()，测出来的东西就不可信了——
 * 那是在测"我写的另一个入口"，不是在测遥控器。
 */
public class RemotePad {

    private static final int REPEAT_MS = 130;

    private final Activity act;
    private final FrameLayout toggle;
    private final LinearLayout panel;
    private final TextView toggleLabel;
    private final Handler h = new Handler(Looper.getMainLooper());

    private boolean open = false;
    private int repeatKey = -1;
    private int repeatCount = 0;
    private long downAt = 0;

    /** 只在手机上建：电视没触摸屏，也不需要它 */
    public static boolean isPhone(Context c) {
        try {
            // 系统明确说是电视 → 一定不要
            android.app.UiModeManager um =
                    (android.app.UiModeManager) c.getSystemService(Context.UI_MODE_SERVICE);
            if (um != null && um.getCurrentModeType() == Configuration.UI_MODE_TYPE_TELEVISION) {
                return false;
            }
            PackageManager pm = c.getPackageManager();
            if (pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK)) return false;
            if (pm.hasSystemFeature(PackageManager.FEATURE_TELEVISION)) return false;
            if (!pm.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)) return false;

            // 兜一层：短边小于 1000dp 才当手机（电视动辄 1080 以上）
            DisplayMetrics dm = c.getResources().getDisplayMetrics();
            int min = Math.min(dm.widthPixels, dm.heightPixels);
            int minDp = (int) (min / dm.density);
            return minDp < 1000;
        } catch (Throwable t) {
            return false;
        }
    }

    public RemotePad(Activity act, FrameLayout host) {
        this.act = act;

        // —— 收起状态的小圆钮 ——
        toggle = new FrameLayout(act);
        GradientDrawable tb = new GradientDrawable();
        tb.setColor(0xB3000000);
        tb.setCornerRadius(dp(23));
        tb.setStroke(dp(1), 0x66FFFFFF);
        toggle.setBackground(tb);
        toggle.setClickable(true);
        toggle.setFocusable(false);

        toggleLabel = new TextView(act);
        toggleLabel.setText("遥控");
        toggleLabel.setTextColor(0xE6FFFFFF);
        toggleLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        toggleLabel.setGravity(Gravity.CENTER);
        toggle.addView(toggleLabel, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));

        FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(dp(46), dp(46));
        tlp.gravity = Gravity.BOTTOM | Gravity.END;
        tlp.rightMargin = dp(10);
        tlp.bottomMargin = dp(96);      // 让开播放器的进度条和时间
        host.addView(toggle, tlp);

        toggle.setOnClickListener(v -> setOpen(!open));

        // —— 展开后的键盘 ——
        panel = new LinearLayout(act);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(6), dp(8), dp(6), dp(8));
        GradientDrawable pb = new GradientDrawable();
        pb.setColor(0xCC14161A);
        pb.setCornerRadius(dp(14));
        pb.setStroke(dp(1), 0x40FFFFFF);
        panel.setBackground(pb);
        panel.setClickable(true);          // 点在缝隙里也别漏给下面的手势
        panel.setVisibility(View.GONE);

        TextView cap = new TextView(act);
        cap.setText("虚拟遥控 · 仅手机");
        cap.setTextColor(0x80FFFFFF);
        cap.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9);
        cap.setGravity(Gravity.CENTER);
        panel.addView(cap, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        panel.addView(row(btn("▲", KeyEvent.KEYCODE_DPAD_UP, 1)), rowLp());
        panel.addView(row(btn("◀", KeyEvent.KEYCODE_DPAD_LEFT, 1),
                btn("OK", KeyEvent.KEYCODE_DPAD_CENTER, 2),
                btn("▶", KeyEvent.KEYCODE_DPAD_RIGHT, 1)), rowLp());
        panel.addView(row(btn("▼", KeyEvent.KEYCODE_DPAD_DOWN, 1)), rowLp());

        LinearLayout small = new LinearLayout(act);
        small.setOrientation(LinearLayout.HORIZONTAL);
        small.setGravity(Gravity.CENTER);
        small.addView(btn("返回", KeyEvent.KEYCODE_BACK, 0), btnLp(46, 36));
        small.addView(btn("菜单", KeyEvent.KEYCODE_MENU, 0), btnLp(46, 36));
        small.addView(btn("菜单2", KeyEvent.KEYCODE_INFO, 0), btnLp(52, 36));
        panel.addView(small, rowLp());

        FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        plp.gravity = Gravity.BOTTOM | Gravity.END;
        plp.rightMargin = dp(8);
        plp.bottomMargin = dp(150);
        host.addView(panel, plp);
    }

    /** 登录页把 WebView 提到最前，会把遥控器盖住 —— 每次进登录都重新提到最前 */
    public void bringToFront() {
        toggle.bringToFront();
        if (open) panel.bringToFront();
    }

    public void setOpen(boolean v) {
        open = v;
        panel.setVisibility(v ? View.VISIBLE : View.GONE);
        toggleLabel.setText(v ? "收起" : "遥控");
        if (v) panel.bringToFront();
        toggle.bringToFront();
    }

    // ------------------------------------------------------------------
    // 按键合成
    // ------------------------------------------------------------------

    /**
     * mode 0 = 单发（返回/菜单）
     * mode 1 = 连发（方向键，按住会一直走）
     * mode 2 = 长按（OK：按住 550ms 后补发一个 repeat=1 的 DOWN，
     *          这才是 framework 认的"长按"，onKeyLongPress 才会被调用）
     */
    private TextView btn(String label, int keyCode, int mode) {
        TextView t = new TextView(act);
        t.setText(label);
        t.setTextColor(Color.WHITE);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, label.length() > 1 ? 13 : 17);
        t.setGravity(Gravity.CENTER);
        t.setFocusable(false);

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF2A2E35);
        bg.setCornerRadius(dp(9));
        t.setBackground(bg);
        t.setLayoutParams(btnLp(52, 44));

        t.setOnTouchListener((v, ev) -> {
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    v.setAlpha(0.55f);
                    downAt = SystemClock.uptimeMillis();
                    send(keyCode, KeyEvent.ACTION_DOWN, 0);
                    if (mode == 1) startRepeat(keyCode, 420, REPEAT_MS, 0);
                    else if (mode == 2) startRepeat(keyCode, 550, 160, 3);
                    return true;

                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    v.setAlpha(1f);
                    stopRepeat();
                    // 抬手：取消/抬起都发一个 UP，让按键逻辑完整走一遍
                    send(keyCode, KeyEvent.ACTION_UP, 0);
                    return true;

                default:
                    return true;
            }
        });
        return t;
    }

    /** 按住不放：像真遥控器一样连续发 DOWN，靠 repeatCount 触发加速/长按 */
    private void startRepeat(final int keyCode, long delay, long interval, int maxCount) {
        stopRepeat();
        repeatKey = keyCode;
        repeatCount = 0;
        final long gap = interval;
        final int cap = maxCount;
        h.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (repeatKey != keyCode) return;
                repeatCount++;
                send(keyCode, KeyEvent.ACTION_DOWN, repeatCount);
                if (cap > 0 && repeatCount >= cap) return;
                h.postDelayed(this, gap);
            }
        }, delay);
    }

    private void stopRepeat() {
        repeatKey = -1;
        repeatCount = 0;
        h.removeCallbacksAndMessages(null);
    }

    private void send(int keyCode, int action, int repeat) {
        long now = SystemClock.uptimeMillis();
        KeyEvent ev = new KeyEvent(downAt == 0 ? now : downAt, now, action, keyCode, repeat);
        act.dispatchKeyEvent(ev);
    }

    // ------------------------------------------------------------------

    private LinearLayout row(View... children) {
        LinearLayout l = new LinearLayout(act);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER);
        for (View c : children) l.addView(c);
        return l;
    }

    private LinearLayout.LayoutParams rowLp() {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.topMargin = dp(4);
        return p;
    }

    private LinearLayout.LayoutParams btnLp(int w, int h) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(dp(w), dp(h));
        p.leftMargin = dp(3);
        p.rightMargin = dp(3);
        return p;
    }

    private int dp(int v) {
        return (int) (v * act.getResources().getDisplayMetrics().density + 0.5f);
    }
}
