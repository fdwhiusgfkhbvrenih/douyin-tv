package com.dyintv.probe;

import android.app.Activity;
import android.app.ActivityManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.SystemClock;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 抖音TV 体检
 *
 * 目的只有一个：在这台电视上，用真实的 WebView 环境，验证三件事
 *   1. WebView 能不能正常创建、能不能跑 JS（部分 TV 系统裁过）
 *   2. 能不能拿到登录态（扫码后 cookie 是否落下来）
 *   3. 抖音的推荐流接口，返回的是数据还是空数组
 *
 * 界面是纯原生 View，抖音页面只在"登录"时露出来，检测时被移出屏幕外。
 */
public class MainActivity extends Activity {

    private static final String HOME = "https://www.douyin.com/";
    private static final String DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<String> logLines = new ArrayList<>();

    private final Runnable summarizeTask = new Runnable() {
        @Override
        public void run() {
            summarize();
        }
    };

    private TextView logView;
    private ScrollView logScroll;
    private Button btnLogin;
    private Button btnProbe;
    private Button btnManual;
    private WebView webView;
    private FrameLayout container;
    private RemotePointer pointer;   // 登录页的遥控器鼠标
    private RemotePad remotePad;     // 手机上的虚拟遥控器（电视不建）
    private InputPad inputPad;       // 登录时输手机号 / 验证码
    private long lastPanAt = 0;
    private boolean okDown = false;
    private boolean okLongFired = false;
    private int loginTry = 0;

    private final List<Hit> hits = new ArrayList<>();
    private final Map<String, Item> items = new LinkedHashMap<>();
    private final Set<String> seenIds = new HashSet<>();

    private volatile boolean probing = false;
    private boolean webViewOk = false;
    private String webViewVersion = "?";

