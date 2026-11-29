package com.dyintv.probe;

import android.app.Activity;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 取数引擎：一个隐藏的 WebView，寄生在 douyin.com 里，
 * 旁听页面自己发出的 /aweme/v1/web/tab/feed/ 响应，解析成 Item 入队。
 *
 * 为什么不在原生层直接请求：a_bogus 签名依赖完整的浏览器环境（时间戳、UA、
 * canvas/audio 指纹），算出来的结果和真浏览器不一致就会被判爬虫。让页面
 * 自己发请求，签名、cookie、风控全由它处理，抖音改算法我们一行不用动。
 */
public class FeedEngine {

    public interface Listener {
        void onLog(String msg);

        /** 队列变化：total 总数，added 本次新增 */
        void onData(int total, int added);

        /** 需要登录（页面里没找到 sessionid） */
        void onNeedLogin();

        /** 首批数据够了，可以开始播 */
        void onReady();

        /** 点赞/收藏的结果：ok=false 时 msg 里是失败原因 */
        void onAction(String kind, String awemeId, boolean ok, String msg);
    }

    private static final String HOME = "https://www.douyin.com/";

    // 桌面 UA：抖音 web 的推荐流在桌面 UA 下才给完整数据
    static final String DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    private final Activity host;
    private final Handler main = new Handler(Looper.getMainLooper());

    private WebView webView;
    private Listener listener;

    private final List<Item> items = new ArrayList<>();
    private final Set<String> seen = new HashSet<>();

    /** 跨启动的已推记录：命中就丢掉，不再进队列 */
    private WatchHistory history;

    private boolean started = false;
    private boolean loginShown = false;
    private int feedResponses = 0;
    private long lastInjectAt = 0;

    /** 连续几批全是"看过的"，到上限就别再滚了，省得页面空转 */
    private int emptyRounds = 0;
    private long lastRefillAt = 0;
    /**
     * 兜底开关：滚了 12 轮还是一条新的都没有（说明这个账号的推荐池真刷干了），
     * 这时放开重复限制——宁可重播几条旧的，也不能让用户对着黑屏。
     */
    private boolean allowRepeat = false;

    public FeedEngine(Activity host) {
        this.host = host;
    }

    public void setListener(Listener l) {
        this.listener = l;
    }

    public void setHistory(WatchHistory h) {
        this.history = h;
    }

    public WebView webView() {
        return webView;
    }

    // ------------------------------------------------------------------
    // 生命周期
    // ------------------------------------------------------------------

    /**
     * 创建隐藏 WebView 并开始加载。必须挂在视图树上，否则渲染和定时器会被节流。
     * 由调用方提供一个 FrameLayout 作为宿主容器。
     */
    public void start(ViewGroup container) {
        if (started) return;
        started = true;

        // 用 Activity 作 context：WebView 内部要 inflate 布局，application context
        // 没有 theme，某些设备上会直接抛 InflateException
        webView = new WebView(host);
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        // 页面里的视频不该因为"用户没点过"而被拦——那会导致页面逻辑异常
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setUserAgentString(DESKTOP_UA);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        // 允许混合内容，抖音部分 CDN 仍走 http 跳转
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);

        webView.addJavascriptInterface(new Bridge(), "DYBridge");
        webView.setWebViewClient(new Client());

        // 铺满但移出可视区：可见状态能保证 JS 定时器不被降频，同时用户看不到
        container.addView(webView, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        webView.setTranslationX(-30000);

        webView.loadUrl(HOME);
        log("开始加载首页");
    }

    public void load(String url) {
        if (webView != null) webView.loadUrl(url);
    }

    /**
     * 登录页专用重载。不能用 resumeAfterLogin()：那个会把 WebView 挪回屏幕外，
     * 而登录时它是给用户看的。这里只重新走一遍首页，注入由 onPageStarted 负责。
     */
    public void reloadLogin() {
        if (webView == null) return;
        lastInjectAt = 0;
        loginShown = true;          // 重载后别再次回调 onNeedLogin 把状态机打乱
        webView.loadUrl(HOME);
    }

