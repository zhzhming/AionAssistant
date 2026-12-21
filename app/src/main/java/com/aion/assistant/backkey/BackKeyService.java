package com.aion.assistant.backkey;

import android.animation.ValueAnimator;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.TypedValue;
import android.view.Display;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 悬浮返回键前台服务。
 *
 * 作用：给没有实体/虚拟返回键的车机加一个常驻的悬浮球，点一下 = 发送系统 BACK 键
 * （实际注入由 {@link BackKey#performBackAsync(Context, BackKey.Callback)} 在后台线程完成，
 * 结果回主线程提示）；按住可拖动位置。
 *
 * 实现要点（参考本项目 daynight/LampObserverService.java 的前台服务写法）：
 *  1. Android 8.0+ 后台服务限制：必须 startForegroundService() 启动 + 服务创建后 5 秒内
 *     startForeground()，这里用低优先级 NotificationChannel 发常驻通知；
 *  2. 悬浮窗权限 SYSTEM_ALERT_WINDOW：窗口类型 API 26+ 用 TYPE_APPLICATION_OVERLAY，
 *     以下用 TYPE_PHONE；运行时用 Settings.canDrawOverlays() 检查，
 *     没授权时先试 `appops set <pkg> SYSTEM_ALERT_WINDOW allow` 自动授权
 *     （uid 1000 system app 可能持有 MANAGE_APP_OPS_MODES），仍然失败才 Toast + 跳授权页 + 自停；
 *  3. 触摸：ACTION_DOWN 记原始坐标，ACTION_MOVE 超过 touchSlop 视为拖动（更新 x/y 并
 *     updateViewLayout），ACTION_UP 时若没拖动过 → 触发返回；拖动过 → 只保存位置不返回；
 *  4. START_STICKY：被系统杀掉后自动重建（重建时仍会检查开关，关掉就不再显示）。
 *
 * 本类不依赖任何第三方库，只使用 Android Framework API。
 */
public class BackKeyService extends Service {

    private static final String TAG = "BackKeyService";

    /** 通知渠道（低优先级，仅保留前台服务所必需） */
    private static final String CHANNEL_ID = "aion_backkey_channel";
    private static final CharSequence CHANNEL_NAME = "悬浮返回键";
    private static final int NOTIFICATION_ID = 20261222;

    /** 悬浮球直径：64dp（v0.3.6：立体玻璃球，参考车机语音助手唤醒按钮） */
    private static final int BUTTON_SIZE_DP = 64;
    /** 默认纵向位置（px）：配置值 y=600 */
    private static final int DEFAULT_Y = 600;
    /** 贴右侧时离屏幕边缘的留白：8dp */
    private static final int EDGE_MARGIN_DP = 8;
    /** 悬浮球背景：白色 95% 不透明（iOS 风白圆钮） */
    private static final int BUTTON_COLOR = 0xF2FFFFFF;
    /** 悬浮球描边：淡灰，让白球在浅色底上也看得清 */
    private static final int BUTTON_STROKE_COLOR = 0x33000000;
    /** 按钮文字颜色：白色（在彩色玻璃球上） */
    private static final int BUTTON_TEXT_COLOR = 0xFFFFFFFF;
    /** 按钮符号：‹（U+2039，iOS 风格 chevron），用 Unicode 转义避免源文件编码问题 */
    private static final String BACK_SYMBOL = "\u2039";
    /** 符号字号（sp，v0.3.5 加大） */
    private static final float SYMBOL_TEXT_SIZE_SP = 38f;
    /** 按下时的透明度（触摸反馈） */
    private static final float PRESSED_ALPHA = 0.5f;
    /** appops 自动授权命令的最长等待时间（ms） */
    private static final long SHELL_TIMEOUT_MS = 3000L;
    /** 位置未保存过时的哨兵值 */
    private static final int NO_POSITION = Integer.MIN_VALUE;

    private WindowManager windowManager;
    private Handler mainHandler;
    private View floatingView;
    private WindowManager.LayoutParams layoutParams;
    /** 悬浮球是否已成功加到 WindowManager */
    private boolean viewAdded = false;
    /** 服务是否正在销毁：防止后台线程准备好的视图在销毁后才 addView */
    private boolean destroyed = false;
    /** 触发点击判定的系统滑动阈值（px） */
    private int touchSlop;
    /** 悬浮球呼吸动效（scale 1.0 ↔ 1.06 循环） */
    private ValueAnimator pulseAnimator;

    // ---- 触摸拖动用的临时状态 ----
    private float downRawX;
    private float downRawY;
    private int startX;
    private int startY;
    /** 本次手势是否已进入拖动状态 */
    private boolean dragging = false;

    // ------------------------------------------------------------------
    // 静态入口
    // ------------------------------------------------------------------

    /**
     * 开启悬浮返回键：写入开关 true + 启动前台服务。
     * Android 8.0+ 用 startForegroundService()，低版本用 startService()。
     * 界面开关、开机广播都只需要调用这一个方法。
     */
    public static void start(Context context) {
        if (context == null) {
            return;
        }
        BackKeyPrefs.setEnabled(context, true);
        startServiceInternal(context);
    }

    /**
     * 关闭悬浮返回键：写入开关 false + 停止前台服务（onDestroy 里移除悬浮球和通知）。
     */
    public static void stop(Context context) {
        if (context == null) {
            return;
        }
        BackKeyPrefs.setEnabled(context, false);
        try {
            context.stopService(new Intent(context, BackKeyService.class));
        } catch (Throwable t) {
            Log.w(TAG, "stopService failed: " + t);
        }
    }

    /**
     * 仅当开关为 true 时才启动服务（开机广播 / App 启动时恢复用）。
     * 不会改动开关值。
     */
    public static void startIfEnabled(Context context) {
        if (context == null || !BackKeyPrefs.isEnabled(context)) {
            return;
        }
        startServiceInternal(context);
    }

    private static void startServiceInternal(Context context) {
        try {
            Intent intent = new Intent(context, BackKeyService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent);
            } else {
                context.startService(intent);
            }
        } catch (Throwable t) {
            // 部分 ROM 在后台会拒绝启动前台服务：只记日志，不能把调用方搞崩
            Log.e(TAG, "start service failed: " + t);
        }
    }

    // ------------------------------------------------------------------
    // 生命周期
    // ------------------------------------------------------------------

    @Override
    public void onCreate() {
        super.onCreate();
        Log.i(TAG, "onCreate");
        mainHandler = new Handler(Looper.getMainLooper());
        windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
        touchSlop = ViewConfiguration.get(this).getScaledTouchSlop();

        createNotificationChannel();
        // 必须在启动后短时间内调用，避免 Android 8+ 判定为 ANR / 后台服务违规
        startForeground(NOTIFICATION_ID, buildNotification());

        // 权限检查 / appops 自动授权要跑 Runtime.exec，放后台线程，避免卡主线程
        Thread prepare = new Thread(new Runnable() {
            @Override
            public void run() {
                prepareFloatingButton();
            }
        }, "backkey-prepare");
        prepare.setDaemon(true);
        prepare.start();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Log.i(TAG, "onStartCommand");
        // 开关被关掉后（或系统用 START_STICKY 重建时用户已关闭），不再显示悬浮球
        if (!BackKeyPrefs.isEnabled(this)) {
            Log.i(TAG, "backkey disabled in prefs, stopSelf");
            stopSelf();
            return START_NOT_STICKY;
        }
        // 被系统杀死后自动重建；重建时仍要过上面的开关检查
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        Log.i(TAG, "onDestroy");
        destroyed = true;
        removeFloatingButton();
        if (mainHandler != null) {
            mainHandler.removeCallbacksAndMessages(null);
        }
        // 停止前台：移除常驻通知（该重载在 API 33+ 标记废弃，compileSdk 31 / targetSdk 28 用它是标准写法）
        stopForeground(true);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        // 纯前台服务，不提供绑定
        return null;
    }

    // ------------------------------------------------------------------
    // 通知
    // ------------------------------------------------------------------

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("显示悬浮返回按钮，点击返回上一级");
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) {
                manager.createNotificationChannel(channel);
            }
        }
    }

    private Notification buildNotification() {
        PendingIntent contentIntent = buildLaunchIntent();
        // 使用系统内置图标，避免引入第三方库或新增资源文件
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder builder = new Notification.Builder(this, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.ic_menu_revert)
                    .setContentTitle("悬浮返回键")
                    .setContentText("悬浮按钮已显示，点击按钮返回上一级")
                    .setOngoing(true)
                    .setCategory(Notification.CATEGORY_SERVICE);
            if (contentIntent != null) {
                builder.setContentIntent(contentIntent);
            }
            return builder.build();
        }
        // API 24/25 兼容分支（该构造器在较新 API 上已废弃，但 compileSdk 31 仍可编译）
        Notification.Builder builder = new Notification.Builder(this)
                .setSmallIcon(android.R.drawable.ic_menu_revert)
                .setContentTitle("悬浮返回键")
                .setContentText("悬浮按钮已显示，点击按钮返回上一级")
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_SERVICE);
        if (contentIntent != null) {
            builder.setContentIntent(contentIntent);
        }
        return builder.build();
    }

    /** 点通知回到 App 主界面（不直接引用 MainActivity 类，避免跨模块耦合） */
    private PendingIntent buildLaunchIntent() {
        try {
            Intent launch = getPackageManager().getLaunchIntentForPackage(getPackageName());
            if (launch == null) {
                return null;
            }
            // FLAG_IMMUTABLE 自 API 23 起可用，minSdk 24 可放心直接用
            return PendingIntent.getActivity(this, 0, launch,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        } catch (Throwable t) {
            Log.w(TAG, "build launch intent failed: " + t);
            return null;
        }
    }

    // ------------------------------------------------------------------
    // 悬浮窗权限
    // ------------------------------------------------------------------

    /** 是否已有「显示在其他应用上层」权限（API 23 以下默认有） */
    private boolean hasOverlayPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return true;
        }
        try {
            return Settings.canDrawOverlays(this);
        } catch (Throwable t) {
            Log.w(TAG, "canDrawOverlays failed: " + t);
            return false;
        }
    }

    /**
     * 后台线程：确认权限后让主线程去添加悬浮球；权限拿不到就 Toast 提示 + 跳设置页 + 自停。
     */
    private void prepareFloatingButton() {
        if (!hasOverlayPermission()) {
            // 先尝试用 appops 自动授权：uid 1000 的 system app 可能持有 MANAGE_APP_OPS_MODES
            tryAutoGrantOverlayPermission();
        }
        if (!hasOverlayPermission()) {
            Log.w(TAG, "SYSTEM_ALERT_WINDOW not granted");
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (destroyed) {
                        return;
                    }
                    Toast.makeText(getApplicationContext(),
                            "悬浮返回键需要「显示在其他应用上层」权限，请在打开的设置页授权后重新开启",
                            Toast.LENGTH_LONG).show();
                    openOverlaySettings();
                    stopSelf();
                }
            });
            return;
        }
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (!destroyed) {
                    addFloatingButton();
                }
            }
        });
    }

    /**
     * 尝试自动授予 SYSTEM_ALERT_WINDOW：
     * 以 uid 1000 身份执行 `appops set <pkg> SYSTEM_ALERT_WINDOW allow`。
     * 有权限则一步到位（不用用户去设置页点），没权限会失败，由调用方走 Toast + 设置页兜底。
     */
    private void tryAutoGrantOverlayPermission() {
        String pkg = getPackageName();
        String cmd = "appops set " + pkg + " SYSTEM_ALERT_WINDOW allow";
        int code = runShell(cmd, SHELL_TIMEOUT_MS);
        Log.i(TAG, "auto grant overlay: `" + cmd + "` exit=" + code);
    }

    /**
     * 执行一条 shell 命令并限时等待结束。
     *
     * @return 进程退出码；执行失败/超时返回 -1
     */
    private int runShell(String command, long timeoutMs) {
        Process process = null;
        try {
            process = Runtime.getRuntime().exec(new String[]{"/system/bin/sh", "-c", command});
            try {
                process.getOutputStream().close();
            } catch (Throwable ignored) {
                // 不写 stdin，关掉即可
            }
            long deadline = SystemClock.uptimeMillis() + timeoutMs;
            while (SystemClock.uptimeMillis() < deadline) {
                try {
                    return process.exitValue();
                } catch (IllegalThreadStateException notYet) {
                    // 还没结束，小睡一下再查
                    SystemClock.sleep(50L);
                }
            }
            Log.w(TAG, "shell command timeout: " + command);
            return -1;
        } catch (Throwable t) {
            Log.w(TAG, "runShell failed: " + t);
            return -1;
        } finally {
            if (process != null) {
                try {
                    process.destroy();
                } catch (Throwable ignored) {
                    // 销毁失败忽略
                }
            }
        }
    }

    /** 跳系统的「显示在其他应用上层」授权页；没有该页面时退化为应用详情页 */
    private void openOverlaySettings() {
        try {
            Intent intent = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName()));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
            return;
        } catch (Throwable t) {
            Log.w(TAG, "ACTION_MANAGE_OVERLAY_PERMISSION not handled: " + t);
        }
        try {
            Intent detail = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName()));
            detail.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(detail);
        } catch (Throwable t) {
            Log.w(TAG, "open app details failed: " + t);
        }
    }

    // ------------------------------------------------------------------
    // 悬浮球
    // ------------------------------------------------------------------

    /** 主线程：创建 LayoutParams + 按钮 View 并 addView 到 WindowManager */
    private void addFloatingButton() {
        if (viewAdded || floatingView != null || windowManager == null) {
            return;
        }
        int size = dp(BUTTON_SIZE_DP);

        WindowManager.LayoutParams lp = new WindowManager.LayoutParams();
        lp.width = size;
        lp.height = size;
        // API 26+ 必须用 TYPE_APPLICATION_OVERLAY；以下版本用 TYPE_PHONE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            lp.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
        } else {
            lp.type = WindowManager.LayoutParams.TYPE_PHONE;
        }
        // 不抢焦点（不接收按键、不挡输入法），窗口外的触摸照常落到下面的应用
        lp.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL;
        lp.format = PixelFormat.TRANSLUCENT;
        // 以屏幕左上角为原点，x/y 直接就是屏幕坐标
        lp.gravity = Gravity.TOP | Gravity.START;

        Point screen = screenSize();
        // 初始位置：优先用上次拖动后保存的位置；首次启动默认贴在屏幕右侧、y = 600
        int savedX = BackKeyPrefs.getPosX(this, NO_POSITION);
        int savedY = BackKeyPrefs.getPosY(this, NO_POSITION);
        if (savedX == NO_POSITION || savedY == NO_POSITION) {
            lp.x = Math.max(0, screen.x - size - dp(EDGE_MARGIN_DP));
            lp.y = DEFAULT_Y;
        } else {
            lp.x = savedX;
            lp.y = savedY;
        }
        clampToScreen(lp, screen);
        layoutParams = lp;

        floatingView = buildButtonView();
        floatingView.setOnTouchListener(touchListener);
        try {
            windowManager.addView(floatingView, lp);
            viewAdded = true;
            startPulse();
            Log.i(TAG, "floating button added: x=" + lp.x + " y=" + lp.y + " size=" + size);
        } catch (Throwable t) {
            // 权限被拒（BadTokenException）/ 窗口类型不允许 等
            Log.e(TAG, "addView failed: " + t);
            floatingView = null;
            Toast.makeText(getApplicationContext(),
                    "悬浮返回键显示失败：请确认已授予「显示在其他应用上层」权限",
                    Toast.LENGTH_LONG).show();
            stopSelf();
        }
    }

    private void removeFloatingButton() {
        stopPulse();
        if (floatingView != null && viewAdded && windowManager != null) {
            try {
                windowManager.removeView(floatingView);
                Log.i(TAG, "floating button removed");
            } catch (Throwable t) {
                Log.w(TAG, "removeView failed: " + t);
            }
        }
        floatingView = null;
        layoutParams = null;
        viewAdded = false;
    }

    /** 立体悬浮按钮：玻璃渐变球背景 + 白色 ‹ 符号（v0.3.6 美化） */
    private View buildButtonView() {
        TextView view = new TextView(this);
        view.setBackground(buildOrbBackground());
        view.setText(BACK_SYMBOL);
        view.setTextColor(BUTTON_TEXT_COLOR);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, SYMBOL_TEXT_SIZE_SP);
        view.setGravity(Gravity.CENTER);
        view.setIncludeFontPadding(false);
        view.setTypeface(Typeface.DEFAULT_BOLD);
        // 文字阴影让白 ‹ 在渐变球上更立体
        view.setShadowLayer(Math.max(1, dp(2)), 0, dp(1), 0x55000000);
        // 阴影（API 21+；overlay 窗口上可能不显示，无副作用）
        view.setElevation(dp(4));
        view.setContentDescription("悬浮返回键");
        return view;
    }

    /**
     * 立体玻璃球背景（参考车机语音助手唤醒按钮的球体风格）：
     *  ① 外发光：淡蓝径向渐变 → 透明
     *  ② 球体：白高光 → 青蓝 → 紫 的径向渐变 + 银白描边
     *  ③ 左上角白色高光斑
     */
    private Drawable buildOrbBackground() {
        final int size = dp(BUTTON_SIZE_DP);

        GradientDrawable halo = new GradientDrawable();
        halo.setShape(GradientDrawable.OVAL);
        halo.setGradientType(GradientDrawable.RADIAL_GRADIENT);
        halo.setColors(new int[]{0x558FC8FF, 0x008FC8FF});
        halo.setGradientRadius(size * 0.5f);

        GradientDrawable orb = new GradientDrawable();
        orb.setShape(GradientDrawable.OVAL);
        orb.setGradientType(GradientDrawable.RADIAL_GRADIENT);
        orb.setColors(new int[]{0xFFFFFFFF, 0xFFA9DCFF, 0xFF4E8DFF, 0xFF6B50FF, 0xFFB25CFF});
        orb.setGradientCenter(0.34f, 0.30f);
        orb.setGradientRadius(size * 0.72f);
        orb.setStroke(Math.max(1, dp(1)), 0x99FFFFFF);

        GradientDrawable gloss = new GradientDrawable();
        gloss.setShape(GradientDrawable.OVAL);
        gloss.setColor(0x99FFFFFF);

        LayerDrawable layers = new LayerDrawable(new Drawable[]{halo, orb, gloss});
        int inset = dp(3);
        layers.setLayerInset(1, inset, inset, inset, inset);
        int gw = Math.round(size * 0.36f);
        int gh = Math.round(size * 0.22f);
        int gx = Math.round(size * 0.22f);
        int gy = Math.round(size * 0.16f);
        layers.setLayerInset(2, gx, gy, size - gx - gw, size - gy - gh);
        return layers;
    }

    /** 启动呼吸动效（悬浮球轻微放大缩小循环） */
    private void startPulse() {
        stopPulse();
        if (floatingView == null) {
            return;
        }
        try {
            pulseAnimator = ValueAnimator.ofFloat(1.0f, 1.06f);
            pulseAnimator.setDuration(1200L);
            pulseAnimator.setRepeatCount(ValueAnimator.INFINITE);
            pulseAnimator.setRepeatMode(ValueAnimator.REVERSE);
            pulseAnimator.addUpdateListener(animation -> {
                if (floatingView == null) {
                    return;
                }
                float v = (float) animation.getAnimatedValue();
                floatingView.setScaleX(v);
                floatingView.setScaleY(v);
            });
            pulseAnimator.start();
        } catch (Throwable t) {
            Log.w(TAG, "pulse animation failed: " + t);
        }
    }

    /** 停止呼吸动效并复位缩放 */
    private void stopPulse() {
        try {
            if (pulseAnimator != null) {
                pulseAnimator.cancel();
                pulseAnimator = null;
            }
        } catch (Throwable ignored) {
            // 忽略
        }
        if (floatingView != null) {
            floatingView.setScaleX(1.0f);
            floatingView.setScaleY(1.0f);
        }
    }

    /** 悬浮球触摸处理：轻点 = 返回，按住移动 = 拖动 */
    private final View.OnTouchListener touchListener = new View.OnTouchListener() {
        @Override
        public boolean onTouch(View v, MotionEvent event) {
            if (layoutParams == null) {
                return false;
            }
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    // 记录按下时的原始屏幕坐标 + 窗口当前坐标，后面用差值算新位置
                    downRawX = event.getRawX();
                    downRawY = event.getRawY();
                    startX = layoutParams.x;
                    startY = layoutParams.y;
                    dragging = false;
                    v.setAlpha(PRESSED_ALPHA);
                    return true;

                case MotionEvent.ACTION_MOVE: {
                    int dx = Math.round(event.getRawX() - downRawX);
                    int dy = Math.round(event.getRawY() - downRawY);
                    if (!dragging && (Math.abs(dx) > touchSlop || Math.abs(dy) > touchSlop)) {
                        // 位移超过系统滑动阈值才算拖动，否则留给 ACTION_UP 判点击
                        dragging = true;
                    }
                    if (dragging) {
                        layoutParams.x = startX + dx;
                        layoutParams.y = startY + dy;
                        clampToScreen(layoutParams, screenSize());
                        safeUpdateLayout();
                    }
                    return true;
                }

                case MotionEvent.ACTION_UP:
                    v.setAlpha(1.0f);
                    if (dragging) {
                        // 只是拖动：记住位置，下次启动服务时复原，不触发返回
                        BackKeyPrefs.savePosition(BackKeyService.this,
                                layoutParams.x, layoutParams.y);
                        Log.i(TAG, "drag end: x=" + layoutParams.x + " y=" + layoutParams.y);
                    } else if (destroyed) {
                        Log.w(TAG, "service destroyed, skip performBack");
                    } else {
                        // 没怎么移动（< touchSlop）：当成点击 → 发送系统 BACK。
                        // 注入（反射 + 可能的 Runtime.exec 兜底 + 等退出码）全部交给 BackKey 的
                        // 单线程执行器在后台跑，结果 post 回主线程再提示，绝不在 UI 线程阻塞。
                        Log.i(TAG, "tap -> BackKey.performBackAsync");
                        requestBack();
                    }
                    dragging = false;
                    return true;

                case MotionEvent.ACTION_CANCEL:
                    v.setAlpha(1.0f);
                    dragging = false;
                    return true;

                default:
                    return false;
            }
        }
    };

    /**
     * 点击悬浮球时调用：异步发送一次系统 BACK。
     *
     * 线程模型：{@link BackKey#performBackAsync(Context, BackKey.Callback)} 在后台单线程执行器里
     * 完成注入（反射失败时的 Runtime.exec 兜底也在那里跑，并有 2 秒超时），
     * 结果回调被 post 回主线程 —— 成功只记日志，失败（两条路径都失败）才 Toast 告知用户。
     */
    private void requestBack() {
        final Context appContext = getApplicationContext();
        BackKey.performBackAsync(appContext, new BackKey.Callback() {
            @Override
            public void onResult(boolean success) {
                if (success) {
                    Log.i(TAG, "performBack ok");
                    return;
                }
                Log.e(TAG, "performBack failed: InputManager + shell fallback both failed");
                Toast.makeText(appContext,
                        "返回失败：未拿到 INJECT_EVENTS 注入权限",
                        Toast.LENGTH_SHORT).show();
            }
        });
    }

    private void safeUpdateLayout() {
        if (!viewAdded || floatingView == null || layoutParams == null) {
            return;
        }
        try {
            windowManager.updateViewLayout(floatingView, layoutParams);
        } catch (Throwable t) {
            Log.w(TAG, "updateViewLayout failed: " + t);
        }
    }

    /** 把悬浮球限制在屏幕内（不允许拖出边界） */
    private void clampToScreen(WindowManager.LayoutParams lp, Point screen) {
        int maxX = Math.max(0, screen.x - lp.width);
        int maxY = Math.max(0, screen.y - lp.height);
        lp.x = Math.max(0, Math.min(lp.x, maxX));
        lp.y = Math.max(0, Math.min(lp.y, maxY));
    }

    /** 当前屏幕实际分辨率（包含状态栏/导航栏区域） */
    private Point screenSize() {
        Point point = new Point();
        try {
            Display display = windowManager.getDefaultDisplay();
            display.getRealSize(point);
        } catch (Throwable t) {
            DisplayMetrics dm = getResources().getDisplayMetrics();
            point.set(dm.widthPixels, dm.heightPixels);
        }
        if (point.x <= 0 || point.y <= 0) {
            DisplayMetrics dm = getResources().getDisplayMetrics();
            point.set(dm.widthPixels, dm.heightPixels);
        }
        return point;
    }

    /** dp → px */
    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
