package com.dyintv.probe;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.ui.AspectRatioFrameLayout;
import androidx.media3.ui.PlayerView;

import java.util.HashMap;
import java.util.Map;

/**
 * 播放器主界面。
 *
 * 屏幕上只有原生控件：一个 PlayerView + 两个 TextView。取数用的 WebView
 * 被挪到屏幕外（translationX = -30000），用户一个像素都看不到。
 *
 * 双 ExoPlayer 实例交替：正在播 A 的时候，B 已经把下一条 prepare 好了，
 * 按下键直接切，省掉 300ms 左右的起播等待。
 */
public class PlayerActivity extends Activity implements FeedEngine.Listener {

    private static final String[] PANEL_LABELS = {"点赞", "收藏", "体检页", "清空推荐记录"};

    private FrameLayout root;
    private PlayerView playerView;
    private FrameLayout webHolder;
    private FrameLayout overlay;    // 文字层，登录时会被压到 WebView 下面，出来要 bringToFront
    private TextView titleView;     // 作者 + 描述
    private TextView metaView;      // 进度 / 队列
    private TextView hintView;      // 状态提示（"加载中…" 之类）
    private PlaybackBar bar;        // 视频进度条
    private TextView timeView;      // 0:12 / 1:23
    private RemotePointer pointer;  // 登录页的遥控器鼠标
    private RemotePad pad;          // 手机上的虚拟遥控器（电视不建）
    private InputPad inputPad;      // 登录时输手机号 / 验证码
    private long lastPanAt = 0;     // 贴边滚动节流：按住连发时别滚太猛
    private boolean okDown = false;         // OK 按下但还没抬手（用来区分长按）
    private boolean okLongFired = false;    // 这一轮 OK 已经被判成长按，抬手时不要再点

    // 操作面板（点赞 / 收藏 / 体检 / 清空推荐记录）
    private FrameLayout panel;
    private TextView[] panelItems;
    private TextView panelTip;
    private int panelIndex = 0;
    private boolean panelOpen = false;
    /** 本次运行里对每条做过什么，切回来时还能显示对勾 */
    private final Map<String, Boolean> likeState = new HashMap<>();
    private final Map<String, Boolean> collectState = new HashMap<>();

    private FeedEngine engine;
    private final Handler main = new Handler(Looper.getMainLooper());

    private final ExoPlayer[] pool = new ExoPlayer[2];
    private int active = 0;         // 当前在播的实例下标
    private int prepareIndex = -1;  // 备用实例里装的是哪一条
    private int cursor = -1;        // 当前播放的队列下标

    private boolean autoStarted = false;
    private boolean loginMode = false;
    private int loginTry = 0;       // 自动点登录入口试了几次
    private boolean loginReloaded = false;  // 登录页已经自动重载过一次（只重载一次）
    private boolean paused = false;
    /** 按到队尾在等数据：新数据一到就自动续上，不用用户再按一次 */
    private boolean waitingForData = false;
    private int errorStreak = 0;
    /** 记住哪个镜像域名在这条宽带上能通，避免每条视频都先撞一次墙 */
    private MirrorMemory mirrors;
    /** 跨启动记住推过哪些视频，重开不再推同一批 */
    private WatchHistory history;
    /** 上一条已经加过分的 url，防止 STATE_READY 重复回调把分数刷高 */
    private String lastScoredUrl = "";

    // 手势状态
    private float downX = 0f;
    private float downY = 0f;
    private long downAt = 0L;
    private boolean swipeDone = false;

    // 拖动进度条
    private boolean seeking = false;            // 手指正按在进度条上
    private boolean seekWasPlaying = false;     // 松手后要不要接着播
    private boolean longSeeking = false;        // 遥控器左右键被长按，up 时不要再切视频
    /**
     * 松手后 seek 还没落地：这段时间继续显示拖动到的位置。
     * 否则 tick 会拿"旧播放位置"把进度条拽回去闪一下，看起来像拖失败了。
     */
    private long seekTarget = -1;
    private long seekHoldUntil = 0;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        hideSystemUi();

        mirrors = new MirrorMemory(this);
        history = new WatchHistory(this);

        buildUi();
        buildPlayers();

        engine = new FeedEngine(this);
        engine.setListener(this);
        engine.setHistory(history);
        engine.start(webHolder);

        hint("正在准备…");

        // 兜底：正常情况攒够 5 条就会自动开播。如果网络慢或抖音给得少，
        // 只要有数据就先播起来，别让用户对着"正在准备"干等。
        main.postDelayed(() -> {
            if (!autoStarted && !loginMode && engine.size() > 0) {
                autoStarted = true;
                hintHide();
                playIndex(0);
            }
        }, 20000);

