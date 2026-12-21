package com.dsh.android;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Choreographer;
import android.view.DisplayCutout;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.WindowMetrics;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * 灵动岛 / 胶囊工作状态控制器。
 *
 * 数据来源：harness 插件 dsh-island 通过 loopback 桥 POST /device/island，
 * DeviceServer 鉴权后调用 IslandController.update(..., startedAtEpochMs)。
 * 所有窗口/通知操作都在主线程执行。
 *
 * 显示通道（1.1.0 起“默认只用系统岛”）：
 *   1. 系统岛：Android 16+（SDK_INT >= 36）且 ProgressStyle / setShortCriticalText /
 *      setRequestPromotedOngoing 存在、NotificationManager.canPostPromotedNotifications()
 *      为 true、通知可用且 Live Updates 通知实际 post 成功。满足时全程只发 Live Updates
 *      通知（thinking/tool/reconnecting/done/error 都走系统岛），不挂任何自绘悬浮层。
 *      编译期 android.jar 是 API 34，这一组 API 全部走反射。
 *   2. 仅当系统岛能力判定不可用（API<36 / 缺 API / canPostPromoted=false / post 失败）时，
 *      才使用自绘 HyperOS 风格悬浮胶囊（TYPE_APPLICATION_OVERLAY）：鲸鱼尾巴矢量描边 +
 *      摇摆动画 + spring/overshoot 展开收起；未授权时先用 root appops 自动授权，再引导设置页。
 *   3. 自绘也不可用时降级为普通常驻通知（样式与 Live Updates 共用同一 builder）。
 */
public final class IslandController {

    public static final String TAG = "DSH-Island";

    public static final String STATE_IDLE = "idle";
    public static final String STATE_THINKING = "thinking";
    public static final String STATE_TOOL = "tool";
    public static final String STATE_RECONNECTING = "reconnecting";
    public static final String STATE_DONE = "done";
    public static final String STATE_ERROR = "error";

    private static final String CHANNEL_ID = "dsh_island";
    private static final int NOTIF_ID = 0x1511;

    /** 展开后停留时间（毫秒），之后自动收成胶囊；完成后先收起再消失。 */
    private static final long EXPAND_HOLD_MS = 2800L;
    private static final long DONE_COLLAPSE_MS = 900L;
    private static final long DONE_HIDE_MS = 2100L;
    private static final long ERROR_HOLD_MS = 3800L;

    private static IslandController sInstance;

    public static synchronized IslandController get(Context context) {
        if (sInstance == null) {
            sInstance = new IslandController(context.getApplicationContext());
        }
        return sInstance;
    }

    /** MainActivity.onCreate 调用：提前尝试自动授予悬浮窗权限，并做一次原生能力探测。 */
    public static void init(Context context) {
        try {
            get(context).ensureReady(context, false);
            Log.i(TAG, "init: " + probeCapabilities(context).replace('\n', ' '));
        } catch (Throwable t) {
            Log.w(TAG, "init failed", t);
        }
    }

    /** MainActivity.onResume 调用：如果还没拿到悬浮窗权限，再试一次 root；失败就引导设置页。 */
    public static void onActivityResumed(Context context) {
        try {
            get(context).ensureReady(context, true);
        } catch (Throwable t) {
            Log.w(TAG, "onActivityResumed failed", t);
        }
    }

    /** DeviceServer 回调入口，可在任意线程调用。 */
    public static void update(Context context, String state, String text, String detail) {
        update(context, state, text, detail, 0L);
    }

    /**
     * 1.1.0：带本轮开始时间（turn/start 的毫秒 epoch）。&gt;0 时计时从该时刻起算，
     * 后续 thinking↔tool 等切换都保持这个基数；&lt;=0 保持旧的“进入干活才计时”。
     */
    public static void update(Context context, String state, String text, String detail,
                              long startedAtEpochMs) {
        try {
            get(context).postUpdate(state, text, detail, startedAtEpochMs);
        } catch (Throwable t) {
            Log.w(TAG, "update failed", t);
        }
    }

    public static void shutdown(Context context) {
        try {
            final IslandController c = get(context);
            c.main.post(new Runnable() {
                @Override
                public void run() {
                    c.hideAll(true);
                }
            });
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------------ state

    private final Context app;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final WindowManager wm;
    private final NotificationManager nm;
    private final float density;
    private final int screenWidth;

    private String state = STATE_IDLE;
    private String label = "";
    private String detail = "";
    private long startedAt;
    private long lastUpdateAt;
    private boolean visible;
    private boolean expanded;
    private long collapseAt;
    private long hideAt;
    private long nextNotifTick;
    private boolean hiding;
    private long detachAt;
    /** 诊断用：Android 16+ Live Updates 通知当前是否被系统提升（FLAG_PROMOTED_ONGOING）。 */
    private boolean nativeActive;
    private boolean nativeLogged;
    /**
     * 系统岛能力判定（只判定一次）：API>=36 + Live Updates/promoted API 存在 +
     * canPostPromotedNotifications()==true + 通知可用 + 实际 post 成功。可用时全程只用系统岛，
     * 不再挂任何自绘悬浮层；不可用才回退到自绘 HyperOS 胶囊（或普通通知）。
     */
    private Boolean systemIslandUsable;

    private boolean overlayAllowed;
    private boolean overlayChecked;
    private boolean rootGrantTried;
    private long lastRootGrantAt;
    private boolean settingsPrompted;

    private IslandView view;
    private WindowManager.LayoutParams lp;
    private boolean attached;

    private boolean frameScheduled;
    private boolean legacyOverlayLogged;
    private boolean notifLogged;
    private String lastNotifKey = "";
    private Boolean liveUpdatesAvailable;
    private Boolean promotedApiAvailable;

    private final Choreographer.FrameCallback frameCb = new Choreographer.FrameCallback() {
        @Override
        public void doFrame(long frameTimeNanos) {
            frameScheduled = false;
            try {
                onFrame();
            } catch (Throwable t) {
                Log.w(TAG, "frame error", t);
            }
        }
    };

    private IslandController(Context context) {
        this.app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        this.wm = (WindowManager) app.getSystemService(Context.WINDOW_SERVICE);
        this.nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
        this.density = app.getResources().getDisplayMetrics().density;
        this.screenWidth = resolveScreenWidth();
        ensureChannel();
        overlayAllowed = canDrawOverlay();
    }

    private int resolveScreenWidth() {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                return wm.getCurrentWindowMetrics().getBounds().width();
            }
        } catch (Throwable ignored) {
        }
        try {
            DisplayMetrics dm = new DisplayMetrics();
            wm.getDefaultDisplay().getRealMetrics(dm);
            if (dm.widthPixels > 0) return dm.widthPixels;
        } catch (Throwable ignored) {
        }
        return app.getResources().getDisplayMetrics().widthPixels;
    }

    private float dp(float value) {
        return value * density;
    }

