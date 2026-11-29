package com.dyintv.probe;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * 电视上的文字输入。
 *
 * 起因：登录要输手机号和短信验证码，电视没有键盘，遥控器也调不出输入法。
 *
 * 两条路一起走：
 *   1) 一个看不见的 EditText 挂在界面上，打开面板时让它获焦并请求系统输入法。
 *      电视上如果装了输入法（部分国产电视有），会直接弹出来，用遥控器选字即可。
 *   2) 同时显示自绘数字键盘。输入法弹不出来（多数纯电视盒子就是没有）时用它。
 *      手机号、验证码都是数字，数字键盘够用。
 *
 * 两个入口都写进同一个 EditText，所以系统键盘打的字和自绘键盘按的字能混着来。
 * 确定时把整串文字交给回调，由调用方通过 JS 写进网页里。
 */
public class InputPad {

    public interface Sink {
        void onCommit(String text);

        void onCancel();
    }

    private static final int MAX_LEN = 64;

    private final Activity act;
    private final ViewGroup host;
    private final Sink sink;

    private final FrameLayout root;       // 全屏遮罩（挡住底下的点击）
    private final LinearLayout panel;
    private final TextView titleView;
    private final TextView valueView;     // 显示已输入内容
    private final TextView tipView;
    private final EditText hidden;        // 承载系统输入法的那一位

    private final List<TextView> keys = new ArrayList<>();
    private int row = 0, col = 0;
    private boolean open = false;

    private final Handler h = new Handler(Looper.getMainLooper());