        main.post(tick);
    }

    /** 进度条刷新：250ms 一次，够顺滑又不折腾 GPU */
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            updateProgress();
            main.postDelayed(this, 250);
        }
    };

    private void updateProgress() {
        if (bar == null) return;
        // 手正按在进度条上：这 250ms 一次的刷新会把拖动位置拽回播放位置，
        // 看起来就是"拖不动"，所以拖动期间由触摸逻辑独占这个显示。
        if (seeking) return;

        ExoPlayer p = pool[active];
        if (p == null) return;

        long dur = p.getDuration();
        if (dur <= 0) {         // C.TIME_UNSET：还没解析出时长
            return;
        }

        // 刚松手、seek 还在路上：保持拖动到的位置，别让进度条倒回去
        if (seekTarget >= 0) {
            boolean landed = Math.abs(p.getCurrentPosition() - seekTarget) < 1200;
            if (landed || SystemClock.uptimeMillis() > seekHoldUntil) {
                seekTarget = -1;
            } else {
                return;
            }
        }

        long pos = Math.max(0, p.getCurrentPosition());
        long buf = Math.max(pos, p.getBufferedPosition());

        bar.setProgress(pos / (float) dur, buf / (float) dur);
        timeView.setText(fmt(pos) + " / " + fmt(dur));
    }

    // ------------------------------------------------------------------
    // 进度条拖动
    // ------------------------------------------------------------------

    /**
     * 手指按在进度条上：只改画面，不真的 seek。
     *
     * 拖动过程中每帧都 seekTo 会让 ExoPlayer 反复重开解码器，85 寸上直接
     * 卡成幻灯片。这里改成"松手才跳"：中间只更新进度条和时间，一次 seek。
     */
    private boolean onBarTouch(View v, MotionEvent ev) {
        if (loginMode) return false;

        ExoPlayer p = pool[active];
        if (p == null) return true;

        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                seeking = true;
                seekWasPlaying = p.isPlaying();
                // 先按暂停：画面跟着走反而不如定格，用户只关心拖到哪一秒
                if (seekWasPlaying) p.pause();
                previewSeek(p, ev.getX());
                return true;

            case MotionEvent.ACTION_MOVE:
                if (!seeking) return true;
                previewSeek(p, ev.getX());
                return true;

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                if (!seeking) return true;
                seeking = false;

                long dur = p.getDuration();
                if (dur > 0) {
                    float ratio = bar.ratioAt(ev.getX());
                    // 别停在最后一帧上，差几毫秒到结尾会立刻 LOOP 回开头
                    long target = Math.min((long) (dur * ratio), Math.max(0, dur - 300));
                    p.seekTo(target);
                    // 记下目标：tick 在它落地前继续显示它，避免闪回旧位置
                    seekTarget = target;
                    seekHoldUntil = SystemClock.uptimeMillis() + 1500;
                    timeView.setText(fmt(target) + " / " + fmt(dur));
                }

                bar.setDragging(false);
                if (seekWasPlaying && !paused) p.setPlayWhenReady(true);
                return true;
            }

            default:
                return true;
        }
    }

    /** 拖动中只改画面，不 seek：每帧 seek 会让解码器反复重开 */
    private void previewSeek(ExoPlayer p, float x) {
        long dur = p.getDuration();
        if (dur <= 0) return;       // 时长还没解析出来，先只收着事件

        float ratio = bar.ratioAt(x);
        bar.setDragging(true);
        // 已缓冲那段保持真实值：拖到还没缓冲的地方时，用户能看出"这一段还得等"
        bar.setProgress(ratio, Math.min(1f, p.getBufferedPosition() / (float) dur));
        timeView.setText(fmt((long) (dur * ratio)) + " / " + fmt(dur));
    }

    /** 遥控器上长按左右键：一次 10 秒，按住不放每 5 秒再挪一次 */
    private void seekBy(long deltaMs) {
        ExoPlayer p = pool[active];
        if (p == null) return;
        long dur = p.getDuration();
        if (dur <= 0) return;

        long target = Math.max(0, Math.min(dur - 300, p.getCurrentPosition() + deltaMs));
        p.seekTo(target);
        seekTarget = target;
        seekHoldUntil = SystemClock.uptimeMillis() + 1500;

        bar.setDragging(true);
        bar.setProgress(target / (float) dur,
                Math.min(1f, p.getBufferedPosition() / (float) dur));
        timeView.setText(fmt(target) + " / " + fmt(dur));
        hint(deltaMs > 0 ? "快进 10 秒" : "快退 10 秒");

        // 手指/遥控停下来 900ms 后收掉提示并回到正常刷新
        main.removeCallbacks(seekSettle);
        main.postDelayed(seekSettle, 900);
    }

    private final Runnable seekSettle = () -> {
        bar.setDragging(false);
        hintHide();
        updateProgress();
    };

    /** 队尾等数据等太久：说明这一轮推荐确实刷干了，别再让屏幕停在"正在加载…" */
    private final Runnable waitTimeout = () -> {
        if (!waitingForData) return;
        hint("这一轮推荐刷完了\n过一会儿再按 ▼\n（看过的不会再推一遍）");
    };

    private static String fmt(long ms) {
        long s = ms / 1000;
        return (s / 60) + ":" + (s % 60 < 10 ? "0" : "") + (s % 60);
    }

    // ------------------------------------------------------------------
    // 界面
    // ------------------------------------------------------------------

    private void buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        setContentView(root);

        // 1) 播放器（底层）
        playerView = new PlayerView(this);
        playerView.setUseController(false);
        playerView.setResizeMode(AspectRatioFrameLayout.RESIZE_MODE_FIT);
        playerView.setShutterBackgroundColor(Color.BLACK);
        root.addView(playerView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 2) 取数用的 WebView 宿主（移出屏幕，用户看不到）
        webHolder = new FrameLayout(this);
        root.addView(webHolder, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 3) 文字层
        overlay = new FrameLayout(this);
        overlay.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        root.addView(overlay);

        titleView = new TextView(this);
        titleView.setTextColor(Color.WHITE);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        titleView.setShadowLayer(6f, 0f, 2f, Color.BLACK);
        titleView.setMaxLines(6);
        titleView.setLineSpacing(dp(4), 1f);
        FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.gravity = Gravity.BOTTOM | Gravity.START;
        tlp.leftMargin = dp(40);
        tlp.rightMargin = dp(200);
        tlp.bottomMargin = dp(64);
        overlay.addView(titleView, tlp);

        metaView = new TextView(this);
        metaView.setTextColor(0xCCFFFFFF);
        metaView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        metaView.setShadowLayer(6f, 0f, 2f, Color.BLACK);
        FrameLayout.LayoutParams mlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mlp.gravity = Gravity.BOTTOM | Gravity.END;
        mlp.rightMargin = dp(40);
        mlp.bottomMargin = dp(64);
        overlay.addView(metaView, mlp);

        // 进度条：贴底一条细线，上面叠已缓冲和已播放。
        // View 高 40dp 而线只画 3dp——多出来的全是手指的触摸热区，
        // 线中心仍落在离底 34dp 的位置，视觉上和之前一样。
        bar = new PlaybackBar(this);
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(40));
        blp.gravity = Gravity.BOTTOM;
        blp.leftMargin = dp(40);
        blp.rightMargin = dp(40);
        blp.bottomMargin = dp(14);
        overlay.addView(bar, blp);
        bar.setOnTouchListener(this::onBarTouch);

        // 时间：0:12 / 1:23，压在进度条上方右侧
        timeView = new TextView(this);
        timeView.setTextColor(0xB3FFFFFF);
        timeView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        timeView.setShadowLayer(6f, 0f, 2f, Color.BLACK);
        FrameLayout.LayoutParams tmlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tmlp.gravity = Gravity.BOTTOM | Gravity.END;
        tmlp.rightMargin = dp(40);
        tmlp.bottomMargin = dp(38);
        overlay.addView(timeView, tmlp);

        hintView = new TextView(this);
        hintView.setTextColor(Color.WHITE);
        hintView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        hintView.setShadowLayer(8f, 0f, 2f, Color.BLACK);
        hintView.setGravity(Gravity.CENTER);
        hintView.setVisibility(View.GONE);
        overlay.addView(hintView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER));

        buildPanel();

        // 遥控器鼠标：只在登录页用得上。电视上没鼠标、网页也聚焦不了，
        // 只能自己造一个指针出来点。
        pointer = new RemotePointer(this, root, () -> engine == null ? null : engine.webView());
        // 手机上没有遥控器：给一个虚拟遥控器，按键走的是同一条处理路径
        if (RemotePad.isPhone(this)) pad = new RemotePad(this, root);

        // 登录时要输手机号和验证码，电视没有键盘 —— 用原生输入面板
        inputPad = new InputPad(this, root, new InputPad.Sink() {
            @Override
            public void onCommit(String text) {
                typeIntoPage(text);
            }

            @Override
            public void onCancel() {
                hintHide();
            }
        });

        pointer.setPanSink((dx, dy, rx, ry) -> {
            // 指针贴边还继续按 = 让网页整体滚一段，右边被切掉的内容也能看到。
            // 节流只是省掉多余调用，真正决定"滚多快"的是 engine.js 里的
            // 每秒 50% 屏限速；这里 60ms 一次刚好喂够 20Hz，画面是匀速的。
            if (engine == null || engine.webView() == null) return;
            long now = SystemClock.uptimeMillis();
            if (now - lastPanAt < 60) return;
            lastPanAt = now;

            engine.webView().evaluateJavascript(
                    "window.__dytv_pan ? window.__dytv_pan(" + dx + "," + dy + ","
                            + rx + "," + ry + ") : 'no-pan'",
                    v -> {
                        String r = unquote(v);
                        // 不再派发触摸滑动兜底。滚不动的页面改用整页平移
                        // （JS 里 pan:move），因为真实滑动会被抖音当成
                        // "切 tab / 返回"，一划整页就瞬移。
                        String shown = r.replace("pan:flat", "已完整显示")
                                .replace("pan:move", "整页平移");
                        metaView.setText(dx != 0
                                ? (dx > 0 ? "→ 看右边：" : "← 看左边：") + shown
                                : (dy > 0 ? "↓ 看下面：" : "↑ 看上面：") + shown);
                    });
        });

        // 触摸手势：手机上测试时没有方向键，用上滑/下滑代替。
        //
        // 这里不用 GestureDetector.onFling —— 它要求"甩"的速度超过阈值，
        // 慢慢拖完全没反应，这就是手机端滑不动的原因。改成自己算位移：
        // 拖动超过 48dp 就切，手快手慢都一样。
        root.setOnTouchListener((v, ev) -> {
            if (loginMode) return false;    // 登录时把手势让给 WebView

            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = ev.getX();
                    downY = ev.getY();
                    downAt = SystemClock.uptimeMillis();
                    swipeDone = false;
                    return true;

                case MotionEvent.ACTION_MOVE: {
                    if (swipeDone) return true;
                    float dx = ev.getX() - downX;
                    float dy = ev.getY() - downY;
                    // 竖向为主才算换视频，避免左右划误触
                    if (Math.abs(dy) > dp(48) && Math.abs(dy) > Math.abs(dx) * 1.2f) {
                        swipeDone = true;
                        if (errorStreak >= 3) {
                            errorStreak = 0;
                            playIndex(cursor);
                        } else if (dy < 0) {
                            next();          // 上滑 = 下一条
                        } else {
                            prev();          // 下滑 = 上一条
                        }
                    }
                    return true;
                }

                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    float dy = ev.getY() - downY;
                    float dx = ev.getX() - downX;
                    boolean tap = !swipeDone && Math.abs(dy) < dp(12) && Math.abs(dx) < dp(12);

                    if (tap && ev.getActionMasked() == MotionEvent.ACTION_UP) {
                        long held = SystemClock.uptimeMillis() - downAt;
                        // 手机上没有遥控器，长按屏幕 = 呼出操作面板
                        if (held > 450) showPanel();
                        else togglePause();
                    }
                    return true;
                }
                default:
                    return true;
            }
        });
    }

    /**
     * 操作面板：一个居中的小卡片，遥控器上下选、OK 执行。
     *
     * 为什么不把按钮直接钉在屏幕上：85 寸电视上任何常驻控件都会挡内容，
     * 而且遥控器没有"点"这个概念，必须有一个明确的焦点列表。
     */
    private void buildPanel() {
        panel = new FrameLayout(this);
        panel.setBackgroundColor(0x99000000);
        panel.setVisibility(View.GONE);
        panel.setClickable(true);
        panel.setOnClickListener(v -> hidePanel());     // 点卡片以外的空白处 = 关闭
        overlay.addView(panel, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(8), dp(12), dp(8), dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xF21B1B1D);
        bg.setCornerRadius(dp(16));
        card.setBackground(bg);
        card.setClickable(true);                        // 点卡片本身不关闭
        panel.addView(card, new FrameLayout.LayoutParams(dp(340),
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));

        panelItems = new TextView[PANEL_LABELS.length];
        for (int i = 0; i < PANEL_LABELS.length; i++) {
            TextView t = new TextView(this);
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
            t.setGravity(Gravity.CENTER_VERTICAL);
            t.setPadding(dp(22), dp(15), dp(22), dp(15));
            card.addView(t, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            panelItems[i] = t;
        }

        panelTip = new TextView(this);
        panelTip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        panelTip.setTextColor(0x99FFFFFF);
        panelTip.setGravity(Gravity.CENTER);
        panelTip.setPadding(dp(12), dp(12), dp(12), dp(4));
        card.addView(panelTip, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        refreshPanel();
    }

    private void refreshPanel() {
        Item it = (engine == null || cursor < 0) ? null : engine.get(cursor);
        boolean liked = it != null && Boolean.TRUE.equals(likeState.get(it.id));
        boolean coll = it != null && Boolean.TRUE.equals(collectState.get(it.id));

        for (int i = 0; i < panelItems.length; i++) {
            String label = PANEL_LABELS[i];
            if (i == 0 && liked) label += "（已赞）";
            if (i == 1 && coll) label += "（已收藏）";

            boolean sel = i == panelIndex;
            TextView t = panelItems[i];
            t.setText("   " + label);
            t.setTextColor(sel ? 0xFFFFFFFF : 0xA6FFFFFF);

            GradientDrawable g = new GradientDrawable();
            g.setCornerRadius(dp(10));
            g.setColor(sel ? 0x33FFFFFF : 0x00000000);
            t.setBackground(g);
        }
    }

    private void showPanel() {
        if (loginMode || panelOpen) return;
        panelOpen = true;
        panelIndex = 0;
        panelTip.setText("▲▼ 选择    OK 确认    返回键关闭");
        refreshPanel();
        panel.setVisibility(View.VISIBLE);
        panel.bringToFront();
    }

    private void hidePanel() {
        panelOpen = false;
        if (panel != null) panel.setVisibility(View.GONE);
    }

    private void panelMove(int dir) {
        panelIndex = (panelIndex + dir + panelItems.length) % panelItems.length;
        refreshPanel();
    }

    private void panelFire() {
        Item it = (engine == null || cursor < 0) ? null : engine.get(cursor);

        switch (panelIndex) {
            case 0:
            case 1: {
                if (it == null) {
                    panelTip.setText("还没有在播的视频");
                    return;
                }
                boolean isDigg = panelIndex == 0;
                Map<String, Boolean> st = isDigg ? likeState : collectState;
                boolean now = !Boolean.TRUE.equals(st.get(it.id));
                st.put(it.id, now);

                String name = isDigg ? "点赞" : "收藏";
                panelTip.setText(now ? "正在" + name + "…" : "正在取消" + name + "…");
                engine.act(isDigg ? "digg" : "collect", it.id, now);
                refreshPanel();
                return;
            }
            case 2:
                hidePanel();
                startActivity(new Intent(this, MainActivity.class));
                return;
            case 3:
                if (history != null) {
                    history.clear();
                    panelTip.setText("已清空，下次打开会重新推荐");
                }
                return;
        }
    }

    @Override
    public void onAction(String kind, String awemeId, boolean ok, String msg) {
        boolean isDigg = "digg".equals(kind);
        String name = isDigg ? "点赞" : "收藏";

        if (ok) {
            // msg 非空表示"只是点了页面按钮、没拿到回执"，如实说，不装作成功
            String note = (msg == null || msg.isEmpty()) ? "成功" : "：" + msg;
            if (note.length() > 70) note = note.substring(0, 70) + "…";
            panelTip.setText(name + note);
            return;
        }

        // 失败就把界面上的对勾收回，别显示成功但其实没成
        Item it = (engine == null || cursor < 0) ? null : engine.get(cursor);
        if (it != null && it.id.equals(awemeId)) {
            Map<String, Boolean> st = isDigg ? likeState : collectState;
            st.put(awemeId, !Boolean.TRUE.equals(st.get(awemeId)));
            refreshPanel();
        }
        String why = (msg == null || msg.isEmpty()) ? "未知原因" : msg;
        if (why.length() > 80) why = why.substring(0, 80) + "…";
        panelTip.setText(name + "失败：" + why);
    }

    private void buildPlayers() {        for (int i = 0; i < pool.length; i++) {
            pool[i] = buildOne();
        }
        playerView.setPlayer(pool[active]);
    }

    private ExoPlayer buildOne() {
        // 防盗链：抖音 CDN 校验 Referer，不带直接 403
        Map<String, String> headers = new HashMap<>();
        headers.put("Referer", "https://www.douyin.com/");
        headers.put("Origin", "https://www.douyin.com");
        headers.put("User-Agent", FeedEngine.DESKTOP_UA);

        DefaultHttpDataSource.Factory http = new DefaultHttpDataSource.Factory()
                .setUserAgent(FeedEngine.DESKTOP_UA)
                .setDefaultRequestProperties(headers)
                .setConnectTimeoutMs(5000)
                .setReadTimeoutMs(10000)
                .setAllowCrossProtocolRedirects(true);

        // 硬解解不了的编码（很多电视不支持 H.265 高 profile）自动退回软解，
        // 总比直接报错好——4K 软解会掉帧，但至少能出画面。
        DefaultRenderersFactory renderers = new DefaultRenderersFactory(this)
                .setEnableDecoderFallback(true);

        ExoPlayer p = new ExoPlayer.Builder(this, renderers)
                .setMediaSourceFactory(new DefaultMediaSourceFactory(http))
                .build();
        p.setRepeatMode(Player.REPEAT_MODE_ONE);
        p.setVolume(1f);

        p.addListener(new Player.Listener() {
            @Override
            public void onPlayerError(PlaybackException error) {
                // 两个实例都挂了监听，必须分清是谁出的事。
                // 预加载那台失败只影响"热切"，不能打断正在播的这条。
                if (p != pool[active]) {
                    prepareIndex = -1;
                    log("预加载失败 code=" + error.errorCode + " " + chainMsg(error));
                    return;
                }
                onPlayError(error);
            }

            @Override
            public void onPlaybackStateChanged(int state) {
                if (state == Player.STATE_READY && p.isPlaying()) {
                    errorStreak = 0;
                    hintHide();
                    // 这条线路确实能出画面，记一笔，下次同类视频直接优先用它
                    Item ok = engine.get(cursor);
                    if (ok != null && ok.playUrl != null && !ok.playUrl.equals(lastScoredUrl)) {
                        lastScoredUrl = ok.playUrl;
                        mirrors.onSuccess(ok.playUrl);
                    }
                }
            }
        });
        return p;
    }

    // ------------------------------------------------------------------
    // 播放控制
    // ------------------------------------------------------------------

    /** 冷切：直接用当前实例加载第 idx 条 */
    private void playIndex(int idx) {
        Item it = engine.get(idx);
        if (it == null) return;

        cursor = idx;
        paused = false;
        // 万一是拖动到一半被遥控器/异常打断，把状态清干净
        seeking = false;
        seekTarget = -1;
        if (bar != null) bar.setDragging(false);

        // 先按历史成功率重排镜像，再回到最佳的那个
        it.setUrls(mirrors.order(it.urls));

        ExoPlayer cur = pool[active];
        cur.setMediaItem(MediaItem.fromUri(it.playUrl));
        cur.prepare();
        cur.setPlayWhenReady(true);

        showMeta(it);
        preload(idx + 1);
    }

    /** 往备用实例里预装第 idx 条，等着热切 */
    private void preload(int idx) {
        Item it = engine.get(idx);
        if (it == null) {
            prepareIndex = -1;
            return;
        }
        ExoPlayer other = pool[1 - active];
        other.stop();
        it.setUrls(mirrors.order(it.urls));
        other.setMediaItem(MediaItem.fromUri(it.playUrl));
        other.prepare();
        other.setPlayWhenReady(false);
        prepareIndex = idx;
    }

    private void next() {
        int n = cursor + 1;

        if (n >= engine.size()) {
            // 队尾：补货，并记下"用户想继续"，数据到了一定要接着播
            waitingForData = true;
            engine.requestMore(3);
            hint("正在加载…");
            // 去重之后经常要滚好几轮才出新内容，等太久得给用户一个交代
            main.removeCallbacks(waitTimeout);
            main.postDelayed(waitTimeout, 12000);
            return;
        }

        waitingForData = false;

        if (prepareIndex == n) {
            // 热切：备用实例已经缓冲好了
            active = 1 - active;
            ExoPlayer p = pool[active];
            playerView.setPlayer(p);
            p.setPlayWhenReady(true);
            cursor = n;
            paused = false;
            prepareIndex = -1;

            Item it = engine.get(n);
            if (it != null) showMeta(it);
            preload(n + 1);

            // 库存见底就提前补货，别等用户划到边界
            if (engine.size() - cursor <= 4) engine.requestMore(3);
        } else {
            playIndex(n);
        }
    }

    /** 下一条；停在"连不上"那一屏时改成重试当前这条，否则一按就滑过想看的 */
    private void nextOrRetry() {
        if (errorStreak >= 3) {
            errorStreak = 0;
            playIndex(cursor);
            return;
        }
        next();
    }

    private void prev() {
        if (cursor <= 0) {
            hint("已经是第一条");
            return;
        }
        playIndex(cursor - 1);
    }

    private void togglePause() {
        ExoPlayer p = pool[active];
        if (p.isPlaying()) {
            p.pause();
            paused = true;
            hint("已暂停");
        } else {
            p.play();
            paused = false;
            hintHide();
        }
    }

    private void onPlayError(PlaybackException e) {
        String code = String.valueOf(e.errorCode);
        String chain = chainMsg(e);
        Item it = engine.get(cursor);

        // ① 这条还没试完镜像：原地换一个 CDN 域名再试，先别跳走。
        //    抖音一个视频给 3~4 个域名，某个域名在某个宽带下不通太常见了，
        //    换一个往往就好了。这里不计入"连续失败"，否则两条视频就能把计数打满。
        if (it != null) {
            String failedUrl = it.playUrl;
            if (it.nextMirror()) {
                // 这个域名在这条宽带上不通，扣分，下次同类视频把它排到后面
                mirrors.onFail(failedUrl);
                log("失败 code=" + code + " " + chain + " → 换镜像 " + (it.urlCursor + 1) + "/" + it.urls.size()
                        + " " + hostOf(it.playUrl));
                // 不弹提示：换线通常几十毫秒，闪一下反而像卡了
                ExoPlayer p = pool[active];
                p.setMediaItem(MediaItem.fromUri(it.playUrl));
                p.prepare();
                p.setPlayWhenReady(true);
                return;
            }
            mirrors.onFail(failedUrl);
        }

        errorStreak++;
        log("播放失败 code=" + code + " " + chain + "  url=" + currentUrl());

        if (errorStreak >= 3) {
            // 停在这里等用户截图。同时后台做一次真实 HTTP 探测，
            // 把"到底 403 还是 TLS 不通"问出来，而不是让用户重试碰运气。
            hint("连续 " + errorStreak + " 条播不了\n错误码 " + code + "\n" + chain
                    + "\n\n正在探测网络…");
            probeAsync();
            return;
        }
        hint("这条播不了，跳过…（" + errorStreak + "）\n" + code + "  " + chain);
        main.postDelayed(this::next, 700);
    }

    /** 后台拿同一条地址做一次真实请求，结果打到屏幕上 */
    private void probeAsync() {
        Item it = engine.get(cursor);
        if (it == null) return;
        final String url = it.playUrl;

        new Thread(() -> {
            String r = HttpProbe.check(url);
            main.post(() -> {
                log("网络探测 " + hostOf(url) + " → " + r.replace("\n", " | "));
                hint("播不了，原因是：\n" + r
                        + "\n\n按 ▼ 重试，长按 OK 看体检");
            });
        }, "http-probe").start();
    }

    private static String hostOf(String url) {
        if (url == null) return "-";
        try {
            return new java.net.URL(url).getHost();
        } catch (Throwable t) {
            return "-";
        }
    }

    /**
     * 把异常链里最有信息量的那一层挑出来。
     *
     * PlaybackException 的 message 永远只是 "Source error"，真正的
     * 403 / TLS / 解码器失败都藏在 cause 里。层级越深越具体。
     */
    private static String chainMsg(Throwable t) {
        String best = "";
        Throwable cur = t;
        int depth = 0;

        while (cur != null && depth < 8) {
            String cls = cur.getClass().getSimpleName();
            String m = cur.getMessage();
            if (m != null) {
                int nl = m.indexOf('\n');
                if (nl > 0) m = m.substring(0, nl);
                if (m.length() > 70) m = m.substring(0, 70) + "…";
            }
            boolean informative = cls.contains("InvalidResponseCode")
                    || cls.contains("SSL")
                    || cls.contains("Cert")
                    || cls.contains("Decoder")
                    || cls.contains("UnknownHost")
                    || cls.contains("Timeout")
                    || cls.contains("HttpDataSource");

            if (informative) {
                best = cls + (m != null ? ": " + m : "");
            } else if (best.isEmpty() && !"PlaybackException".equals(cls)) {
                best = cls + (m != null ? ": " + m : "");
            }
            cur = cur.getCause();
            depth++;
        }
        return best.isEmpty() ? shortMsg(t) : best;
    }

    private String currentUrl() {
        Item it = engine.get(cursor);
        if (it == null || it.playUrl == null) return "-";
        int q = it.playUrl.indexOf('?');
        return q > 0 ? it.playUrl.substring(0, q) : it.playUrl;
    }

    private static String shortMsg(Throwable t) {
        String m = t.getMessage();
        if (m == null) return "";
        return m.length() > 90 ? m.substring(0, 90) + "…" : m;
    }

    // ------------------------------------------------------------------
    // 按键
    // ------------------------------------------------------------------

    /**
     * 登录页的按键必须在 dispatchKeyEvent 这一层拦。
     *
     * 只在 onKeyDown 里写是不够的：WebView 一旦拿到焦点，会自己把方向键
     * 吃掉（它要拿去做页面内焦点导航），Activity.onKeyDown 根本轮不到。
     * 这就是"在登录页按什么都没反应"的直接原因。
     */
    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (loginMode && pointer != null) {
            boolean down = event.getAction() == KeyEvent.ACTION_DOWN;

            // 输入面板开着：所有按键都归它，包括返回键
            if (inputPad != null && inputPad.isOpen()) {
                return down ? inputPad.onKeyDown(event.getKeyCode(), event) : true;
            }

            // 返回键：指针亮着就先收指针，再按一次才退出登录页
            if (event.getKeyCode() == KeyEvent.KEYCODE_BACK) {
                if (down && pointer.isVisible()) {
                    pointer.hide();
                    return true;
                }
                return super.dispatchKeyEvent(event);
            }

            // 菜单键：重新加载登录页（页面卡在转圈时按一下就好）
            // 信息键：重新把页面缩到屏幕宽（缩太小或缩过头都能按回来）
            if (event.getKeyCode() == KeyEvent.KEYCODE_MENU) {
                if (down) {
                    loginReloaded = true;
                    reloadLoginPage("正在重新加载登录页…");
                }
                return true;
            }
            if (event.getKeyCode() == KeyEvent.KEYCODE_INFO) {
                if (down) fitPage();
                return true;
            }

            int kc = event.getKeyCode();
            boolean isOk = kc == KeyEvent.KEYCODE_DPAD_CENTER || kc == KeyEvent.KEYCODE_ENTER;

            // ---- OK：短按点击，长按打开输入面板 ----
            // 不能在按下时就点：用户按住不放是想输验证码，一按下就点会误点掉弹窗。
            if (isOk) {
                if (down) {
                    if (!pointer.isVisible()) {
                        pointer.show();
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
                    if (tap) pointerClickThenMaybeInput();
                }
                return true;
            }

            if (RemotePointer.isPointerKey(kc)) {
                if (down) {
                    // 第一下方向键把指针叫出来（放屏幕正中），此时不移动——
                    // 用户还没看到指针在哪，一动就"丢"了
                    if (!pointer.isVisible()) {
                        pointer.show();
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
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        // 面板打开时独占按键：否则用户一按上下就把视频切走了
        if (panelOpen) {
            switch (keyCode) {
                case KeyEvent.KEYCODE_DPAD_UP:
                    panelMove(-1);
                    return true;
                case KeyEvent.KEYCODE_DPAD_DOWN:
                    panelMove(1);
                    return true;
                case KeyEvent.KEYCODE_DPAD_CENTER:
                case KeyEvent.KEYCODE_ENTER:
                    if (event.getRepeatCount() == 0) panelFire();
                    return true;
                case KeyEvent.KEYCODE_BACK:
                case KeyEvent.KEYCODE_MENU:
                case KeyEvent.KEYCODE_INFO:
                    hidePanel();
                    return true;
                default:
                    return true;
            }
        }

        // 登录模式下只接管返回键，其余交给 WebView
        if (loginMode) {
            if (keyCode == KeyEvent.KEYCODE_BACK) {
                if (engine.size() > 0) {
                    // 已经有数据了，扫码可能只是补一下，先回播放
                    loginMode = false;
                    leaveLoginMode();
                    return true;
                }
                return true;    // 没数据就留在登录页，别退出
            }
            return super.onKeyDown(keyCode, event);
        }

        switch (keyCode) {
            // OK 键：短按暂停，长按进诊断（很多遥控器没有 MENU 键）
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                if (event.getRepeatCount() == 0) event.startTracking();
                return true;

            case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_CHANNEL_DOWN:
            case KeyEvent.KEYCODE_MEDIA_NEXT:
            case KeyEvent.KEYCODE_PAGE_DOWN:
                nextOrRetry();
                return true;

            // 左右键只调进度，不切视频：短按 ±10 秒（抬手时执行），
            // 长按靠 startTracking 触发 onKeyLongPress，之后由 repeatCount 连续挪。
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_DPAD_LEFT: {
                if (event.getRepeatCount() == 0) {
                    event.startTracking();
                    longSeeking = false;
                    return true;
                }
                if (longSeeking) {
                    seekBy(keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ? 5000 : -5000);
                }
                return true;
            }

            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_CHANNEL_UP:
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
            case KeyEvent.KEYCODE_PAGE_UP:
                prev();
                return true;

            case KeyEvent.KEYCODE_MENU:
            case KeyEvent.KEYCODE_INFO:
                showPanel();
                return true;

            default:
                return super.onKeyDown(keyCode, event);
        }
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (panelOpen) return true;     // 面板里的 OK 不应被当成"暂停/继续"
        if (loginMode) return super.onKeyUp(keyCode, event);

        if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER
                || keyCode == KeyEvent.KEYCODE_ENTER
                || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
            if (!event.isLongPress()) togglePause();
            return true;
        }

        // 左右键只调进度，不再切换视频——切换统一归上下键。
        // 短按 ±10 秒，长按连续 ±5 秒（由 repeatCount 驱动）。
        if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT || keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
            if (!longSeeking) {
                seekBy(keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ? 10000 : -10000);
            }
            longSeeking = false;
            return true;
        }

        return super.onKeyUp(keyCode, event);
    }

    @Override
    public boolean onKeyLongPress(int keyCode, KeyEvent event) {
        // 长按 OK = 呼出操作面板（点赞 / 收藏 / 体检 / 清空记录）
        if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
            showPanel();
            return true;
        }
        // 长按左右 = 快退/快进 10 秒
        if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT || keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
            longSeeking = true;
            seekBy(keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ? 10000 : -10000);
            return true;
        }
        return super.onKeyLongPress(keyCode, event);
    }

    // ------------------------------------------------------------------
    // FeedEngine 回调
    // ------------------------------------------------------------------

    private void log(String msg) {
        android.util.Log.d("DYT", msg);
    }

    @Override
    public void onLog(String msg) {
        log(msg);
    }

    @Override
    public void onData(int total, int added) {
        if (cursor >= 0) updateMeta();

        // 之前按到队尾在等数据 —— 现在到了，接着播
        if (waitingForData && cursor + 1 < engine.size()) {
            waitingForData = false;
            main.removeCallbacks(waitTimeout);
            hintHide();
            next();
        }
    }

    @Override
    public void onNeedLogin() {
        if (loginMode) return;
        loginMode = true;
        loginTry = 0;
        loginReloaded = false;
        hintHide();

        // 二维码通常在页面中央，底部这几行不挡它
        titleView.setText("抖音TV v" + BuildConfig.VERSION_NAME
                + " · 请用手机抖音 App 扫一扫"
                + "\n登录成功后自动开始播放"
                + "\n\n方向键：指针 · OK：点一下 · 贴边继续按：滚网页"
                + "\n长按 OK：输手机号 / 验证码（点中输入框也会自动弹出）"
                + "\n菜单键：重新加载页面 · 信息键：重新适配 · 返回：退出");
        metaView.setText("");

        // WebView 挪回屏幕中央，并提到最上层接收焦点
        webHolder.bringToFront();
        // 但文字层必须再压回网页之上：之前只提了 WebView，右下角那行
        // 「pan:win 336/0」全被网页盖住，用户根本看不到滚没滚、滚了多少，
        // 只能凭手感猜"还是太快"，没法判断问题在哪。
        if (overlay != null) overlay.bringToFront();
        if (pad != null) pad.bringToFront();
        if (engine.webView() != null) {
            engine.webView().setTranslationX(0);
            engine.webView().requestFocus();
        }

        // 页面是桌面版布局，在电视上常常比屏幕宽、右边一截看不到。
        // 先缩一次让它完整塞进屏幕，再开始替用户找登录入口。
        main.postDelayed(this::fitPage, 900);
        main.postDelayed(this::fitPage, 3000);

        // 遥控器在网页里找"登录"按钮基本不可能，替用户点开它；
        // 点不动就一直重试，直到二维码出来为止
        main.postDelayed(this::autoOpenLogin, 1800);
        pollLogin();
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

    /** 指针点一下；如果点中的正是输入框，顺手把输入面板弹出来 */
    private void pointerClickThenMaybeInput() {
        if (pointer == null) return;
        pointer.click();

        main.postDelayed(() -> {
            if (!loginMode || inputPad == null || inputPad.isOpen()) return;
            if (engine == null || engine.webView() == null) return;
            engine.webView().evaluateJavascript(
                    "window.__dytv_focusInput ? window.__dytv_focusInput("
                            + pointer.ratioX() + "," + pointer.ratioY() + ") : 'no-engine'",
                    v -> {
                        if ("hit".equals(unquote(v))) inputPad.open("");
                    });
        }, 320);
    }

    /**
     * 打开原生输入面板。先让网页把焦点放到输入框上，再弹面板——
     * 顺序反了的话，页面里那个框还没聚焦，字就不知道该往哪写。
     */
    private void openInputPad() {
        if (engine == null || engine.webView() == null) return;
        if (inputPad == null || inputPad.isOpen()) return;

        float rx = 0.5f, ry = 0.5f;
        if (pointer != null) {
            rx = pointer.ratioX();
            ry = pointer.ratioY();
        }
        final float frx = rx, fry = ry;

        engine.webView().evaluateJavascript(
                "window.__dytv_focusInput ? window.__dytv_focusInput(" + frx + "," + fry + ") : 'no-engine'",
                v -> {
                    String r = unquote(v);
                    if ("no-input".equals(r)) {
                        hint("页面上没找到可输入的框");
                        return;
                    }
                    inputPad.open("");
                });
    }

    /** 把面板里输入的文字写回网页，并触发页面自己的校验 */
    private void typeIntoPage(String text) {
        if (engine == null || engine.webView() == null) return;
        if (text == null || text.isEmpty()) return;

        // 用 JSON 转义，避免号码里有引号之类把 JS 语句弄断
        String lit = text.replace("\\", "\\\\").replace("\"", "\\\"");
        engine.webView().evaluateJavascript(
                "window.__dytv_type ? window.__dytv_type(\"" + lit + "\") : 'no-engine'",
                v -> {
                    String r = unquote(v);
                    hint(r.startsWith("ok") ? "已填入 " + text : "填字失败：" + r);
                });
    }

    /** 把页面等比缩到能完整塞进屏幕宽（页面比屏幕窄时什么都不做） */
    private void fitPage() {
        if (engine == null || engine.webView() == null) return;
        try {
            engine.webView().evaluateJavascript(
                    "window.__dytv_fit ? window.__dytv_fit() : 'no-fit'",
                    v -> {
                        String r = v == null ? "" : v.replace("\"", "");
                        // "fit 78% 1280→998 窗口960"：只有真缩了才顶掉右下角的提示
                        String[] p = r.split(" ");
                        if (p.length >= 3 && "fit".equals(p[0]) && !"100%".equals(p[1])) {
                            metaView.setText("页面已缩到 " + p[1] + "（" + p[2] + "）");
                        }
                    });
        } catch (Throwable ignored) {
        }
    }

    /**
     * 反复尝试把登录弹窗打开。抖音首页是懒渲染的，一次不成就再点一次，
     * 每次把结果写到右下角，方便判断卡在哪一步。
     */
    private void autoOpenLogin() {
        if (!loginMode || engine == null || engine.webView() == null) return;
        // 原来等 8 次（20 秒）就彻底放弃。电视上这个页面在 4K 视口里
        // 要拉几百张封面图，20 秒经常连首屏都没出来，程序却已经不点了，
        // 用户看到的就是"一直转圈"。现在等 2 分钟，中途还会自动重载一次。
        if (++loginTry > 48) return;

        final int waited = loginTry * 5 / 2;      // 已等待秒数（每次 2.5s）

        try {
            engine.webView().evaluateJavascript(
                    "window.__dytv_loginScan ? window.__dytv_loginScan() : 'no-engine'",
                    v -> {
                        if (!loginMode) return;
                        String r = v == null ? "" : v.replace("\"", "");
                        if (r.startsWith("qr")) {
                            metaView.setText("二维码已出现 · 用手机抖音扫它");
                            // 继续轮询：二维码会过期，过期后要能重新点开
                            main.postDelayed(this::autoOpenLogin, 3000);
                            return;
                        }
                        if (r.startsWith("clicked")) {
                            metaView.setText("已替你点开登录入口（" + waited + "s）");
                        } else if ("modal".equals(r)) {
                            metaView.setText("登录弹窗已打开 · 等二维码");
                        } else if ("none".equals(r)) {
                            // 只说"没找到登录入口"没法判断卡在哪，顺手量一下
                            // 页面加载到哪一步，用户拍一张就能定位
                            showDiag(waited);
                        } else {
                            metaView.setText("自动登录：" + r);
                        }

                        // 20 秒还是一片空白 → 第一次加载多半失败了，重载一次。
                        // 只重载一次，避免网络真断时反复刷屏。
                        if (waited >= 20 && !loginReloaded && "none".equals(r)) {
                            loginReloaded = true;
                            reloadLoginPage("页面 20 秒没内容，已自动重载一次");
                            return;
                        }
                        main.postDelayed(this::autoOpenLogin, 2500);
                    });
        } catch (Throwable t) {
            metaView.setText("自动登录失败：" + shortMsg(t));
        }
    }

    /**
     * 把页面加载状态写到右下角。JS 只回 ASCII，
     * 中文在这里拼——evaluateJavascript 的返回值里中文可能被转义成 u+XXXX 形式。
     */
    private void showDiag(int waited) {
        if (engine == null || engine.webView() == null) return;
        engine.webView().evaluateJavascript(
                "window.__dytv_diag ? window.__dytv_diag() : 'no-diag'",
                v -> {
                    if (!loginMode) return;
                    String d = unquote(v);
                    String[] p = d.split("\\|");
                    String text;
                    if (p.length >= 8 && !"err".equals(p[0])) {
                        text = "等 " + waited + "s · 就绪=" + p[0]
                                + " 文本=" + p[1] + "字 图" + p[2] + " 视频" + p[3]
                                + " 页" + p[4] + " 窗" + p[5] + " 缩" + p[6] + "%"
                                + ("0".equals(p[7]) ? " 离线" : " 在线");
                    } else {
                        text = "等 " + waited + "s · 页面诊断失败：" + d
                                + " → 按菜单键重载";
                    }
                    metaView.setText(text);
                });
    }

    /** 重新加载登录页（菜单键也会走这里） */
    private void reloadLoginPage(String why) {
        if (engine == null) return;
        loginTry = 0;
        hint(why);
        metaView.setText(why);
        engine.reloadLogin();
        // 重载后页面宽度会变，按原来的节奏再适配两次
        main.postDelayed(this::fitPage, 2500);
        main.postDelayed(this::fitPage, 6000);
        main.postDelayed(this::autoOpenLogin, 3000);
    }

    private void pollLogin() {
        main.postDelayed(() -> {
            if (!loginMode) return;
            if (engine.isLoggedIn()) {
                loginMode = false;
                leaveLoginMode();
            } else {
                pollLogin();
            }
        }, 2000);
    }

    private void leaveLoginMode() {
        if (pointer != null) pointer.hide();
        // 登录时把 WebView 提到了最上层，现在把文字层拿回来
        if (overlay != null) overlay.bringToFront();
        if (pad != null) pad.bringToFront();

        if (cursor >= 0) {
            Item it = engine.get(cursor);
            if (it != null) showMeta(it);
        } else {
            titleView.setText("");
        }
        hint("正在加载推荐流…");
        engine.resumeAfterLogin();
    }

    @Override
    public void onReady() {
        if (autoStarted || loginMode) return;
        autoStarted = true;
        hintHide();
        playIndex(0);
    }

    // ------------------------------------------------------------------
    // 显示
    // ------------------------------------------------------------------

    private void showMeta(Item it) {
        // 只要这条真的上屏了，就算"推过"，下次启动不再给它
        if (history != null) history.add(it.id);

        StringBuilder sb = new StringBuilder();
        if (!it.author.isEmpty()) sb.append("@").append(it.author);
        if (!it.desc.isEmpty()) {
            if (sb.length() > 0) sb.append("\n");
            sb.append(it.desc);
        }
        titleView.setText(sb.toString());
        updateMeta();
    }

    private void updateMeta() {
        int total = engine.size();
        int idx = cursor + 1;
        Item it = engine.get(cursor);
        String dur = "";
        if (it != null && it.durationMs > 0) {
            long s = it.durationMs / 1000;
            dur = String.format(java.util.Locale.US, "%d:%02d  ·  ", s / 60, s % 60);
        }
        metaView.setText(String.format(java.util.Locale.US, "%s%d / %d   队列 %d",
                dur, Math.max(idx, 0), total, Math.max(total - idx, 0)));
    }

    private void hint(String s) {
        hintView.setText(s);
        hintView.setVisibility(View.VISIBLE);
    }

    private void hintHide() {
        hintView.setVisibility(View.GONE);
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics());
    }

    private void hideSystemUi() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    // ------------------------------------------------------------------

    @Override
    protected void onPause() {
        super.onPause();
        // 切后台可能就不回来了，把"推过哪些"立刻落盘
        if (history != null) history.flush();
        if (loginMode) return;
        for (ExoPlayer p : pool) {
            if (p != null) p.pause();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        hideSystemUi();
        if (loginMode) return;
        if (autoStarted) {
            ExoPlayer p = pool[active];
            if (!paused) p.play();
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        main.removeCallbacks(tick);
        main.removeCallbacks(seekSettle);
        main.removeCallbacks(waitTimeout);
        if (history != null) history.flush();
        for (int i = 0; i < pool.length; i++) {
            if (pool[i] != null) {
                pool[i].release();
                pool[i] = null;
            }
        }
        if (engine != null) engine.destroy();
    }
}