    // ------------------------------------------------------------- permission

    private boolean canDrawOverlay() {
        try {
            if (Build.VERSION.SDK_INT >= 23) return Settings.canDrawOverlays(app);
        } catch (Throwable ignored) {
        }
        return true;
    }

    private void ensureReady(Context caller, boolean allowSettings) {
        overlayChecked = true;
        overlayAllowed = canDrawOverlay();
        if (overlayAllowed) return;
        long now = SystemClock.uptimeMillis();
        if (!rootGrantTried || now - lastRootGrantAt > 15000L) {
            rootGrantTried = true;
            lastRootGrantAt = now;
            final boolean canPrompt = allowSettings;
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    final boolean ok = rootGrantOverlay();
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            boolean nowAllowed = canDrawOverlay();
                            overlayAllowed = nowAllowed;
                            log("overlay root grant " + (ok ? "ran" : "failed") + ", canDrawOverlays=" + nowAllowed);
                            if (!nowAllowed && canPrompt) promptOverlaySettings();
                            if (visible) {
                                updateNotification();
                                if (nowAllowed && !systemIslandUsable()) attachOverlay();
                            }
                        }
                    });
                }
            }, "dsh-island-grant");
            t.setDaemon(true);
            t.start();
        } else if (allowSettings) {
            promptOverlaySettings();
        }
    }

    /** root 自动授悬浮窗：appops set <pkg> SYSTEM_ALERT_WINDOW allow。 */
    private boolean rootGrantOverlay() {
        try {
            final String pkg = app.getPackageName();
            if (pkg == null || !pkg.matches("[A-Za-z0-9_.]+")) return false;
            Process p = new ProcessBuilder("/system/bin/su", "-c",
                    "appops set " + pkg + " SYSTEM_ALERT_WINDOW allow").redirectErrorStream(true).start();
            java.io.InputStream in = p.getInputStream();
            byte[] buf = new byte[512];
            StringBuilder out = new StringBuilder();
            int n;
            while ((n = in.read(buf)) > 0 && out.length() < 1024) {
                out.append(new String(buf, 0, n, "UTF-8"));
            }
            in.close();
            int rc = p.waitFor();
            if (rc != 0) log("root appops rc=" + rc + " out=" + out.toString().trim());
            return rc == 0;
        } catch (Throwable t) {
            log("root appops failed: " + t);
            return false;
        }
    }

    private void promptOverlaySettings() {
        if (settingsPrompted) return;
        settingsPrompted = true;
        try {
            Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    android.net.Uri.parse("package:" + app.getPackageName()));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            app.startActivity(i);
            log("opened overlay settings");
        } catch (Throwable t) {
            log("overlay settings unavailable: " + t);
        }
    }

    // ---------------------------------------------------------------- updates

    private void postUpdate(final String rawState, final String rawText, final String rawDetail,
                            final long startedAtEpochMs) {
        main.post(new Runnable() {
            @Override
            public void run() {
                try {
                    applyUpdate(rawState, rawText, rawDetail, startedAtEpochMs);
                } catch (Throwable t) {
                    Log.w(TAG, "applyUpdate failed", t);
                }
            }
        });
    }

    private static String normalizeState(String s) {
        if (s == null) return STATE_IDLE;
        String v = s.trim().toLowerCase(Locale.US);
        if (v.equals(STATE_THINKING) || v.equals("thinking") || v.equals("busy") || v.equals("working")) {
            return STATE_THINKING;
        }
        if (v.equals(STATE_TOOL) || v.equals("executing") || v.equals("command")) return STATE_TOOL;
        if (v.equals(STATE_RECONNECTING) || v.equals("reconnecting") || v.equals("retry")) {
            return STATE_RECONNECTING;
        }
        if (v.equals(STATE_DONE) || v.equals("completed") || v.equals("finished")) return STATE_DONE;
        if (v.equals(STATE_ERROR) || v.equals("failed")) return STATE_ERROR;
        return STATE_IDLE;
    }

    private static String defaultLabel(String st) {
        if (STATE_THINKING.equals(st) || STATE_TOOL.equals(st)) return "正在干活";
        if (STATE_RECONNECTING.equals(st)) return "正在重连";
        if (STATE_DONE.equals(st)) return "已完成";
        if (STATE_ERROR.equals(st)) return "出错了";
        return "";
    }

    private static String defaultDetail(String st) {
        if (STATE_THINKING.equals(st)) return "正在处理…";
        if (STATE_TOOL.equals(st)) return "正在执行";
        if (STATE_RECONNECTING.equals(st)) return "连接中断，正在重连…";
        if (STATE_DONE.equals(st)) return "本轮已完成";
        if (STATE_ERROR.equals(st)) return "出错了";
        return "";
    }

    private void applyUpdate(String rawState, String rawText, String rawDetail,
                             long startedAtEpochMs) {
        String st = normalizeState(rawState);
        if (STATE_IDLE.equals(st)) {
            hideAll(true);
            return;
        }
        long now = SystemClock.uptimeMillis();
        boolean wasResting = !visible || STATE_IDLE.equals(state) || STATE_DONE.equals(state) || STATE_ERROR.equals(state);
        if (startedAtEpochMs > 0) {
            // 本轮用户消息时间（毫秒 epoch）换算到 uptime 基数：后续 thinking↔tool
            // 切换继续用同一个 startedAt，计时/进度条/通知 chip 自动从本轮开始算。
            long age = System.currentTimeMillis() - startedAtEpochMs;
            if (age < 0) age = 0;
            startedAt = now - age;
        } else if (wasResting) {
            startedAt = now;
        }
        state = st;
        String text = rawText == null ? "" : rawText.trim();
        label = text.isEmpty() ? defaultLabel(st) : text;
        String dt = rawDetail == null ? "" : rawDetail.trim();
        detail = dt.isEmpty() ? defaultDetail(st) : dt;
        lastUpdateAt = now;
        visible = true;
        hiding = false;
        hideAt = 0;

        if (STATE_DONE.equals(st)) {
            expanded = true;
            collapseAt = now + DONE_COLLAPSE_MS;
            hideAt = now + DONE_HIDE_MS;
        } else if (STATE_ERROR.equals(st)) {
            expanded = true;
            collapseAt = 0;
            hideAt = now + ERROR_HOLD_MS;
        } else {
            expanded = true;
            collapseAt = now + EXPAND_HOLD_MS;
        }

        overlayAllowed = canDrawOverlay();
        if (!overlayAllowed && !rootGrantTried) {
            ensureReady(app, false);
        }
        // 先判定/更新显示通道：系统岛能力可用时只发 Live Updates 通知走系统岛，
        // 全程不挂自绘悬浮层（含 done/error）；只有系统岛不可用才挂自绘胶囊。
        updateNotification();
        if (overlayAllowed && !systemIslandUsable()) {
            attachOverlay();
        }
        applyTargets();
        log("state=" + st + " expanded=" + expanded + " overlay=" + attached
                + " detail=" + (detail.length() > 60 ? detail.substring(0, 60) + "…" : detail));
        ensureFrames();
    }

    private void applyTargets() {
        if (view == null) return;
        view.setTargets(expanded, hiding);
    }

    private void ensureFrames() {
        if (frameScheduled) return;
        if (!attached && !visible) return;
        frameScheduled = true;
        if (attached) {
            Choreographer.getInstance().postFrameCallback(frameCb);
        } else {
            // 没有悬浮窗（系统岛/普通通知）时不需要 60fps，但必须继续走 onFrame：
            // 它每秒重发通知（更新 shortCriticalText 计时/标题/进度）并执行 hideAt 自动收起。
            main.postDelayed(new Runnable() {
                @Override
                public void run() {
                    frameScheduled = false;
                    try {
                        onFrame();
                    } catch (Throwable t) {
                        Log.w(TAG, "frame error", t);
                    }
                }
            }, 500L);
        }
    }

    private void onFrame() {
        long now = SystemClock.uptimeMillis();
        if (attached && view != null) {
            view.step(now);
            syncWindowSize();
            if (hiding && (view.isSettled() || now >= detachAt)) {
                detachOverlay();
                if (visible) {
                    // 原生岛接管收起态：只收起自绘层，通知不动。
                    hiding = false;
                    view = null;
                } else {
                    finishHide();
                }
            }
            if (attached) view.invalidate();
        }
        if (hiding && !attached) {
            if (visible) {
                hiding = false;
                view = null;
            } else {
                finishHide();
            }
        }
        if (visible && !hiding) {
            if (expanded && collapseAt > 0 && now >= collapseAt) {
                expanded = false;
                collapseAt = 0;
                if (systemIslandUsable()) {
                    // 系统岛接管全部显示（含收起/完成/出错）：自绘层一律不保留。
                    if (attached) {
                        detachOverlay();
                        view = null;
                        hiding = false;
                    }
                } else {
                    applyTargets();
                }
            }
            if (hideAt > 0 && now >= hideAt) {
                beginHide();
            }
            if (now >= nextNotifTick) {
                nextNotifTick = now + 1000L;
                updateNotification();
            }
        }
        if (attached || (visible && !hiding) || hiding) ensureFrames();
    }

    private void beginHide() {
        if (hiding) return;
        hideAt = 0;
        collapseAt = 0;
        hiding = true;
        expanded = false;
        visible = false;
        nativeActive = false;
        nativeLogged = false;
        applyTargets();
        if (attached) {
            detachAt = SystemClock.uptimeMillis() + 420L;
            ensureFrames();
        } else {
            finishHide();
        }
        nm.cancel(NOTIF_ID);
        lastNotifKey = "";
    }

    private void hideAll(boolean animate) {
        hideAt = 0;
        collapseAt = 0;
        visible = false;
        hiding = false;
        nativeActive = false;
        nativeLogged = false;
        label = "";
        detail = "";
        nm.cancel(NOTIF_ID);
        lastNotifKey = "";
        if (attached) {
            if (animate) {
                hiding = true;
                expanded = false;
                applyTargets();
                detachAt = SystemClock.uptimeMillis() + 420L;
                ensureFrames();
            } else {
                detachOverlay();
                finishHide();
            }
        } else {
            finishHide();
        }
    }

    private void finishHide() {
        hiding = false;
        visible = false;
        state = STATE_IDLE;
        nativeActive = false;
        nativeLogged = false;
        label = "";
        detail = "";
        if (view != null && !attached) {
            view = null;
        }
    }

    /**
     * 系统岛能力判定（只判定一次）：API>=36 + ProgressStyle/setRequestPromotedOngoing 存在 +
     * canPostPromotedNotifications()==true + 通知可用；Live Updates 通知能否正常 post 在
     * updateNotification() 里验证，post 失败会把本判定置 false 并回退到自绘岛。
     */
    private boolean systemIslandUsable() {
        if (systemIslandUsable != null) return systemIslandUsable.booleanValue();
        boolean ok = Build.VERSION.SDK_INT >= 36 && hasLiveUpdatesApi() && hasPromotedApi();
        if (ok && nm != null && Build.VERSION.SDK_INT >= 24) {
            try {
                if (!nm.areNotificationsEnabled()) ok = false;
            } catch (Throwable ignored) {
            }
        }
        if (ok) {
            try {
                Method m = NotificationManager.class.getMethod("canPostPromotedNotifications");
                Object r = m.invoke(nm);
                ok = (r instanceof Boolean) && ((Boolean) r).booleanValue();
            } catch (Throwable ignored) {
                ok = false;
            }
        }
        systemIslandUsable = Boolean.valueOf(ok);
        log("display mode: systemIslandUsable=" + ok + " (sdk=" + Build.VERSION.SDK_INT
                + ", liveUpdatesApi=" + hasLiveUpdatesApi() + ", promotedApi=" + hasPromotedApi()
                + ", overlayAllowed=" + overlayAllowed + ")");
        return ok;
    }

    /** 诊断用：读系统已发布通知的 flags，判断 Live Updates 是否被提升进了原生岛（不控制显示通道）。 */
    private void refreshNativeActive() {
        boolean promoted = false;
        try {
            if (nm != null && Build.VERSION.SDK_INT >= 36 && visible && !STATE_IDLE.equals(state)) {
                android.service.notification.StatusBarNotification[] list = nm.getActiveNotifications();
                if (list != null) {
                    for (android.service.notification.StatusBarNotification sbn : list) {
                        if (sbn != null && sbn.getId() == NOTIF_ID
                                && app.getPackageName().equals(sbn.getPackageName())) {
                            promoted = (sbn.getNotification().flags & 0x00040000) != 0;
                            break;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        if (promoted && !nativeActive) {
            nativeActive = true;
            if (!nativeLogged) {
                nativeLogged = true;
                log("native island promoted (FLAG_PROMOTED_ONGOING) [diagnostic]");
            }
        } else if (!promoted && nativeActive) {
            nativeActive = false;
            log("native island demoted (FLAG_PROMOTED_ONGOING cleared) [diagnostic]");
        }
    }

    /** 测试/诊断用：当前可见状态。 */
    public String describeState() {
        return "state=" + state + " visible=" + visible + " expanded=" + expanded
                + " attached=" + attached + " overlayAllowed=" + overlayAllowed
                + " hiding=" + hiding + " systemIslandUsable=" + systemIslandUsable
                + " nativeActive=" + nativeActive;
    }

    // ---------------------------------------------------------------- overlay

    private int topOffset() {
        int top = 0;
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                WindowMetrics metrics = wm.getCurrentWindowMetrics();
                WindowInsets insets = metrics.getWindowInsets();
                android.graphics.Insets si = insets.getInsetsIgnoringVisibility(
                        WindowInsets.Type.statusBars() | WindowInsets.Type.displayCutout());
                top = Math.max(si.top, 0);
            } else if (Build.VERSION.SDK_INT >= 28) {
                DisplayCutout cutout = wm.getDefaultDisplay().getCutout();
                if (cutout != null) top = cutout.getSafeInsetTop();
            }
        } catch (Throwable ignored) {
        }
        top = Math.max(top, statusBarHeight());
        return top + Math.round(dp(6));
    }

    private int statusBarHeight() {
        int id = app.getResources().getIdentifier("status_bar_height", "dimen", "android");
        if (id > 0) {
            try {
                return app.getResources().getDimensionPixelSize(id);
            } catch (Throwable ignored) {
            }
        }
        return Math.round(24 * density);
    }

    private int overlayType() {
        if (Build.VERSION.SDK_INT >= 26) {
            return WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
        }
        legacyOverlayLogged = true;
        return WindowManager.LayoutParams.TYPE_PHONE;
    }

    private int expandedWidth() {
        int max = Math.round(dp(372));
        int avail = screenWidth - Math.round(dp(28));
        return Math.max(Math.round(dp(240)), Math.min(max, avail));
    }

    private void attachOverlay() {
        if (attached || systemIslandUsable()) return;
        if (!canDrawOverlay()) {
            overlayAllowed = false;
            return;
        }
        try {
            if (view == null) {
                view = new IslandView(app);
                view.setClickable(true);
                view.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        onIslandClick();
                    }
                });
            }
            int w = view.currentWidth() > 0 ? Math.round(view.currentWidth()) : view.collapsedWidth();
            int h = view.currentHeight() > 0 ? Math.round(view.currentHeight()) : Math.round(dp(40));
            WindowManager.LayoutParams p = new WindowManager.LayoutParams(
                    Math.max(1, w), Math.max(1, h), overlayType(),
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    android.graphics.PixelFormat.TRANSLUCENT);
            p.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
            p.x = 0;
            p.y = topOffset();
            wm.addView(view, p);
            lp = p;
            attached = true;
            overlayAllowed = true;
            view.resetSizes(view.collapsedWidth(), Math.round(dp(40)), Math.round(dp(20)));
            view.setTargets(expanded, hiding);
            log("overlay attached type=" + p.type + " y=" + p.y + " expandedW=" + expandedWidth());
        } catch (Throwable t) {
            attached = false;
            overlayAllowed = false;
            log("overlay attach failed: " + t);
            notifyOverlayFailureOnce(t);
        }
    }

    private void detachOverlay() {
        if (view != null && attached) {
            try {
                wm.removeViewImmediate(view);
            } catch (Throwable ignored) {
            }
        }
        attached = false;
        lp = null;
        if (!visible) {
            view = null;
        }
    }

    private void syncWindowSize() {
        if (!attached || view == null || lp == null) return;
        int w = Math.max(1, Math.round(view.currentWidth()));
        int h = Math.max(1, Math.round(view.currentHeight()));
        if (lp.width != w || lp.height != h) {
            lp.width = w;
            lp.height = h;
            try {
                wm.updateViewLayout(view, lp);
            } catch (Throwable ignored) {
            }
        }
    }

    private void onIslandClick() {
        try {
            PendingIntent pi = buildLaunchIntent();
            if (pi != null) pi.send();
        } catch (Throwable t) {
            try {
                Intent li = new Intent();
                li.setClassName(app.getPackageName(), app.getPackageName() + ".MainActivity");
                li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                app.startActivity(li);
            } catch (Throwable t2) {
                log("click launch failed: " + t2);
            }
        }
        if (visible && !STATE_DONE.equals(state) && !STATE_ERROR.equals(state)) {
            expanded = false;
            collapseAt = 0;
            applyTargets();
        }
    }

    private PendingIntent buildLaunchIntent() {
        try {
            Intent li = app.getPackageManager().getLaunchIntentForPackage(app.getPackageName());
            if (li == null) {
                li = new Intent();
                li.setClassName(app.getPackageName(), "com.dsh.android.MainActivity");
            }
            li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
            return PendingIntent.getActivity(app, 1001, li, flags);
        } catch (Throwable t) {
            log("pending intent failed: " + t);
            return null;
        }
    }

    // ------------------------------------------------------------ notification

    private void ensureChannel() {
        if (Build.VERSION.SDK_INT < 26 || nm == null) return;
        try {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "工作状态",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("DSH 灵动岛/胶囊的常驻状态通知与 Android 16 Live Updates");
            ch.setShowBadge(false);
            ch.setSound(null, null);
            ch.enableVibration(false);
            ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
            nm.createNotificationChannel(ch);
        } catch (Throwable t) {
            Log.w(TAG, "channel failed", t);
        }
    }

    private int smallIconRes() {
        int id = app.getResources().getIdentifier("ic_island_whale", "drawable", app.getPackageName());
        if (id > 0) return id;
        return android.R.drawable.stat_notify_sync;
    }

    private static String formatElapsed(long ms) {
        long total = Math.max(0L, ms) / 1000L;
        long m = total / 60L;
        long s = total % 60L;
        return String.format(Locale.US, "%02d:%02d", m, s);
    }

    private String titleText(long now) {
        if (STATE_IDLE.equals(state)) return "";
        String timer = formatElapsed(now - startedAt);
        return label + " · " + timer;
    }

    private boolean isActiveState() {
        return STATE_THINKING.equals(state) || STATE_TOOL.equals(state) || STATE_RECONNECTING.equals(state);
    }

    private static Object invokeOptional(Object target, String name, Class<?>[] types, Object... args) {
        try {
            Method m = target.getClass().getMethod(name, types);
            return m.invoke(target, args);
        } catch (Throwable t) {
            return null;
        }
    }

    private boolean hasLiveUpdatesApi() {
        if (liveUpdatesAvailable != null) return liveUpdatesAvailable;
        boolean ok = false;
        if (Build.VERSION.SDK_INT >= 36) {
            try {
                Class.forName("android.app.Notification$ProgressStyle");
                ok = true;
            } catch (Throwable t) {
                log("ProgressStyle missing: " + t);
            }
        }
        liveUpdatesAvailable = ok;
        return ok;
    }

    private boolean hasPromotedApi() {
        if (promotedApiAvailable != null) return promotedApiAvailable;
        boolean ok = false;
        try {
            Notification.Builder.class.getMethod("setRequestPromotedOngoing", boolean.class);
            Notification.Builder.class.getMethod("setShortCriticalText", String.class);
            ok = true;
        } catch (Throwable ignored) {
        }
        promotedApiAvailable = ok;
        return ok;
    }

    private Notification buildNotification(long now) {
        int smallIcon = smallIconRes();
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            b = new Notification.Builder(app, CHANNEL_ID);
        } else {
            b = new Notification.Builder(app);
        }
        boolean active = isActiveState();
        String title = titleText(now);
        String text = detail.isEmpty() ? defaultDetail(state) : detail;
        b.setSmallIcon(smallIcon)
                .setContentTitle(title)
                .setContentText(text)
                // 可见期间（含 done/error）保持 ongoing，系统岛才能持续用 Live Updates 显示
                // 完成/出错态；通知在 hideAt 时由 beginHide()/hideAll() 取消。
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_PROGRESS)
                .setColor(STATE_ERROR.equals(state) ? 0xFFFF7C7C
                        : (STATE_DONE.equals(state) ? 0xFF7FE3A8 : 0xFFA9C6FF))
                .setVisibility(Notification.VISIBILITY_PUBLIC);
        PendingIntent pi = buildLaunchIntent();
        if (pi != null) b.setContentIntent(pi);

        boolean live = hasLiveUpdatesApi();
        if (live) {
            try {
                Class<?> psClass = Class.forName("android.app.Notification$ProgressStyle");
                Object ps = psClass.getDeclaredConstructor().newInstance();
                Class<?> segClass = Class.forName("android.app.Notification$ProgressStyle$Segment");
                Object seg = segClass.getConstructor(int.class).newInstance(100);
                int color = STATE_ERROR.equals(state) ? 0xFFFF7C7C
                        : (STATE_DONE.equals(state) ? 0xFF7FE3A8 : 0xFFA9C6FF);
                invokeOptional(seg, "setColor", new Class<?>[]{int.class}, color);
                List<Object> segs = new ArrayList<Object>();
                segs.add(seg);
                invokeOptional(ps, "setProgressSegments", new Class<?>[]{List.class}, segs);
                int progress = STATE_DONE.equals(state) || STATE_ERROR.equals(state)
                        ? 100 : (int) Math.min(94L, 6L + (now - startedAt) / 1000L);
                invokeOptional(ps, "setProgress", new Class<?>[]{int.class}, progress);
                if (active) {
                    invokeOptional(ps, "setProgressIndeterminate", new Class<?>[]{boolean.class}, true);
                }
                b.setStyle((Notification.Style) ps);
                String chip = active ? formatElapsed(now - startedAt)
                        : (STATE_DONE.equals(state) ? "完成" : "出错");
                invokeOptional(b, "setShortCriticalText", new Class<?>[]{String.class}, chip);
                // done/error 也请求提升，交给系统岛显示，不再降级到自绘胶囊。
                invokeOptional(b, "setRequestPromotedOngoing", new Class<?>[]{boolean.class}, true);
            } catch (Throwable t) {
                if (!notifLogged) {
                    notifLogged = true;
                    log("ProgressStyle reflection failed: " + t);
                }
                if (!active) b.setProgress(100, 100, false);
                else b.setProgress(0, 0, true);
            }
        } else if (active) {
            if (Build.VERSION.SDK_INT >= 36) b.setProgress(0, 0, true);
        } else if (STATE_DONE.equals(state) || STATE_ERROR.equals(state)) {
            if (Build.VERSION.SDK_INT >= 36) b.setProgress(100, 100, false);
        }
        return b.build();
    }

    private void updateNotification() {
        if (nm == null) return;
        if (!visible || STATE_IDLE.equals(state)) {
            if (!lastNotifKey.isEmpty()) {
                nm.cancel(NOTIF_ID);
                lastNotifKey = "";
            }
            return;
        }
        long now = SystemClock.uptimeMillis();
        if (systemIslandUsable()) {
            if (postNotification(now)) {
                refreshNativeActive(); // 仅诊断日志
                return;
            }
            // Live Updates 通知实际 post 失败：系统岛不可用，落回自绘/普通通知。
            systemIslandUsable = Boolean.FALSE;
            log("live-update notification post failed: system island unavailable, falling back");
        }
        if (overlayAllowed) {
            // 兜底：自绘 HyperOS 悬浮胶囊（不需要状态通知）。
            if (!lastNotifKey.isEmpty()) {
                nm.cancel(NOTIF_ID);
                lastNotifKey = "";
            }
            return;
        }
        // 既无系统岛也无悬浮窗：普通通知兜底。
        postNotification(now);
    }

    /** 发/更新状态通知；返回是否 post 成功。 */
    private boolean postNotification(long now) {
        try {
            Notification n = buildNotification(now);
            nm.notify(NOTIF_ID, n);
            String key = state + "|" + (int) ((now - startedAt) / 1000L) + "|" + detail;
            if (!key.equals(lastNotifKey)) {
                lastNotifKey = key;
                if (Build.VERSION.SDK_INT >= 36 && !notifLogged) {
                    notifLogged = true;
                    Boolean promoted = null;
                    try {
                        Method m = NotificationManager.class.getMethod("canPostPromotedNotifications");
                        Object r = m.invoke(nm);
                        if (r instanceof Boolean) promoted = (Boolean) r;
                    } catch (Throwable ignored) {
                    }
                    int flags = n.flags;
                    log("live-update notification posted: hasPromotedApi=" + hasPromotedApi()
                            + " canPostPromoted=" + promoted
                            + " FLAG_PROMOTED_ONGOING=" + ((flags & 0x00040000) != 0)
                            + " flags=0x" + Integer.toHexString(flags));
                }
            }
            return true;
        } catch (Throwable t) {
            if (!notifLogged) {
                notifLogged = true;
                log("notify failed: " + t);
            }
            return false;
        }
    }

    private void notifyOverlayFailureOnce(Throwable t) {
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(app)) {
            // 正常降级：通知仍然会显示。
            return;
        }
        try {
            Toast.makeText(app, "悬浮岛不可用：" + t, Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------------- log

    private void log(String message) {
        Log.i(TAG, message);
        try {
            File f = new File(app.getFilesDir(), "island.log");
            if (f.length() > 96 * 1024) {
                // 简单轮转，避免无限增长。
                File old = new File(app.getFilesDir(), "island.log.1");
                if (old.exists()) old.delete();
                f.renameTo(old);
            }
            FileOutputStream out = new FileOutputStream(f, true);
            try {
                String line = String.format(Locale.US, "%tF %tT.%tL %s%n",
                        System.currentTimeMillis(), System.currentTimeMillis(),
                        System.currentTimeMillis(), message);
                out.write(line.getBytes("UTF-8"));
            } finally {
                out.close();
            }
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------- self view

    /** 自绘胶囊/展开面板。所有尺寸、圆角、文字、进度条都按 spring 插值后的当前值绘制。 */
    private final class IslandView extends View {
        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint titlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint detailPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final Paint barBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint barFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint iconStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint iconGlow = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint iconBg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint iconRing = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path whalePath = buildWhalePath();

        private final float collapsedH = dp(40f);
        private final float expandedH = dp(98f);

        private float curW;
        private float curH;
        private float curR;
        private float velW;
        private float velH;
        private float velR;
        private float targetW;
        private float targetH;
        private float targetR;
        private float alpha = 1f;
        private boolean hiddenTarget;
        private long lastFrameNanos;
        private long stateChangedAt;
        private String animState = STATE_THINKING;

        IslandView(Context context) {
            super(context);
            setBackgroundColor(Color.TRANSPARENT);
            bgPaint.setStyle(Paint.Style.FILL);
            borderPaint.setStyle(Paint.Style.STROKE);
            borderPaint.setStrokeWidth(dp(1f));
            borderPaint.setColor(0x26FFFFFF);
            titlePaint.setColor(0xFFFFFFFF);
            titlePaint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
            detailPaint.setColor(0xFFD0D3DA);
            barBgPaint.setColor(0x2EFFFFFF);
            barFillPaint.setColor(0xFFB6CEFF);
            iconStroke.setStyle(Paint.Style.STROKE);
            iconStroke.setStrokeCap(Paint.Cap.ROUND);
            iconStroke.setStrokeJoin(Paint.Join.ROUND);
            iconStroke.setColor(0xFFA9C6FF);
            iconStroke.setStrokeWidth(2.6f);
            iconGlow.setStyle(Paint.Style.STROKE);
            iconGlow.setStrokeCap(Paint.Cap.ROUND);
            iconGlow.setStrokeJoin(Paint.Join.ROUND);
            iconGlow.setColor(0x33A9C6FF);
            iconGlow.setStrokeWidth(5.2f);
            iconBg.setStyle(Paint.Style.FILL);
            iconRing.setStyle(Paint.Style.STROKE);
            iconRing.setStrokeWidth(dp(1f));
            iconRing.setColor(0x4DA9C6FF);
            dotPaint.setStyle(Paint.Style.FILL);
            curW = collapsedWidth();
            curH = collapsedH;
            curR = collapsedH / 2f;
            targetW = curW;
            targetH = curH;
            targetR = curR;
            stateChangedAt = SystemClock.uptimeMillis();
        }

        int collapsedWidth() {
            titlePaint.setTextSize(sp(14.5f));
            String sample = label.isEmpty() ? "正在干活" : label;
            float tw = titlePaint.measureText(sample + " · 00:00");
            return Math.round(dp(14f) * 2f + dp(25f) + dp(8f) + tw);
        }

        float currentWidth() {
            return curW;
        }

        float currentHeight() {
            return curH;
        }

        void resetSizes(float w, float h, float r) {
            curW = w;
            curH = h;
            curR = r;
            velW = 0;
            velH = 0;
            velR = 0;
            targetW = w;
            targetH = h;
            targetR = r;
            alpha = 1f;
        }

        void setTargets(boolean expand, boolean hide) {
            hiddenTarget = hide;
            if (hide) {
                targetW = dp(26f);
                targetH = dp(3f);
                targetR = dp(1.5f);
                return;
            }
            if (expand) {
                targetW = expandedWidth();
                targetH = expandedH;
                targetR = dp(30f);
            } else {
                targetW = collapsedWidth();
                targetH = collapsedH;
                targetR = collapsedH / 2f;
            }
        }

        boolean isSettled() {
            return Math.abs(curW - targetW) < 0.6f && Math.abs(curH - targetH) < 0.6f
                    && Math.abs(velW) < 4f && Math.abs(velH) < 4f;
        }

        private float sp(float value) {
            return value * getResources().getDisplayMetrics().scaledDensity;
        }

        void step(long now) {
            long nanos = now * 1000000L;
            float dt = lastFrameNanos == 0 ? 0.016f : (nanos - lastFrameNanos) / 1e9f;
            lastFrameNanos = nanos;
            if (dt <= 0f) dt = 0.016f;
            if (dt > 0.05f) dt = 0.05f;
            float[] w = {curW, velW};
            float[] h = {curH, velH};
            float[] r = {curR, velR};
            spring(w, targetW, dt, 520f, 0.82f);
            spring(h, targetH, dt, 480f, 0.78f);
            spring(r, targetR, dt, 520f, 0.72f);
            curW = w[0];
            velW = w[1];
            curH = Math.max(0f, h[0]);
            velH = h[1];
            curR = Math.max(0f, r[0]);
            velR = r[1];
            if (hiddenTarget) {
                alpha = Math.max(0f, alpha - dt * 4f);
            } else {
                alpha = Math.min(1f, alpha + dt * 6f);
            }
        }

        private void spring(float[] v, float target, float dt, float stiffness, float dampingRatio) {
            float c = 2f * dampingRatio * (float) Math.sqrt(stiffness);
            int steps = Math.max(1, (int) Math.ceil(dt / 0.008f));
            float h = dt / steps;
            for (int i = 0; i < steps; i++) {
                float a = -stiffness * (v[0] - target) - c * v[1];
                v[1] += a * h;
                v[0] += v[1] * h;
            }
            if (Math.abs(v[0] - target) < 0.35f && Math.abs(v[1]) < 2f) {
                v[0] = target;
                v[1] = 0f;
            }
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            setMeasuredDimension(Math.max(1, Math.round(curW)), Math.max(1, Math.round(curH)));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            long now = SystemClock.uptimeMillis();
            if (!state.equals(animState)) {
                animState = state;
                stateChangedAt = now;
            }
            float w = Math.max(1f, curW);
            float h = Math.max(1f, curH);
            float e = clamp((h - collapsedH) / (expandedH - collapsedH), 0f, 1f);
            int save = canvas.save();
            canvas.scale(alpha, alpha, w / 2f, h / 2f);

            // 背景：收起态纯黑一点，展开态深灰半透明（参考图 2）。
            int bgCollapsed = 0xF20A0B0E;
            int bgExpanded = 0xE61C1D22;
            bgPaint.setColor(blend(bgCollapsed, bgExpanded, e));
            float radius = Math.min(curR, Math.min(w, h) / 2f);
            canvas.drawRoundRect(0f, 0f, w, h, radius, radius, bgPaint);
            if (e > 0.05f) {
                borderPaint.setAlpha((int) (38 * e));
                canvas.drawRoundRect(dp(0.5f), dp(0.5f), w - dp(0.5f), h - dp(0.5f),
                        radius, radius, borderPaint);
            }

            // 图标几何：收起态在左 26dp，展开态大圆 38dp。
            float iconX = lerp(dp(26f), dp(38f), e);
            float iconY = lerp(h * 0.5f, dp(43f), e);
            float iconR = lerp(dp(12.5f), dp(19f), e);
            drawWhaleIcon(canvas, iconX, iconY, iconR, now);

            // 标题：收起态垂直居中；展开态在左上。
            float titleSize = lerp(sp(14.5f), sp(16.5f), e);
            titlePaint.setTextSize(titleSize);
            float tx = lerp(dp(46f), dp(68f), e);
            Rect tb = new Rect();
            Paint.FontMetrics fm = titlePaint.getFontMetrics();
            String title = titleText(now);
            titlePaint.getTextBounds(title, 0, title.length(), tb);
            float collapsedBaseline = h * 0.5f - (fm.ascent + fm.descent) / 2f;
            float expandedBaseline = dp(40f);
            float ty = lerp(collapsedBaseline, expandedBaseline, e);
            canvas.drawText(title, tx, ty, titlePaint);

            // 展开态：第二行 + 进度条 + 右上角 pulsing dot。
            float detailAlpha = clamp((e - 0.30f) / 0.55f, 0f, 1f);
            if (detailAlpha > 0.01f) {
                detailPaint.setTextSize(sp(13f));
                detailPaint.setAlpha((int) (255 * detailAlpha));
                float maxW = Math.max(dp(40f), w - dp(68f) - dp(18f));
                CharSequence shown = TextUtils.ellipsize(detail, detailPaint, maxW, TextUtils.TruncateAt.END);
                canvas.drawText(shown.toString(), dp(68f), dp(62f), detailPaint);

                // 进度条
                float barLeft = dp(16f);
                float barRight = w - dp(16f);
                float barH = dp(3.5f);
                float barTop = h - dp(16f);
                barBgPaint.setAlpha((int) (74 * detailAlpha));
                canvas.drawRoundRect(barLeft, barTop, barRight, barTop + barH, barH / 2f, barH / 2f, barBgPaint);
                drawProgress(canvas, barLeft, barTop, barRight, barH, detailAlpha, now);
            }
            canvas.restoreToCount(save);
        }

        private void drawProgress(Canvas canvas, float left, float top, float right, float h, float alpha, long now) {
            float width = Math.max(0f, right - left);
            if (width < 4f) return;
            float frac;
            int color;
            if (STATE_DONE.equals(state)) {
                frac = 1f;
                color = 0xFF7FE3A8;
            } else if (STATE_ERROR.equals(state)) {
                frac = 1f;
                color = 0xFFFF7C7C;
            } else if (STATE_RECONNECTING.equals(state)) {
                double t = (now - stateChangedAt) / 1000.0;
                float cycle = (float) (0.5 - 0.5 * Math.cos(t * 2.2));
                float seg = Math.max(dp(24f), width * 0.22f);
                float x = (width - seg) * cycle;
                barFillPaint.setColor(0xFFA9C6FF);
                barFillPaint.setAlpha((int) (255 * alpha));
                canvas.drawRoundRect(left + x, top, left + x + seg, top + h, h / 2f, h / 2f, barFillPaint);
                return;
            } else {
                long elapsed = Math.max(0L, now - startedAt);
                frac = 0.08f + 0.84f * Math.min(1f, elapsed / 90000f);
                color = STATE_TOOL.equals(state) ? 0xFFFFC46B : 0xFFA9C6FF;
            }
            float fillW = Math.max(dp(8f), width * frac);
            barFillPaint.setColor(color);
            barFillPaint.setAlpha((int) (255 * alpha));
            canvas.drawRoundRect(left, top, left + fillW, top + h, h / 2f, h / 2f, barFillPaint);
            if (isActiveState()) {
                // 进度条末端一颗呼吸亮点（等价参考图左端的小白条）。
                double t = now / 1000.0;
                float pulse = 0.72f + 0.28f * (float) Math.sin(t * Math.PI * 1.4);
                dotPaint.setColor(0xFFFFFFFF);
                dotPaint.setAlpha((int) (235 * alpha * pulse));
                float dotW = dp(14f) * pulse;
                float dx = Math.max(left, Math.min(right - dotW, left + fillW - dotW / 2f));
                canvas.drawRoundRect(dx - dotW / 2f, top - h * 0.15f, dx + dotW / 2f, top + h * 1.15f,
                        h, h, dotPaint);
            }
        }

        private void drawWhaleIcon(Canvas canvas, float cx, float cy, float r, long now) {
            // 深蓝圆形底 + 浅蓝描边鲸尾（按附件 78x73 图标描的 path，视口 46x46）。
            LinearGradient grad = new LinearGradient(cx - r, cy - r, cx + r, cy + r,
                    0xFF1B2946, 0xFF0A0F1B, Shader.TileMode.CLAMP);
            iconBg.setShader(grad);
            canvas.drawCircle(cx, cy, r, iconBg);
            canvas.drawCircle(cx, cy, r, iconRing);

            // 不旋转整条尾巴（参考图 78x73 是竖直姿态）：只做整体缩放呼吸 1.0↔1.04
            // 与尾鳍亮度脉动；state 不同只改节奏。
            double t = ((now - stateChangedAt) % 100000L) / 1000.0;
            double base = (stateChangedAt % 1000L) / 1000.0;
            double phase = ((t + base) * Math.PI * 2.0) / breathPeriodSeconds();
            float breathe = 1f + 0.04f * (float) (0.5 - 0.5 * Math.cos(phase)); // 1.0 ↔ 1.04
            float pulse = (float) (0.5 + 0.5 * Math.sin(phase));               // 0..1
            float s = r * 1.34f / 35f * breathe;
            int save = canvas.save();
            canvas.translate(cx, cy);
            canvas.scale(s, s);
            // 校正后的鲸尾 path 的 bbox 已精确居中于 46x46 视口 (23,23)（-15° 反向旋转
            // 校正后重定心，尾柄竖直、左右尾鳍水平对称）；把视口中心对到圆心。
            canvas.translate(-23f, -23f);
            iconGlow.setAlpha((int) (255f * (0.20f + 0.16f * pulse)));
            iconStroke.setAlpha((int) (255f * (0.86f + 0.14f * pulse)));
            canvas.drawPath(whalePath, iconGlow);
            canvas.drawPath(whalePath, iconStroke);
            canvas.restoreToCount(save);
        }

        /** 呼吸周期（秒）：thinking 1.2s，其它状态只改节奏，不改变姿态。 */
        private float breathPeriodSeconds() {
            if (STATE_TOOL.equals(state)) return 0.9f;
            if (STATE_RECONNECTING.equals(state)) return 0.7f;
            if (STATE_ERROR.equals(state)) return 0.55f;
            if (STATE_DONE.equals(state)) return 1.35f;
            return 1.2f; // thinking / 默认
        }
    }

    // ------------------------------------------------------------- icon path

    /**
     * 鲸鱼尾巴矢量轮廓，与 notification small icon 的 ic_island_whale.xml 同一份坐标：
     * 按附件 78x73 参考图重描，相对旧 path 绕 bbox 中心反向旋转 15° 并把 bbox 精确居中
     * 到 46x46 视口 (23,23)（尾柄竖直、左右尾鳍水平对称、不旋转）。
     */
    private static Path buildWhalePath() {
        Path p = new Path();
        p.moveTo(6.22f, 7.64f);
        p.cubicTo(10.6f, 8.54f, 16.46f, 11.11f, 20.75f, 13.59f);
        p.cubicTo(26.32f, 13.13f, 33.69f, 11.67f, 39.78f, 13.14f);
        p.cubicTo(37.27f, 15.37f, 35.64f, 18.91f, 30.56f, 21.21f);
        p.cubicTo(27.81f, 22.56f, 25.55f, 23.79f, 24.95f, 25.4f);
        p.lineTo(27.8f, 36.03f);
        p.moveTo(6.22f, 7.64f);
        p.cubicTo(6.16f, 12.84f, 9.71f, 17.58f, 13.96f, 21.1f);
        p.cubicTo(16.67f, 23.48f, 18.73f, 25f, 19.38f, 25.86f);
        p.cubicTo(18.22f, 29.27f, 17.33f, 33.66f, 19.1f, 38.36f);
        return p;
    }

    private static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }

    private static int blend(int c1, int c2, float t) {
        int a = (int) lerp((c1 >>> 24) & 0xFF, (c2 >>> 24) & 0xFF, t);
        int r = (int) lerp((c1 >> 16) & 0xFF, (c2 >> 16) & 0xFF, t);
        int g = (int) lerp((c1 >> 8) & 0xFF, (c2 >> 8) & 0xFF, t);
        int b = (int) lerp(c1 & 0xFF, c2 & 0xFF, t);
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    // ----------------------------------------------------------- native probe

    /** 一小段直接给人看的原生能力摘要（写日志/测试报告用）。 */
    public static String probeCapabilities(Context context) {
        StringBuilder sb = new StringBuilder();
        sb.append("sdk=").append(Build.VERSION.SDK_INT)
                .append(" device=").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" overlay=").append(safeCanDrawOverlay(context));
        sb.append(" liveUpdates=").append(classPresent("android.app.Notification$ProgressStyle"));
        sb.append(" shortCritical=").append(methodPresent(Notification.Builder.class, "setShortCriticalText", String.class));
        sb.append(" requestPromoted=").append(methodPresent(Notification.Builder.class, "setRequestPromotedOngoing", boolean.class));
        sb.append(" canPostPromoted=").append(canPostPromoted(context));
        sb.append(" miuiManager=").append(classPresent("miui.dynamicisland.DynamicIslandManager"));
        sb.append(" miuiService=").append(classPresent("miui.dynamicisland.IDynamicIslandService"));
        return sb.toString();
    }

    private static boolean safeCanDrawOverlay(Context context) {
        try {
            return Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(context);
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean classPresent(String name) {
        try {
            Class.forName(name);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean methodPresent(Class<?> cls, String name, Class<?>... types) {
        try {
            cls.getMethod(name, types);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static String canPostPromoted(Context context) {
        try {
            NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            Method m = NotificationManager.class.getMethod("canPostPromotedNotifications");
            return String.valueOf(m.invoke(manager));
        } catch (Throwable t) {
            return "n/a(" + t.getClass().getSimpleName() + ")";
        }
    }

    /**
     * 探测 HyperOS 4 的动态岛系统服务有没有第三方可用入口。
     * 只读反射：列类/方法签名，尝试 ServiceManager.getService("dynamic_island") 与
     * IDynamicIslandService$Stub.asInterface，不调用任何会改系统状态的方法。
     */
    public static String probeHyperOsIsland(Context context) {
        StringBuilder sb = new StringBuilder();
        sb.append("== probeHyperOsIsland ==\n");
        sb.append(probeCapabilities(context)).append('\n');
        String[] classes = {
                "miui.dynamicisland.IDynamicIslandService",
                "miui.dynamicisland.IDynamicIslandService$Stub",
                "miui.dynamicisland.IDynamicIslandService$Stub$Proxy",
                "miui.dynamicisland.IDynamicIslandListener",
                "miui.dynamicisland.DynamicIslandManager",
                "miui.dynamicisland.DynamicIslandData",
        };
        for (String name : classes) {
            sb.append("-- class ").append(name).append('\n');
            try {
                Class<?> c = Class.forName(name);
                sb.append("   loader=").append(c.getClassLoader()).append('\n');
                for (Constructor<?> k : c.getDeclaredConstructors()) {
                    sb.append("   ctor ").append(Modifier.toString(k.getModifiers())).append(' ')
                            .append(k.getName()).append(Arrays.toString(k.getParameterTypes())).append('\n');
                }
                for (Field f : c.getDeclaredFields()) {
                    sb.append("   field ").append(Modifier.toString(f.getModifiers())).append(' ')
                            .append(f.getType().getSimpleName()).append(' ').append(f.getName()).append('\n');
                }
                for (Method m : c.getDeclaredMethods()) {
                    sb.append("   method ").append(Modifier.toString(m.getModifiers())).append(' ')
                            .append(m.getReturnType().getSimpleName()).append(' ').append(m.getName())
                            .append(Arrays.toString(m.getParameterTypes())).append('\n');
                }
            } catch (Throwable t) {
                sb.append("   unavailable: ").append(t).append('\n');
            }
        }
        sb.append("-- service manager\n");
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            Method get = sm.getMethod("getService", String.class);
            Object binder = get.invoke(null, "dynamic_island");
            sb.append("   getService(dynamic_island)=").append(binder == null ? "null" : binder.toString()).append('\n');
            if (binder != null) {
                try {
                    Method desc = binder.getClass().getMethod("getInterfaceDescriptor");
                    sb.append("   descriptor=").append(desc.invoke(binder)).append('\n');
                } catch (Throwable t) {
                    sb.append("   descriptor via IBinder reflection failed: ").append(t).append('\n');
                }
                try {
                    Class<?> stub = Class.forName("miui.dynamicisland.IDynamicIslandService$Stub");
                    Method asInterface = stub.getMethod("asInterface",
                            Class.forName("android.os.IBinder"));
                    Object svc = asInterface.invoke(null, binder);
                    sb.append("   asInterface=").append(svc == null ? "null" : svc.getClass().getName()).append('\n');
                } catch (Throwable t) {
                    sb.append("   asInterface failed: ").append(t).append('\n');
                }
            }
        } catch (Throwable t) {
            sb.append("   ServiceManager reflection failed: ").append(t).append('\n');
        }
        sb.append("-- DynamicIslandManager entry points\n");
        try {
            Class<?> c = Class.forName("miui.dynamicisland.DynamicIslandManager");
            for (Method m : c.getDeclaredMethods()) {
                if (!Modifier.isStatic(m.getModifiers()) || m.getParameterCount() != 0) continue;
                try {
                    m.setAccessible(true);
                    Object r = m.invoke(null);
                    sb.append("   ").append(m.getName()).append("() -> ").append(r).append('\n');
                } catch (Throwable t) {
                    sb.append("   ").append(m.getName()).append("() threw ")
                            .append(t.getCause() != null ? t.getCause() : t).append('\n');
                }
            }
        } catch (Throwable t) {
            sb.append("   DynamicIslandManager unavailable: ").append(t).append('\n');
        }
        return sb.toString();
    }
}