    public InputPad(Activity act, ViewGroup host, Sink sink) {
        this.act = act;
        this.host = host;
        this.sink = sink;

        // ---- 看不见的 EditText：只为把系统输入法叫出来 ----
        hidden = new EditText(act);
        hidden.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        hidden.setSingleLine(true);
        hidden.setTextColor(Color.TRANSPARENT);
        hidden.setBackground(null);
        hidden.setCursorVisible(false);
        hidden.setAlpha(0.01f);           // 完全 0 有些机型会认为不可见而不给焦点
        FrameLayout.LayoutParams hlp = new FrameLayout.LayoutParams(dp(2), dp(2));
        hlp.leftMargin = -dp(4);
        hlp.topMargin = -dp(4);
        host.addView(hidden, hlp);
        hidden.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {}
            public void afterTextChanged(Editable s) {
                if (open) refresh();
            }
        });

        // ---- 遮罩 ----
        root = new FrameLayout(act);
        root.setBackgroundColor(0x99000000);
        root.setVisibility(View.GONE);
        root.setFocusable(true);
        root.setFocusableInTouchMode(true);
        // 点在面板外面 = 取消
        root.setOnClickListener(v -> cancel());

        panel = new LinearLayout(act);
        panel.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable pbg = new GradientDrawable();
        pbg.setColor(0xFF15191E);
        pbg.setCornerRadius(dp(18));
        pbg.setStroke(dp(1), 0xFF2E353D);
        panel.setBackground(pbg);
        panel.setPadding(dp(20), dp(16), dp(20), dp(16));

        titleView = new TextView(act);
        titleView.setTextColor(0xFFB9C2CC);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        titleView.setText("输入手机号 / 验证码");
        panel.addView(titleView);

        valueView = new TextView(act);
        valueView.setTextColor(Color.WHITE);
        valueView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 30);
        valueView.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        valueView.setSingleLine(true);
        valueView.setPadding(dp(14), dp(10), dp(14), dp(10));
        valueView.setMinHeight(dp(64));
        GradientDrawable vbg = new GradientDrawable();
        vbg.setColor(0xFF0C0F13);
        vbg.setCornerRadius(dp(10));
        vbg.setStroke(dp(1), 0xFF39414A);
        valueView.setBackground(vbg);
        LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(-1, -2);
        vlp.topMargin = dp(8);
        panel.addView(valueView, vlp);

        tipView = new TextView(act);
        tipView.setTextColor(0xFF7D8894);
        tipView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        tipView.setText("方向键选键 · OK 输入 · 菜单键叫系统键盘 · 返回关闭");
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(-1, -2);
        tlp.topMargin = dp(6);
        tlp.bottomMargin = dp(10);
        panel.addView(tipView, tlp);

        buildKeys();

        FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(dp(360), -2, Gravity.CENTER);
        root.addView(panel, plp);
        host.addView(root, new FrameLayout.LayoutParams(-1, -1));
    }

    private void buildKeys() {
        String[][] rows = {
                {"1", "2", "3"},
                {"4", "5", "6"},
                {"7", "8", "9"},
                {"删", "0", "清空"},
        };
        for (String[] r : rows) {
            LinearLayout line = new LinearLayout(act);
            line.setOrientation(LinearLayout.HORIZONTAL);
            for (String label : r) {
                TextView k = key(label);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(50));
                lp.weight = 1;
                lp.rightMargin = dp(8);
                lp.topMargin = dp(8);
                line.addView(k, lp);
                keys.add(k);
            }
            panel.addView(line, new LinearLayout.LayoutParams(-1, -2));
        }

        LinearLayout bottom = new LinearLayout(act);
        bottom.setOrientation(LinearLayout.HORIZONTAL);

        TextView cancelBtn = key("取消");
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, dp(54));
        clp.weight = 1;
        clp.rightMargin = dp(8);
        clp.topMargin = dp(14);
        bottom.addView(cancelBtn, clp);
        cancelBtn.setTag("cancel");
        keys.add(cancelBtn);

        TextView okBtn = key("确定");
        LinearLayout.LayoutParams olp = new LinearLayout.LayoutParams(0, dp(54));
        olp.weight = 2;
        olp.topMargin = dp(14);
        bottom.addView(okBtn, olp);
        okBtn.setTag("ok");
        keys.add(okBtn);
        okBtn.setBackground(bg(0xFF2F6FEB));

        panel.addView(bottom, new LinearLayout.LayoutParams(-1, -2));
    }

    private TextView key(String label) {
        TextView t = new TextView(act);
        t.setText(label);
        t.setTextColor(Color.WHITE);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, label.length() > 1 ? 17 : 22);
        t.setGravity(Gravity.CENTER);
        t.setFocusable(false);            // 焦点由我们自己画，不走系统焦点
        t.setBackground(bg(0xFF262C33));
        t.setOnClickListener(v -> press(t));
        return t;
    }

    private GradientDrawable bg(int color) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(10));
        return d;
    }

    // ------------------------------------------------------------------

    public boolean isOpen() {
        return open;
    }

    /** 打开面板。initial 一般留空；要接着改上次的内容再传进来 */
    public void open(String initial) {
        if (open) return;
        open = true;
        row = 0;
        col = 0;

        hidden.setText(initial == null ? "" : initial);
        hidden.setSelection(hidden.getText().length());
        root.setVisibility(View.VISIBLE);
        root.bringToFront();
        refresh();
        highlight();

        // 让隐藏 EditText 拿到焦点并请求系统输入法。
        // 电视装了输入法 → 屏幕下半部分会浮出键盘，直接用遥控器在上面选；
        // 没装 → 什么也不会发生，用户用下面这套自绘键盘。
        hidden.postDelayed(() -> {
            hidden.requestFocus();
            InputMethodManager imm =
                    (InputMethodManager) act.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) {
                try {
                    imm.showSoftInput(hidden, InputMethodManager.SHOW_IMPLICIT);
                } catch (Throwable ignored) {
                }
            }
            // 稍等一下看输入法到底有没有起来，把结果写在提示里
            h.postDelayed(() -> {
                if (!open) return;
                boolean up = false;
                try {
                    up = imm != null && imm.isActive(hidden);
                } catch (Throwable ignored) {
                }
                tipView.setText(up
                        ? "系统键盘已弹出 · 直接用遥控器在上面打字 · 本面板也能按"
                        : "这台设备没有系统键盘 · 用方向键 + OK 按下面的数字");
            }, 700);
        }, 120);
    }

    public void close() {
        if (!open) return;
        open = false;
        root.setVisibility(View.GONE);
        try {
            InputMethodManager imm =
                    (InputMethodManager) act.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.hideSoftInputFromWindow(hidden.getWindowToken(), 0);
        } catch (Throwable ignored) {
        }
        hidden.clearFocus();
    }

    private void cancel() {
        close();
        sink.onCancel();
    }

    private void commit() {
        String text = text();
        close();
        sink.onCommit(text);
    }

    private String text() {
        return hidden.getText() == null ? "" : hidden.getText().toString();
    }

    private void press(View v) {
        Object tag = v.getTag();
        if ("ok".equals(tag)) {
            commit();
            return;
        }
        if ("cancel".equals(tag)) {
            cancel();
            return;
        }
        TextView t = (TextView) v;
        String label = t.getText().toString();
        inject(label);
    }

    /** 自绘键盘按下的字符，写进同一个 EditText（系统键盘打的字也在这儿） */
    private void inject(String label) {
        Editable e = hidden.getText();
        if ("删".equals(label)) {
            int s = hidden.getSelectionStart();
            int en = hidden.getSelectionEnd();
            if (s != en) {
                e.delete(Math.min(s, en), Math.max(s, en));
            } else if (s > 0) {
                e.delete(s - 1, s);
            }
        } else if ("清空".equals(label)) {
            e.clear();
        } else {
            if (e.length() >= MAX_LEN) return;
            int s = Math.max(0, hidden.getSelectionStart());
            e.insert(s, label);
        }
        hidden.setSelection(hidden.getText().length());
        refresh();
    }

    private void refresh() {
        String t = text();
        valueView.setText(t.length() == 0 ? "—" : t);
    }

    private void highlight() {
        for (TextView k : keys) {
            boolean on = k == current();
            GradientDrawable d;
            Object tag = k.getTag();
            if ("ok".equals(tag)) d = bg(on ? 0xFF4C86F5 : 0xFF2F6FEB);
            else if ("cancel".equals(tag)) d = bg(on ? 0xFF3A424B : 0xFF262C33);
            else d = bg(on ? 0xFF3D4854 : 0xFF262C33);
            if (on) d.setStroke(dp(2), Color.WHITE);
            k.setBackground(d);
            k.setTextColor(on ? Color.WHITE : 0xFFD6DBE1);
        }
    }

    private TextView current() {
        int index = row * 3 + col;
        if (row == 4) index = 12 + col;          // 最后一行只有两个键
        return (index >= 0 && index < keys.size()) ? keys.get(index) : null;
    }

    private int cols(int r) {
        return r == 4 ? 2 : 3;
    }

    /** 面板打开时按键全归它管；返回 true 表示已消费 */
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (!open) return false;

        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_UP:
                if (row > 0) { row--; col = Math.min(col, cols(row) - 1); highlight(); }
                return true;

            case KeyEvent.KEYCODE_DPAD_DOWN:
                if (row < 4) { row++; col = Math.min(col, cols(row) - 1); highlight(); }
                return true;

            case KeyEvent.KEYCODE_DPAD_LEFT:
                if (col > 0) { col--; highlight(); }
                return true;

            case KeyEvent.KEYCODE_DPAD_RIGHT:
                if (col < cols(row) - 1) { col++; highlight(); }
                return true;

            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
                if (event.getRepeatCount() == 0) {
                    TextView k = current();
                    if (k != null) {
                        k.animate().scaleX(0.94f).scaleY(0.94f).setDuration(60)
                                .withEndAction(() -> k.animate().scaleX(1f).scaleY(1f)
                                        .setDuration(60).start()).start();
                        press(k);
                    }
                }
                return true;

            case KeyEvent.KEYCODE_MENU:
            case KeyEvent.KEYCODE_INFO: {
                // 再叫一次系统键盘：有些机型第一次请求会被吞掉
                hidden.requestFocus();
                InputMethodManager imm =
                        (InputMethodManager) act.getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null) {
                    try {
                        imm.showSoftInput(hidden, InputMethodManager.SHOW_FORCED);
                        tipView.setText("已再次请求系统键盘");
                    } catch (Throwable ignored) {
                    }
                }
                return true;
            }

            case KeyEvent.KEYCODE_DEL:
                inject("删");
                return true;

            case KeyEvent.KEYCODE_BACK:
                cancel();
                return true;

            default:
                break;
        }

        // 遥控器带数字键的（少数机型），直接打进框里
        if (keyCode >= KeyEvent.KEYCODE_0 && keyCode <= KeyEvent.KEYCODE_9) {
            inject(String.valueOf(keyCode - KeyEvent.KEYCODE_0));
            return true;
        }
        return true;    // 面板开着就别让按键漏到播放器
    }

    private int dp(int v) {
        return (int) (v * act.getResources().getDisplayMetrics().density + 0.5f);
    }
}