    // ------------------------------------------------------------------
    // 生命周期
    // ------------------------------------------------------------------

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildUi();
        checkEnv();
    }

    @Override
    protected void onDestroy() {
        try {
            if (webView != null) {
                webView.loadUrl("about:blank");
                webView.destroy();
            }
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }

    /**
     * 登录页里，WebView 会自己吃掉方向键（拿去做页面内焦点导航），
     * Activity.onKeyDown 根本轮不到，所以必须在这一层拦。
     */
    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        boolean inline = webView != null && webView.getVisibility() == View.VISIBLE
                && "inline".equals(webView.getTag());
        if (inline && pointer != null) {
            boolean down = event.getAction() == KeyEvent.ACTION_DOWN;

            // 输入面板开着：按键全归它
            if (inputPad != null && inputPad.isOpen()) {
                return down ? inputPad.onKeyDown(event.getKeyCode(), event) : true;
            }

            if (event.getKeyCode() == KeyEvent.KEYCODE_BACK) {
                if (down && pointer.isVisible()) {
                    pointer.hide();
                    return true;
                }
                return super.dispatchKeyEvent(event);
            }

            if (event.getKeyCode() == KeyEvent.KEYCODE_MENU
                    || event.getKeyCode() == KeyEvent.KEYCODE_INFO) {
                if (down) fitPage();
                return true;
            }

            int kc = event.getKeyCode();
            boolean isOk = kc == KeyEvent.KEYCODE_DPAD_CENTER || kc == KeyEvent.KEYCODE_ENTER;

            // OK：短按点击，长按输入手机号 / 验证码
            if (isOk) {
                if (down) {
                    if (!pointer.isVisible()) {
                        pointer.show();
                        log("指针已出现：方向键移动，OK 点击，长按 OK 输入文字");
                        return true;
                    }
                    if (event.getRepeatCount() == 0) {
                        okDown = true;
                        okLongFired = false;
                    } else if (!okLongFired) {
                        okLongFired = true;
                        openInputPad();
                    }
                } else {
                    boolean tap = okDown && !okLongFired;
                    okDown = false;
                    if (tap) {
                        pointer.click();
                        main.postDelayed(this::maybeInputUnderPointer, 320);
                    }
                }
                return true;
            }

            if (RemotePointer.isPointerKey(kc)) {
                if (down) {
                    if (!pointer.isVisible()) {
                        pointer.show();
                        log("指针已出现：方向键移动，OK 点击");
                        return true;
                    }
                    pointer.handleKey(event);
                }
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public void onBackPressed() {
        if (webView == null) {
            super.onBackPressed();
            return;
        }
        Object tag = webView.getTag();
        if ("inline".equals(tag)) {
            hideWeb();
            return;
        }
        if ("manual".equals(tag)) {
            stopManual();
            return;
        }
        super.onBackPressed();
    }

    // ------------------------------------------------------------------
    // 界面
    // ------------------------------------------------------------------

    private void buildUi() {
        container = new FrameLayout(this);
        container.setBackgroundColor(0xFF0B0F14);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(36);
        root.setPadding(pad, dp(28), pad, dp(24));

        TextView title = new TextView(this);
        title.setText("抖音TV 体检");
        title.setTextColor(0xFFE6EDF3);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 30);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        root.addView(title, lp(-1, -2));

        TextView sub = new TextView(this);
        sub.setText("先把路摸清，再决定要不要写播放器");
        sub.setTextColor(0xFF8B98A8);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        LinearLayout.LayoutParams subLp = lp(-1, -2);
        subLp.topMargin = dp(6);
        subLp.bottomMargin = dp(18);
        root.addView(sub, subLp);

        logScroll = new ScrollView(this);
        logScroll.setBackgroundColor(0xFF060A0F);
        logScroll.setPadding(dp(18), dp(14), dp(18), dp(14));
        LinearLayout.LayoutParams scrollLp = lp(-1, 0);
        scrollLp.weight = 1;
        root.addView(logScroll, scrollLp);

        logView = new TextView(this);
        logView.setTextColor(0xFF7EE787);
        logView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        logView.setTypeface(android.graphics.Typeface.MONOSPACE);
        logView.setLineSpacing(dp(4), 1f);
        logView.setTextIsSelectable(true);
        logScroll.addView(logView);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams barLp = lp(-1, dp(64));
        barLp.topMargin = dp(18);
        root.addView(bar, barLp);

        btnLogin = makeButton("① 登录抖音");
        btnProbe = makeButton("② 自动检测");
        btnManual = makeButton("③ 手动刷");
        bar.addView(btnLogin, btnLp());
        bar.addView(btnProbe, btnLp());
        bar.addView(btnManual, btnLp());

        btnLogin.setOnClickListener(v -> showLogin());
        btnProbe.setOnClickListener(v -> startProbe());
        btnManual.setOnClickListener(v -> startManual());
        btnProbe.requestFocus();

        container.addView(root, new FrameLayout.LayoutParams(-1, -1));

        // WebView 叠在最上面，默认隐藏
        try {
            webView = new WebView(this);
            WebSettings s = webView.getSettings();
            s.setJavaScriptEnabled(true);
            s.setDomStorageEnabled(true);
            s.setDatabaseEnabled(true);
            s.setUseWideViewPort(true);
            s.setLoadWithOverviewMode(true);
            s.setMediaPlaybackRequiresUserGesture(false);
            s.setJavaScriptCanOpenWindowsAutomatically(true);
            s.setCacheMode(WebSettings.LOAD_DEFAULT);
            s.setUserAgentString(DESKTOP_UA);
            if (Build.VERSION.SDK_INT >= 21) {
                s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
            }

            CookieManager cm = CookieManager.getInstance();
            cm.setAcceptCookie(true);
            if (Build.VERSION.SDK_INT >= 21) {
                cm.setAcceptThirdPartyCookies(webView, true);
            }

            webView.addJavascriptInterface(new Bridge(), "DYBridge");
            webView.setWebChromeClient(new WebChromeClient());
            webView.setWebViewClient(new Client());
            webView.setVisibility(View.GONE);
            container.addView(webView, new FrameLayout.LayoutParams(-1, -1));
            webViewOk = true;

            try {
                String ua = s.getUserAgentString();
                int i = ua.indexOf("Chrome/");
                if (i >= 0) webViewVersion = ua.substring(i + 7, Math.min(ua.length(), i + 12));
            } catch (Throwable ignored) {
            }
        } catch (Throwable t) {
            webViewOk = false;
            webViewVersion = "创建失败: " + t.getClass().getSimpleName();
        }

        setContentView(container);

        // 遥控器鼠标：网页里的登录按钮聚焦不到，只能自己画个指针去点
        pointer = new RemotePointer(this, container, () -> webView);
        if (RemotePad.isPhone(this)) {
            remotePad = new RemotePad(this, container);
            log("检测到手机：右下角「遥控」按钮可以模拟电视遥控器");
        }

        // 体检页也可能用来登录，输入能力同样要有
        inputPad = new InputPad(this, container, new InputPad.Sink() {
            @Override
            public void onCommit(String text) {
                typeIntoPage(text);
            }

            @Override
            public void onCancel() {
            }
        });

        pointer.setPanSink((dx, dy, rx, ry) -> {
            // 指针贴边还继续按 = 让网页整体滚一段
            if (webView == null) return;
            // 滚动快慢由 engine.js 的 50%/秒限速决定，这里只做 60ms 节流省调用
            long now = SystemClock.uptimeMillis();
            if (now - lastPanAt < 60) return;
            lastPanAt = now;

            webView.evaluateJavascript("window.__dytv_pan ? window.__dytv_pan("
                    + dx + "," + dy + "," + rx + "," + ry + ") : 'no-pan'", v -> {
                String r = unquote(v);
                // 触摸滑动会触发页面自己的手势（切 tab / 返回），已停用；
                // 滚不动的页面由 JS 做整页平移（pan:move）
                log("滚动 " + r.replace("pan:flat", "已完整显示")
                        .replace("pan:move", "整页平移"));
            });
        });
    }

    private Button makeButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19);
        b.setAllCaps(false);
        b.setFocusable(true);
        b.setFocusableInTouchMode(true);
        return b;
    }

    private LinearLayout.LayoutParams btnLp() {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, -1);
        p.weight = 1;
        p.rightMargin = dp(12);
        return p;
    }

    private LinearLayout.LayoutParams lp(int w, int h) {
        return new LinearLayout.LayoutParams(w, h);
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    // ------------------------------------------------------------------
    // 日志
    // ------------------------------------------------------------------

    private void log(String s) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post(() -> log(s));
            return;
        }
        logLines.add(s);
        while (logLines.size() > 260) logLines.remove(0);
        StringBuilder sb = new StringBuilder();
        for (String line : logLines) sb.append(line).append('\n');
        logView.setText(sb.toString());
        logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
    }

    private void logEmpty() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post(this::logEmpty);
            return;
        }
        logLines.add("");
        StringBuilder sb = new StringBuilder();
        for (String line : logLines) sb.append(line).append('\n');
        logView.setText(sb.toString());
    }

    // ------------------------------------------------------------------
    // 环境自检
    // ------------------------------------------------------------------

    private void checkEnv() {
        log("抖音TV 体检 v" + BuildConfig.VERSION_NAME + "  ·  " + now());
        log("");
        log("设备      " + Build.MANUFACTURER + " " + Build.MODEL);
        log("Android   " + Build.VERSION.RELEASE + "  (API " + Build.VERSION.SDK_INT + ")");
        try {
            log("CPU ABI   " + Build.SUPPORTED_ABIS[0]);
        } catch (Throwable ignored) {
        }
        log("WebView   " + (webViewOk ? "正常，Chromium " + webViewVersion : "❌ " + webViewVersion));

        try {
            ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
            ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            log("内存      总 " + (mi.totalMem >> 20) + " MB / 可用 " + (mi.availMem >> 20) + " MB");
        } catch (Throwable ignored) {
        }

        boolean logged = isLoggedIn();
        log("登录态    " + (logged ? "✅ 已登录" : "— 未登录（先点「① 登录抖音」）"));
        log("");
        log("用法：① 登录 → 扫码 → 按返回");
        log("     ② 自动检测（约 40 秒）");
        log("     ③ 手动刷（页面自己滑，滑完按返回）");
        log("──────────────────────────────");
    }

    private boolean isLoggedIn() {
        try {
            String c = CookieManager.getInstance().getCookie("https://www.douyin.com");
            if (c == null) return false;
            return c.contains("sessionid") || c.contains("sid_tt") || c.contains("passport_csrf_token");
        } catch (Throwable t) {
            return false;
        }
    }

    // ------------------------------------------------------------------
    // 登录
    // ------------------------------------------------------------------

    private void showLogin() {
        if (!webViewOk) {
            log("❌ WebView 不可用，没法登录");
            return;
        }
        log("");
        log("打开抖音页面，用手机抖音 App 扫码登录");
        log("遥控器点不动网页 → 按任意方向键，屏幕上会出现一个白色指针，");
        log("                                  方向键移过去，OK 点一下");
        webView.setTag("inline");
        webView.setTranslationX(0);
        webView.setTranslationY(0);
        webView.setVisibility(View.VISIBLE);
        webView.bringToFront();
        if (remotePad != null) remotePad.bringToFront();
        webView.loadUrl(HOME);
        btnProbe.requestFocus();

        // 桌面版页面在电视上常常比屏幕宽，先把页面缩到屏幕内
        main.postDelayed(this::fitPage, 3000);
        main.postDelayed(this::fitPage, 6000);

        // 页面加载完后，反复尝试替用户点开登录入口，直到二维码出现
        loginTry = 0;
        main.postDelayed(this::autoOpenLogin, 4000);
    }

    /** 点完之后看指针底下是不是输入框，是就弹面板 */
    private void maybeInputUnderPointer() {
        if (webView == null || inputPad == null || inputPad.isOpen()) return;
        webView.evaluateJavascript("window.__dytv_focusInput ? window.__dytv_focusInput("
                + pointer.ratioX() + "," + pointer.ratioY() + ") : 'no-engine'", v -> {
            if ("hit".equals(unquote(v))) inputPad.open("");
        });
    }

    /** 打开输入面板：先让页面聚焦输入框，再弹 */
    private void openInputPad() {
        if (webView == null || inputPad == null || inputPad.isOpen()) return;
        webView.evaluateJavascript("window.__dytv_focusInput ? window.__dytv_focusInput("
                + pointer.ratioX() + "," + pointer.ratioY() + ") : 'no-engine'", v -> {
            String r = unquote(v);
            if ("no-input".equals(r)) {
                log("页面上没找到可输入的框");
                return;
            }
            inputPad.open("");
        });
    }

    /** 把面板里输入的文字写回网页 */
    private void typeIntoPage(String text) {
        if (webView == null || text == null || text.isEmpty()) return;
        String lit = text.replace("\\", "\\\\").replace("\"", "\\\"");
        webView.evaluateJavascript("window.__dytv_type ? window.__dytv_type(\"" + lit + "\") : 'no-engine'",
                v -> log("填入 " + text + " → " + unquote(v)));
    }

    /** 把页面等比缩到屏幕宽，缩完把结果写进日志 */
    private void fitPage() {
        if (webView == null) return;
        try {
            webView.evaluateJavascript("window.__dytv_fit ? window.__dytv_fit() : 'no-fit'",
                    v -> log("页面适配：" + unquote(v)));
        } catch (Throwable ignored) {
        }
    }

    /** 替用户点登录入口；点不动就再点，把每一步的结果写进日志 */
    private void autoOpenLogin() {
        if (webView == null || !"inline".equals(webView.getTag())) return;
        if (++loginTry > 8) return;

        try {
            webView.evaluateJavascript(
                    "window.__dytv_loginScan ? window.__dytv_loginScan() : 'no-hook'",
                    v -> {
                        String r = unquote(v);
                        if (r.startsWith("qr")) {
                            log("✅ 二维码已出现，用手机抖音扫它");
                            return;
                        }
                        if (r.startsWith("clicked")) {
                            log("已替你点开登录入口 " + r.substring(8));
                        } else if ("modal".equals(r)) {
                            log("登录弹窗已打开，看屏幕上的二维码");
                        } else if ("none".equals(r)) {
                            log("⚠ 没找到登录入口 → 按方向键调出指针，移到右上角点「登录」");
                        } else {
                            log("自动登录：" + r);
                        }
                        main.postDelayed(this::autoOpenLogin, 2500);
                    });
        } catch (Throwable t) {
            log("自动登录失败: " + t);
        }
    }

    private void hideWeb() {
        if (webView == null) return;
        if (pointer != null) pointer.hide();
        if (remotePad != null) remotePad.bringToFront();
        log("登录态: " + (isLoggedIn() ? "✅ 已登录" : "— 仍未登录"));
        webView.setTag(null);
        webView.setVisibility(View.GONE);
        webView.setTranslationX(0);
        btnProbe.requestFocus();
    }

    // ------------------------------------------------------------------
    // 检测
    // ------------------------------------------------------------------

    private void startProbe() {
        if (!webViewOk) {
            log("❌ WebView 不可用，检测无法进行");
            return;
        }
        if (probing) {
            log("正在检测中，等它跑完");
            return;
        }
        probing = true;
        resetForRun();
        log("=== 自动检测 " + now() + " ===");
        log("登录态: " + (isLoggedIn() ? "✅ 已登录" : "⚠ 未登录，推荐流可能只给几条"));
        log("流程：加载首页 → 切「推荐」→ 滚动 6 次");

        // 移出屏幕外，但保持可见——完全不可见的 WebView 可能被系统暂停渲染
        webView.setTag(null);
        webView.setVisibility(View.VISIBLE);
        webView.setTranslationX(-30000);
        webView.setTranslationY(0);
        webView.loadUrl(HOME);

        main.postDelayed(summarizeTask, 42000);
    }

    /**
     * 手动刷：把页面显示出来，用户自己滑。
     * 这是最可靠的一条路——人手的触摸事件，抖音一定认。
     */
    private void startManual() {
        if (!webViewOk) {
            log("❌ WebView 不可用");
            return;
        }
        if (probing) {
            log("正在检测中，等它跑完");
            return;
        }
        probing = true;
        resetForRun();
        log("=== 手动模式 " + now() + " ===");
        log("登录态: " + (isLoggedIn() ? "✅ 已登录" : "⚠ 未登录"));

        webView.setTag("manual");
        webView.setTranslationX(0);
        webView.setTranslationY(0);
        webView.setVisibility(View.VISIBLE);
        webView.bringToFront();
        webView.loadUrl(HOME);

        main.postDelayed(() -> {
            if (webView != null && "manual".equals(webView.getTag())) {
                try {
                    webView.evaluateJavascript(
                            "(function(){try{return window.__dytv_clickTab?window.__dytv_clickTab('推荐'):'no-hook'}catch(e){return 'err'}})()",
                            v -> log("自动切「推荐」: " + v));
                } catch (Throwable ignored) {
                }
            }
        }, 8000);
    }

    private void stopManual() {
        log("手动模式结束，汇总中…");
        try {
            webView.setTag(null);
            webView.setVisibility(View.GONE);
            webView.setTranslationX(0);
            webView.loadUrl("about:blank");
        } catch (Throwable ignored) {
        }
        summarize();
    }

    private void resetForRun() {
        hits.clear();
        items.clear();
        seenIds.clear();
        logLines.clear();
        main.removeCallbacks(summarizeTask);
    }

    private void inject() {
        if (webView == null) return;
        try {
            String js = readAsset("probe.js");
            webView.evaluateJavascript(js, null);
        } catch (Throwable t) {
            log("注入脚本失败: " + t);
        }
    }

    private String readAsset(String name) {
        try (InputStream in = getAssets().open(name);
             BufferedReader r = new BufferedReader(new InputStreamReader(in, "UTF-8"))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line).append('\n');
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    // ------------------------------------------------------------------
    // 结果汇总
    // ------------------------------------------------------------------

    private void summarize() {
        probing = false;
        try {
            webView.setTranslationX(-30000);
            // 检测完就彻底停掉，别让它在后台继续跑
            webView.loadUrl("about:blank");
            webView.setVisibility(View.GONE);
        } catch (Throwable ignored) {
        }

        log("");
        log("──────── 检测结果 ────────");

        int feedCount = 0;
        for (Hit h : hits) if (isFeedUrl(h.url)) feedCount++;
        log("接口响应   " + hits.size() + " 个，其中 feed 类 " + feedCount + " 个");

        int listed = 0;
        for (Hit h : hits) {
            if (isFeedUrl(h.url)) {
                log("  ★ " + h.status + "  " + (h.len >> 10) + " KB  " + path(h.url));
                listed++;
            }
        }
        java.util.List<Hit> big = new java.util.ArrayList<>(hits);
        big.sort((a, b) -> Integer.compare(b.len, a.len));
        for (int i = 0; i < Math.min(5, big.size()); i++) {
            Hit h = big.get(i);
            if (isFeedUrl(h.url)) continue;
            log("  · " + h.status + "  " + (h.len >> 10) + " KB  " + path(h.url));
            listed++;
        }
        if (hits.size() > listed) log("  …还有 " + (hits.size() - listed) + " 个未列出");

        log("去重后视频 " + items.size() + " 条");
        log("");

        if (items.isEmpty()) {
            log("❌ 一条都没拿到。可能原因：");
            log("   · 未登录（推荐流要求登录）");
            log("   · 页面停在精选页，没切到推荐");
            log("   · 这台设备的网络访问不了抖音");
            log("");
            log("把这张截图发我，我按上面的记录判断。");
            return;
        }

        int shown = 0;
        int noPlay = 0;
        for (Item it : items.values()) {
            if (shown >= 6) break;
            shown++;
            if (it.playHost == null) noPlay++;
            log((shown) + ". @" + it.author);
            log("   " + clip(it.desc, 26));
            log("   播放 " + (it.playHost == null ? "✘ 无地址" : "✔ " + it.playHost));
            if (it.durationMs > 0) log("   时长 " + (it.durationMs / 1000f) + "s");
        }
        if (items.size() > shown) log("… 还有 " + (items.size() - shown) + " 条");

        log("");
        if (items.size() >= 10) {
            log("✅ 结论：拿到 " + items.size() + " 条");
            if (feedCount > 0) {
                log("   ★ 命中了 feed 推荐接口，就是推荐流了");
            } else {
                log("   ⚠ 没命中 feed 接口，数据来自别处（多半是收藏/精选直出）");
            }
            log("   这条路能走，我开始写播放器。");
        } else {
            log("⚠ 结论：只能拿到 " + items.size() + " 条");
            log("   可能未登录，或需要多刷几个才会补数据。");
        }
        if (noPlay > 0) log("   注意：前几条里有 " + noPlay + " 条没有播放地址");
        log("");
        log("把这张截图发我。");
    }

    // ------------------------------------------------------------------
    // 数据
    // ------------------------------------------------------------------

    private static class Hit {
        final int seq;
        final String url;
        final int status;
        final int len;

        Hit(int seq, String url, int status, int len) {
            this.seq = seq;
            this.url = url;
            this.status = status;
            this.len = len;
        }
    }

    private static class Item {
        final String id;
        String desc = "";
        String author = "?";
        String playHost;
        long durationMs;
        String apiPath = "";

        Item(String id) {
            this.id = id;
        }
    }

    private static boolean isFeedUrl(String u) {
        if (u == null) return false;
        return u.contains("/feed/") || u.contains("tab/feed") || u.contains("module/feed")
                || u.contains("channel/feed") || u.contains("recommend");
    }

    private static String path(String url) {
        try {
            String u = url;
            int q = u.indexOf('?');
            if (q > 0) u = u.substring(0, q);
            int h = u.indexOf("://");
            if (h > 0) {
                int slash = u.indexOf('/', h + 3);
                if (slash > 0) u = u.substring(slash);
            }
            return u.length() > 60 ? u.substring(0, 60) + "…" : u;
        } catch (Throwable t) {
            return url;
        }
    }

    private static String host(String url) {
        try {
            int h = url.indexOf("://");
            if (h < 0) return null;
            int slash = url.indexOf('/', h + 3);
            return slash > 0 ? url.substring(h + 3, slash) : url.substring(h + 3);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String clip(String s, int n) {
        if (s == null) return "";
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > n ? s.substring(0, n) + "…" : s;
    }

    private static String now() {
        java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US);
        return f.format(new java.util.Date());
    }

    /** evaluateJavascript 回调是 JSON 编码的，去掉外层引号和常见转义 */
    private static String unquote(String v) {
        if (v == null || v.isEmpty() || "null".equals(v)) return "";
        if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) {
            v = v.substring(1, v.length() - 1);
            v = v.replace("\\\"", "\"").replace("\\n", " ").replace("\\\\", "\\");
        }
        return v;
    }

    /** 从一段响应体里抠出 aweme 列表 */
    private void parseBody(String body) {
        JSONArray list = null;
        try {
            JSONObject root = new JSONObject(body);
            list = root.optJSONArray("aweme_list");
            if (list == null && root.optJSONObject("data") != null) {
                list = root.optJSONObject("data").optJSONArray("aweme_list");
            }
            if (list == null && root.optJSONArray("data") != null) {
                list = root.optJSONArray("data");
            }
        } catch (Throwable t) {
            return;
        }
        if (list == null) return;

        synchronized (items) {
            for (int i = 0; i < list.length(); i++) {
                JSONObject a = list.optJSONObject(i);
                if (a == null) continue;
                String id = a.optString("aweme_id", "");
                if (id.isEmpty() || seenIds.contains(id)) continue;

                Item it = new Item(id);
                it.desc = a.optString("desc", "");
                JSONObject au = a.optJSONObject("author");
                if (au != null) it.author = au.optString("nickname", "?");

                JSONObject v = a.optJSONObject("video");
                if (v != null) {
                    it.durationMs = v.optLong("duration", 0);
                    JSONObject pa = v.optJSONObject("play_addr");
                    if (pa == null) pa = v.optJSONObject("play_addr_h264");
                    if (pa != null) {
                        JSONArray urls = pa.optJSONArray("url_list");
                        if (urls != null && urls.length() > 0) {
                            it.playHost = host(urls.optString(0, ""));
                        }
                    }
                }
                seenIds.add(id);
                items.put(id, it);
            }
        }
    }

    // ------------------------------------------------------------------
    // WebView 回调
    // ------------------------------------------------------------------

    private class Client extends WebViewClient {
        @Override
        public void onPageStarted(WebView view, String url, Bitmap favicon) {
            log("加载开始  " + path(url));
            view.postDelayed(MainActivity.this::inject, 150);
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            log("加载完成  " + path(url));
            inject();
            if (url != null && url.startsWith("about:")) return;
            if (!probing) return;

            // 第一波：首屏直出数据 + DOM 情报（不依赖任何请求）
            view.postDelayed(() -> {
                view.evaluateJavascript(
                        "(function(){try{return window.__dytv_readRender?window.__dytv_readRender():'no-hook'}catch(e){return 'err'}})()",
                        v -> log("RENDER_DATA: " + unquote(v)));
                view.evaluateJavascript(
                        "(function(){try{return window.__dytv_intel?window.__dytv_intel():'no-hook'}catch(e){return 'err'}})()",
                        v -> log("页面情报: " + unquote(v)));
            }, 1200);

            // 第二波：切「推荐」tab（精选页不发 feed，切过去才有）
            view.postDelayed(() -> view.evaluateJavascript(
                    "(function(){try{return window.__dytv_clickTab?window.__dytv_clickTab('推荐'):'no-hook'}catch(e){return 'err'}})()",
                    v -> log("切「推荐」: " + unquote(v))), 3000);

            // 第三波：滚动逼它加载更多
            view.postDelayed(() -> view.evaluateJavascript(
                    "window.__dytv_scroll?window.__dytv_scroll(6):'no-hook'", null), 9000);
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, String url) {
            return false;
        }
    }

    private class Bridge {
        @JavascriptInterface
        public void log(String msg) {
            MainActivity.this.log("[JS] " + msg);
        }

        @JavascriptInterface
        public void onHit(int seq, String url, int status, int len, String body) {
            Hit h = new Hit(seq, url, status, len);
            synchronized (hits) {
                hits.add(h);
            }
            parseBody(body);
            int total;
            synchronized (items) {
                total = items.size();
            }
            main.post(() -> log("命中 #" + seq + "  " + status + "  " + (len >> 10) + " KB  "
                    + path(url) + "  → 累计 " + total + " 条"));
        }
    }
}