    /** 登录完回到取数状态 */
    public void resumeAfterLogin() {
        loginShown = false;
        if (webView != null) {
            webView.setTranslationX(-30000);
            webView.loadUrl(HOME);
        }
    }

    public boolean isLoggedIn() {
        try {
            String c = CookieManager.getInstance().getCookie(HOME);
            return c != null && c.contains("sessionid=");
        } catch (Throwable t) {
            return false;
        }
    }

    /** 让页面自己再滚几次，触发下一批 feed */
    public void requestMore(int times) {
        if (webView == null) return;
        final String js = "window.__dytv_more ? window.__dytv_more(" + times + ") : 'no-engine'";
        main.post(() -> {
            try {
                webView.evaluateJavascript(js, null);
            } catch (Throwable t) {
                log("补货调用失败: " + t);
            }
        });
    }

    /**
     * 点赞 / 收藏。发给页面里的脚本，由它带着页面自己的 cookie 和来源去请求，
     * 结果通过 Bridge.onAction 异步回来。
     */
    public void act(String kind, String awemeId, boolean on) {
        if (webView == null || awemeId == null || awemeId.isEmpty()) {
            if (listener != null) listener.onAction(kind, awemeId, false, "没有视频 id");
            return;
        }
        final String js = "window.__dytv_action ? window.__dytv_action('" + kind + "','"
                + awemeId + "'," + (on ? "true" : "false") + ") : 'no-engine'";
        main.post(() -> {
            try {
                webView.evaluateJavascript(js, null);
            } catch (Throwable t) {
                if (listener != null) listener.onAction(kind, awemeId, false, "调用失败 " + t);
            }
        });
    }

    // ------------------------------------------------------------------
    // 队列
    // ------------------------------------------------------------------

    public synchronized int size() {
        return items.size();
    }

    public synchronized Item get(int i) {
        if (i < 0 || i >= items.size()) return null;
        return items.get(i);
    }

    public synchronized List<Item> snapshot() {
        return new ArrayList<>(items);
    }

    // ------------------------------------------------------------------
    // WebView 回调
    // ------------------------------------------------------------------

    private class Client extends WebViewClient {

        @Override
        public void onPageStarted(WebView view, String url, Bitmap favicon) {
            lastInjectAt = 0;
            // 页面一开就注入，赶在它的首个 feed 请求之前挂上钩子
            view.postDelayed(FeedEngine.this::inject, 120);
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            inject();
            log("页面就绪 " + shortPath(url));

            if (!isLoggedIn()) {
                if (!loginShown && listener != null) {
                    loginShown = true;
                    main.post(() -> listener.onNeedLogin());
                }
                return;
            }

            // 先切到推荐 tab，再让它自己滚几轮攒库存
            view.postDelayed(() -> {
                if (webView == null) return;
                webView.evaluateJavascript(
                        "window.__dytv_clickTab ? window.__dytv_clickTab('推荐') : 'no-engine'", null);
            }, 1200);

            view.postDelayed(() -> requestMore(5), 3000);
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
            return false;
        }
    }

    private void inject() {
        if (webView == null) return;
        long now = System.currentTimeMillis();
        if (now - lastInjectAt < 1500) return;
        lastInjectAt = now;
        try {
            String js = readAsset("engine.js");
            webView.evaluateJavascript(js, null);
        } catch (Throwable t) {
            log("注入失败: " + t);
        }
    }

    private String readAsset(String name) {
        try (InputStream in = host.getAssets().open(name)) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            return bo.toString("UTF-8");
        } catch (Throwable t) {
            return "";
        }
    }

    private class Bridge {

        @JavascriptInterface
        public void log(String msg) {
            main.post(() -> FeedEngine.this.log(msg));
        }

        @JavascriptInterface
        public void onAction(String kind, String awemeId, boolean ok, String msg) {
            main.post(() -> {
                log((ok ? "✔ " : "✘ ") + ("digg".equals(kind) ? "点赞" : "收藏")
                        + " " + awemeId + (msg == null || msg.isEmpty() ? "" : "  " + msg));
                if (listener != null) listener.onAction(kind, awemeId, ok, msg);
            });
        }

        @JavascriptInterface
        public void onHit(int seq, String url, int status, int len, String body) {            if (body == null || body.length() < 40) return;
            final int added = parse(body);
            final boolean isFeed = isFeedUrl(url);
            final int total;
            synchronized (FeedEngine.this) {
                total = items.size();
            }
            main.post(() -> {
                if (isFeed) feedResponses++;

                if (added <= 0) {
                    // 这一批要么不是 feed，要么全是以前推过的。
                    // 是 feed 就继续让页面往下滚——停在原地永远等不到新内容。
                    if (isFeed) keepRolling();
                    return;
                }

                emptyRounds = 0;
                log("+" + added + " 条（共 " + total + "）" + (isFeed ? " ★推荐" : ""));
                if (listener != null) listener.onData(total, added);

                // 只补到一两条说明库里剩的大多看过，顺手再要一批，别等用户按到队尾
                if (isFeed && added < 2 && total < 6) keepRolling();

                // 去重之后首批可能只剩两三条，别为了凑数硬等
                if (total >= 3 && listener != null) listener.onReady();
            });
        }
    }

    /**
     * 一批全是看过的：再滚一次。
     *
     * 抖音每批只给 4~6 条，去掉重复后经常是 0，必须在原地继续滚，
     * 否则队列会一直空着。但要限流——2.5 秒内不重复触发，连续 12 轮
     * 还没有新内容就停手（这时多半是这一轮推荐池真的刷干了）。
     */
    private void keepRolling() {
        long now = System.currentTimeMillis();
        if (now - lastRefillAt < 2500) return;

        if (emptyRounds < 12) {
            emptyRounds++;
            lastRefillAt = now;
            log("这批都看过了，继续往下滚（" + emptyRounds + "/12）");
            requestMore(2);
            return;
        }

        // 滚了 12 轮还是一条新的都没有：推荐池真刷干了。
        // 队列空着的话宁可重播几条旧的，也不能让用户对着黑屏。
        if (!allowRepeat && items.isEmpty()) {
            allowRepeat = true;
            emptyRounds = 0;
            lastRefillAt = now;
            log("队列空的 → 放开重复限制，先给几条旧内容垫着");
            requestMore(2);
            return;
        }
        log("连续 12 批都是看过的，先停一下");
    }

    // ------------------------------------------------------------------
    // 解析：aweme JSON -> Item
    // ------------------------------------------------------------------

    private int parse(String body) {
        List<Item> parsed = FeedParser.parse(body);
        if (parsed.isEmpty()) return 0;

        int added = 0;
        int old = 0;
        synchronized (this) {
            for (Item it : parsed) {
                if (seen.contains(it.id)) continue;     // 本次运行内重复

                // 顺序很重要：先按历史记录挡掉，但不写进 seen——
                // 否则后面放开 allowRepeat 时，这些 id 已经被 seen 占住，
                // 永远也进不来了。
                if (!allowRepeat && history != null && history.contains(it.id)) {
                    old++;
                    continue;
                }

                seen.add(it.id);
                items.add(it);
                added++;
            }
        }
        if (old > 0) log("跳过 " + old + " 条看过的");
        return added;
    }

    // ------------------------------------------------------------------

    static boolean isFeedUrl(String u) {
        if (u == null) return false;
        return u.contains("tab/feed") || u.contains("/feed/") || u.contains("module/feed")
                || u.contains("channel/feed") || u.contains("recommend");
    }

    private static String shortPath(String url) {
        try {
            int h = url.indexOf("://");
            int slash = url.indexOf('/', h + 3);
            return slash > 0 ? url.substring(slash) : "/";
        } catch (Throwable t) {
            return url;
        }
    }

    private void log(String m) {
        if (listener != null) listener.onLog(m);
    }

    public void destroy() {
        started = false;
        if (webView != null) {
            try {
                webView.loadUrl("about:blank");
                webView.destroy();
            } catch (Throwable ignored) {
            }
            webView = null;
        }
    }
}
