package com.aion.assistant.backkey;

import com.aion.assistant.R;
import com.aion.assistant.display.DisplayController;
import com.aion.assistant.ui.ThemeManager;

import android.animation.ValueAnimator;
import android.app.AlertDialog;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Shader;
import android.graphics.Point;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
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
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.RelativeLayout;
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
    private AlertDialog activeMenu;

    private static final String TAG = "BackKeyService";

    /** 通知渠道（低优先级，仅保留前台服务所必需） */
    private static final String CHANNEL_ID = "aion_backkey_channel";
    private static final CharSequence CHANNEL_NAME = "悬浮返回键";
    private static final int NOTIFICATION_ID = 20261222;

    /**
     * 悬浮球直径：默认「中」= 96dp（小=80dp / 中=96dp / 大=120dp）。
     * 车机 1920×1080、密度 160dpi，1dp = 1px；旧默认 72px 在实车上偏小，所以整体放大。
     * 档位值 0/1/2 仍表示小/中/大，已保存的档位不变。
     */
    private static final int BUTTON_SIZE_DP = 96;
    private static final int SIZE_SMALL_DP = 80;
    private static final int SIZE_LARGE_DP = 120;
    /** 长按判定时间（ms）：按住超过它弹功能菜单，短按仍执行点击行为 */
    private static final long LONG_PRESS_MS = 500L;
    /** 沉浸 flags（与 ImmersiveBaseActivity 六件套一致，弹窗独立窗口需自己套） */
    private static final int IMMERSIVE_FLAGS = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            | View.SYSTEM_UI_FLAG_FULLSCREEN
            | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY;
    /**
     * 首次显示时的默认纵向位置：屏幕高度的约 62% 处，即 (screen.y - size) * 62 / 100。
     * 不再写死 y = 600（旧值在 1080 高的屏上偏上，且换分辨率就不对了）。
     * 仅在偏好里没有保存过位置时使用；已保存位置的老用户继续用原来的位置。
     */
    private static final int DEFAULT_Y_PERCENT = 62;
    /** 贴右侧时离屏幕边缘的留白：8dp */
    private static final int EDGE_MARGIN_DP = 8;
    /** 球体实心语义蓝渐变（深浅桌面都醒目，不再用半透明白玻璃——浅色底上会融化看不见） */
    private static final int ORB_COLOR_TOP = 0xFF1E90FF;
    private static final int ORB_COLOR_BOTTOM = 0xFF0050D0;
    /** 白色描边 + 深色投影环：双层轮廓保证任意壁纸上都有边界 */
    private static final int ORB_STROKE_COLOR = 0xFFFFFFFF;
    private static final int ORB_SHADOW_COLOR = 0x59000000;
    /** 图标白色粗描边（自绘矢量，不用字符符号） */
    private static final int ORB_ICON_COLOR = 0xFFFFFFFF;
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
    // 生命周期、窗口和监听集合都只在主线程操作；卡片后台任务只读失败标志。
    private boolean prepared;
    private boolean permissionDenied;
    private int latestStartId;
    private static volatile boolean displayFailed;
    // 主线程：仅统计本进程成功挂上、尚未释放的窗口，不持有服务或 View。
    private static int attachedWindows;
    private static final java.util.Set<Runnable> DISPLAY_LISTENERS = new java.util.HashSet<>();

    public static boolean displayFailed() { return displayFailed; }
    public static boolean isWindowAttached() { return attachedWindows > 0; }

    public static void observeDisplay(Runnable listener, boolean register) {
        if (register) DISPLAY_LISTENERS.add(listener);
        else DISPLAY_LISTENERS.remove(listener);
    }

    private static void reportDisplayFailure(boolean failed) {
        if (displayFailed == failed) return;
        displayFailed = failed;
        notifyDisplay();
    }

    private static void notifyDisplay() {
        for (Runnable listener : new java.util.ArrayList<>(DISPLAY_LISTENERS)) {
            try { listener.run(); }
            catch (RuntimeException failure) { Log.w(TAG, "display observer failed: " + failure); }
        }
    }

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
    /** 本次手势是否已判定为长按（长按抬起时不执行点击行为） */
    private boolean longPressed = false;
    /** 菜单是否正在显示（关掉后重建视图时避免重复弹） */
    private boolean menuShowing = false;

    // ------------------------------------------------------------------
    // 静态入口
    // ------------------------------------------------------------------

    private static final java.util.concurrent.locks.ReentrantLock REQUEST_LOCK =
            new java.util.concurrent.locks.ReentrantLock();

    /** 手动启停在首页后台队列执行。true 仅表示系统受理，不保证窗口已显示。 */
    public static boolean start(Context context) {
        if (context == null) return false;
        REQUEST_LOCK.lock();
        try {
            boolean enabled = BackKeyPrefs.isEnabled(context);
            boolean hidden = BackKeyPrefs.isBallHidden(context);
            // 服务主线程可能在后台调用返回前进入 onStartCommand，必须先发布目标状态。
            BackKeyPrefs.setVisibility(context, true, false);
            if (startServiceInternal(context)) return true;
            BackKeyPrefs.setVisibility(context, enabled, hidden);
            return false;
        } finally {
            REQUEST_LOCK.unlock();
        }
    }

    public static void stop(Context context) {
        if (context == null) return;
        REQUEST_LOCK.lock();
        try {
            BackKeyPrefs.setEnabled(context, false);
            context.stopService(new Intent(context, BackKeyService.class));
        } catch (Throwable t) {
            Log.w(TAG, "stopService failed: " + t);
        } finally {
            REQUEST_LOCK.unlock();
        }
    }

    /** 主线程自动恢复不等后台 Binder，也不消费手动启停中的临时偏好。 */
    public static void startIfEnabled(Context context) {
        if (context == null || !REQUEST_LOCK.tryLock()) return;
        try {
            if (!BackKeyPrefs.isEnabled(context)) return;
            // 首页和开机广播均在主线程。重复请求被拒不代表已有窗口失效。
            if (!startServiceInternal(context) && attachedWindows == 0
                    && !BackKeyPrefs.isBallHidden(context)) {
                reportDisplayFailure(true);
            }
        } finally {
            REQUEST_LOCK.unlock();
        }
    }

    private static boolean startServiceInternal(Context context) {
        try {
            Intent intent = new Intent(context, BackKeyService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                return context.startForegroundService(intent) != null;
            }
            return context.startService(intent) != null;
        } catch (Throwable t) {
            // 部分 ROM 在后台会拒绝启动前台服务：只记日志，不能把调用方搞崩
            Log.e(TAG, "start service failed: " + t);
            return false;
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
        latestStartId = startId;
        if (!BackKeyPrefs.isEnabled(this)) {
            stopSelfResult(startId);
            return START_NOT_STICKY;
        }
        // 重试尚未挂窗时继续保留卡片重试语义，不能让第二次点击变成关闭。
        showWhenReady();
        return START_STICKY;
    }

    // prepare 的主线程回调与 onStartCommand 无固定先后，二者就绪才尝试。
    private void showWhenReady() {
        if (destroyed || latestStartId == 0 || !BackKeyPrefs.isEnabled(this)) return;
        if (BackKeyPrefs.isBallHidden(this)) return;
        // 旧检查返回后，用户可能已经在设置页授权并再次启动。
        if (permissionDenied && hasOverlayPermission()) {
            permissionDenied = false;
            prepared = true;
        }
        if (permissionDenied) {
            if (!stopSelfResult(latestStartId)) return;
            reportDisplayFailure(true);
            Toast.makeText(getApplicationContext(),
                    "悬浮返回键需要「显示在其他应用上层」权限，授权后点卡片重试",
                    Toast.LENGTH_LONG).show();
            openOverlaySettings();
        } else if (prepared) {
            addFloatingButton();
        }
    }

    @Override
    public void onDestroy() {
        if (activeMenu != null) { activeMenu.dismiss(); activeMenu = null; }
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
                    .setContentText("长按悬浮球设置，隐藏后到系统控制恢复")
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
                .setContentText("长按悬浮球设置，隐藏后到系统控制恢复")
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
            mainHandler.post(() -> {
                permissionDenied = true;
                showWhenReady();
            });
            return;
        }
        mainHandler.post(() -> {
            prepared = true;
            showWhenReady();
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
            process = new ProcessBuilder("/system/bin/sh", "-c", command)
                    .redirectErrorStream(true)
                    .start();
            try {
                process.getOutputStream().close();
            } catch (Throwable ignored) {
                // 不写 stdin，关掉即可
            }
            final java.io.InputStream in = process.getInputStream();
            Thread drainer = new Thread(() -> {
                byte[] buf = new byte[512];
                try {
                    while (in.read(buf) != -1) { }
                } catch (Throwable ignored) { }
            }, "aion-backkey-drain");
            drainer.setDaemon(true);
            drainer.start();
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
        if (destroyed || !BackKeyPrefs.isEnabled(this) || viewAdded || floatingView != null) {
            return;
        }
        // 「隐藏悬浮球」开关：隐藏时不把视图加回去（重新打开由菜单或主界面开关触发）
        if (BackKeyPrefs.isBallHidden(this)) {
            Log.i(TAG, "ball hidden in prefs, skip add");
            return;
        }
        int size = currentBallSizePx();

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
        // 初始位置：优先用上次拖动后保存的位置；首次启动默认贴在「贴边方向」指定的一侧，
        // 纵向放在屏幕高度约 62% 处（见 DEFAULT_Y_PERCENT）。
        int sizeDp = currentBallSizeDp();
        int savedX = BackKeyPrefs.getPosX(this, NO_POSITION);
        int savedY = BackKeyPrefs.getPosY(this, NO_POSITION);
        if (savedX == NO_POSITION || savedY == NO_POSITION) {
            lp.x = BackKeyPrefs.getBallSide(this) == BackKeyPrefs.SIDE_LEFT
                    ? dp(EDGE_MARGIN_DP)
                    : Math.max(0, screen.x - size - dp(EDGE_MARGIN_DP));
            lp.y = defaultY(screen.y, size);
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
        } catch (Throwable t) {
            Log.e(TAG, "addView failed: " + t);
            floatingView = null;
            layoutParams = null;
            // 不改用户的开关或隐藏偏好。AMS 已受理更新请求时，不停新服务也不报旧错误。
            if (stopSelfResult(latestStartId) && BackKeyPrefs.isEnabled(this)
                    && !BackKeyPrefs.isBallHidden(this)) {
                reportDisplayFailure(true);
                Toast.makeText(getApplicationContext(), "返回键显示失败，请检查悬浮窗权限后点卡片重试",
                        Toast.LENGTH_LONG).show();
            }
            return;
        }
        viewAdded = true;
        attachedWindows++;
        if (displayFailed) reportDisplayFailure(false);
        else if (attachedWindows == 1) notifyDisplay();
        startPulse();
        Log.i(TAG, "floating button added: x=" + lp.x + " y=" + lp.y + " size=" + size);
    }

    private void removeFloatingButton() {
        cancelSnap();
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
        if (viewAdded) {
            viewAdded = false;
            if (--attachedWindows == 0) notifyDisplay();
        }
    }

    /** 悬浮球：实心蓝渐变 + 白描边 + 投影环 + 自绘矢量图标（随点击行为变返回/主页/关闭） */
    private View buildButtonView() {
        OrbView view = new OrbView(this);
        view.setContentDescription("悬浮返回键，长按打开功能设置");
        view.setOnClickListener(v -> { if (!destroyed) performConfiguredAction(); });
        view.setOnLongClickListener(v -> { if (destroyed) return false; showFunctionMenu(); return true; });
        return view;
    }

    /**
     * 悬浮球自绘 View：投影环 → 蓝渐变球体 → 白描边 → 高光 → 白色粗线图标。
     * 图标按点击行为绘制：返回=粗 chevron、回主页=房子、关闭=叉。
     * 按下缩小、拖动放大，给明确触摸反馈（替代旧的半透明变淡）。
     */
    private class OrbView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private LinearGradient orbGradient;
        private boolean pressedVisual = false;
        private boolean draggingVisual = false;

        OrbView(Context context) {
            super(context);
            setElevation(dp(8));
        }

        void setPressedVisual(boolean pressed) {
            pressedVisual = pressed;
            applyVisualScale();
        }

        void setDraggingVisual(boolean dragging) {
            draggingVisual = dragging;
            applyVisualScale();
        }

        private void applyVisualScale() {
            float scale = draggingVisual ? 1.08f : (pressedVisual ? 0.92f : 1.0f);
            setScaleX(scale);
            setScaleY(scale);
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldW, int oldH) {
            super.onSizeChanged(w, h, oldW, oldH);
            float r = Math.min(w, h) / 2f - dp(3);
            orbGradient = r > 0 ? new LinearGradient(w / 2f, h / 2f - r, w / 2f, h / 2f + r,
                    0xFF3A4E6B, 0xFF16202F, Shader.TileMode.CLAMP) : null;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (orbGradient == null) return;
            float w = getWidth();
            float h = getHeight();
            float cx = w / 2f;
            float cy = h / 2f;
            float shadowInset = dp(3);
            float r = Math.min(w, h) / 2f - shadowInset;

            // 柔和投影（下移略放大，浅色桌面上托出轮廓）
            paint.setStyle(Paint.Style.FILL);
            paint.setShader(null);
            paint.setColor(ORB_SHADOW_COLOR);
            canvas.drawCircle(cx, cy + dp(3), r, paint);

            // 暗底柔和球：深蓝灰纵向渐变（参照主人认可的悬浮 home 键）
            paint.setAlpha(255);
            paint.setShader(orbGradient);
            canvas.drawCircle(cx, cy, r, paint);
            paint.setShader(null);

            // 顶部柔光（大而淡，不做硬高光块）
            paint.setColor(0x1FFFFFFF);
            canvas.drawOval(cx - r * 0.72f, cy - r * 0.92f,
                    cx + r * 0.72f, cy - r * 0.18f, paint);

            // 边缘细描边 + 顶部边缘提亮弧（home 键的标志性 rim light）
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(Math.max(1f, dp(1)));
            paint.setColor(0x59FFFFFF);
            canvas.drawCircle(cx, cy, r - paint.getStrokeWidth() / 2f, paint);
            paint.setStrokeWidth(Math.max(1.5f, dp(1) + 0.5f));
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setColor(0xB3DCE9F7);
            float rimInset = paint.getStrokeWidth() / 2f + 0.5f;
            canvas.drawArc(cx - r + rimInset, cy - r + rimInset,
                    cx + r - rimInset, cy + r - rimInset, 195f, 150f, false, paint);

            // 图标外淡圆环（圆形图标感）
            paint.setStrokeWidth(Math.max(1f, dp(1)));
            paint.setColor(0x33FFFFFF);
            canvas.drawCircle(cx, cy, r * 0.64f, paint);

            // 白色线条图标（比旧版收细，与暗球配平）
            paint.setColor(ORB_ICON_COLOR);
            paint.setStrokeWidth(Math.max(dp(3), r * 0.11f));
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            int action = BackKeyPrefs.getBallAction(getContext());
            path.reset();
            if (action == BackKeyPrefs.ACTION_HOME) {
                // 房子：屋顶 + 墙体
                path.moveTo(cx - r * 0.36f, cy + r * 0.04f);
                path.lineTo(cx, cy - r * 0.34f);
                path.lineTo(cx + r * 0.36f, cy + r * 0.04f);
                path.moveTo(cx - r * 0.24f, cy - r * 0.02f);
                path.lineTo(cx - r * 0.24f, cy + r * 0.32f);
                path.lineTo(cx + r * 0.24f, cy + r * 0.32f);
                path.lineTo(cx + r * 0.24f, cy - r * 0.02f);
            } else if (action == BackKeyPrefs.ACTION_CLOSE) {
                float d = r * 0.26f;
                path.moveTo(cx - d, cy - d);
                path.lineTo(cx + d, cy + d);
                path.moveTo(cx + d, cy - d);
                path.lineTo(cx - d, cy + d);
            } else {
                // 返回：粗 chevron，略左偏补偿视觉重心
                path.moveTo(cx + r * 0.18f, cy - r * 0.34f);
                path.lineTo(cx - r * 0.20f, cy);
                path.lineTo(cx + r * 0.18f, cy + r * 0.34f);
            }
            canvas.drawPath(path, paint);
        }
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
            // 仅显示时呼吸一个来回；常驻时不再无限触发绘制和无障碍事件。
            pulseAnimator.setRepeatCount(1);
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

    /**
     * 悬浮球触摸处理：长按 = 功能设置菜单；短按 = 点击行为（返回/HOME/关闭）；拖动 = 移动位置。
     * 用 Handler.postDelayed 500ms 判长按：按下先排一个定时任务，抬起/拖动/取消时撤销。
     */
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
                    longPressed = false;
                    if (v instanceof OrbView) ((OrbView) v).setPressedVisual(true);
                    // 长按定时：500ms 后弹功能菜单；拖动/抬起会撤销
                    mainHandler.removeCallbacks(longPressRunnable);
                    mainHandler.postDelayed(longPressRunnable, LONG_PRESS_MS);
                    return true;

                case MotionEvent.ACTION_MOVE: {
                    int dx = Math.round(event.getRawX() - downRawX);
                    int dy = Math.round(event.getRawY() - downRawY);
                    if (!dragging && !longPressed
                            && (Math.abs(dx) > touchSlop || Math.abs(dy) > touchSlop)) {
                        // 位移超过系统滑动阈值才算拖动：取消了长按判定，也取消点击
                        cancelSnap(); // 轻触不打断吸边，确认新拖动才接管位置
                        dragging = true;
                        if (v instanceof OrbView) ((OrbView) v).setDraggingVisual(true);
                        mainHandler.removeCallbacks(longPressRunnable);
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
                    if (v instanceof OrbView) {
                        ((OrbView) v).setPressedVisual(false);
                        ((OrbView) v).setDraggingVisual(false);
                    }
                    mainHandler.removeCallbacks(longPressRunnable);
                    if (longPressed) {
                        // 长按已在定时里弹过菜单，抬起什么都不做
                        longPressed = false;
                    } else if (dragging) {
                        // 拖放松手：吸附到最近的左右边缘（整球可见不半藏，桌面上好找），再保存位置
                        snapToNearestEdge();
                        Log.i(TAG, "drag end: x=" + layoutParams.x + " y=" + layoutParams.y);
                    } else if (destroyed) {
                        Log.w(TAG, "service destroyed, skip click action");
                    } else {
                        // 没怎么移动（< touchSlop）：当成点击 → 按当前配置执行动作
                        v.performClick();
                    }
                    dragging = false;
                    return true;

                case MotionEvent.ACTION_CANCEL:
                    if (v instanceof OrbView) {
                        ((OrbView) v).setPressedVisual(false);
                        ((OrbView) v).setDraggingVisual(false);
                    }
                    mainHandler.removeCallbacks(longPressRunnable);
                    dragging = false;
                    longPressed = false;
                    return true;

                default:
                    return false;
            }
        }
    };

    /** 长按 500ms 到点：标记本次手势为长按，弹功能设置菜单 */
    private final Runnable longPressRunnable = new Runnable() {
        @Override
        public void run() {
            if (destroyed || floatingView == null) {
                return;
            }
            longPressed = true;
            if (floatingView instanceof OrbView) ((OrbView) floatingView).setPressedVisual(false);
            floatingView.performLongClick();
        }
    };

    /** 短按悬浮球：按配置执行「返回键 / 回主页 / 关闭悬浮球」 */
    private void performConfiguredAction() {
        int action = BackKeyPrefs.getBallAction(this);
        if (action == BackKeyPrefs.ACTION_HOME) {
            Log.i(TAG, "tap -> performHomeAsync");
            final Context appContext = getApplicationContext();
            BackKey.performHomeAsync(appContext, new BackKey.Callback() {
                @Override
                public void onResult(boolean success) {
                    if (!success) {
                        Toast.makeText(appContext, "回主页失败：未拿到按键注入权限", Toast.LENGTH_SHORT).show();
                    }
                }
            });
        } else if (action == BackKeyPrefs.ACTION_CLOSE) {
            Log.i(TAG, "tap -> close ball");
            hideBallAndStop();
        } else {
            Log.i(TAG, "tap -> BackKey.performBackAsync");
            requestBack();
        }
    }

    /**
     * 点击行为选「关闭悬浮球」时调用：移除视图并写隐藏开关，
     * 但保留主开关（backkey_enabled），从主界面主动恢复，开机仍尊重隐藏状态。
     */
    private void hideBallAndStop() {
        BackKeyPrefs.setBallHidden(this, true);
        removeFloatingButton();
        Toast.makeText(getApplicationContext(), "悬浮球已隐藏，到系统控制点「悬浮返回键」卡片恢复", Toast.LENGTH_LONG).show();
        Log.i(TAG, "ball hidden by click action");
    }

    // ------------------------------------------------------------------
    // v0.5.0：长按弹出的「功能设置」菜单
    // ------------------------------------------------------------------

    /** 当前大小档位对应的 dp 值 */
    private int currentBallSizeDp() {
        switch (BackKeyPrefs.getBallSize(this)) {
            case BackKeyPrefs.SIZE_SMALL:
                return SIZE_SMALL_DP;
            case BackKeyPrefs.SIZE_LARGE:
                return SIZE_LARGE_DP;
            case BackKeyPrefs.SIZE_MEDIUM:
            default:
                return BUTTON_SIZE_DP;
        }
    }

    private int currentBallSizePx() {
        return dp(currentBallSizeDp());
    }

    /** 当前点击行为档位显示名 */
    private String actionLabel() {
        switch (BackKeyPrefs.getBallAction(this)) {
            case BackKeyPrefs.ACTION_HOME:
                return "回主页";
            case BackKeyPrefs.ACTION_CLOSE:
                return "关闭悬浮球";
            case BackKeyPrefs.ACTION_BACK:
            default:
                return "返回键";
        }
    }

    /** 当前大小档位显示名 */
    private String sizeLabel() {
        switch (BackKeyPrefs.getBallSize(this)) {
            case BackKeyPrefs.SIZE_SMALL:
                return "小";
            case BackKeyPrefs.SIZE_LARGE:
                return "大";
            case BackKeyPrefs.SIZE_MEDIUM:
            default:
                return "中";
        }
    }

    /** 5 行菜单的标题 / 白话副标题，按行顺序排列（第 5 行是全局沉浸紧急出口） */
    private static final String[] MENU_TITLES = {"悬浮球大小", "点击行为", "贴边方向", "显示悬浮球", "关闭全局沉浸"};
    private static final String[] MENU_SUBTITLES = {
            "球太大挡视线就调小，小 / 中 / 大三档循环切换",
            "点一下执行什么：返回键 / 回主页 / 关闭悬浮球",
            "让球贴在屏幕左边还是右边，换边后立刻生效",
            "临时把球藏起来，再点一下「已隐藏」就能恢复",
            "全局沉浸把底栏藏住回不来时，点这里恢复系统栏"
    };

    /** 长按入口：构造并弹出功能设置菜单（create() 与 show() 都套沉浸 flags） */
    private void showFunctionMenu() {
        if (menuShowing || destroyed) {
            return;
        }
        AlertDialog.Builder builder = immersiveBuilder();
        builder.setTitle("功能设置");

        // 每行一个 RelativeLayout：左侧粗体标题 + 下方白话副标题，右侧按钮显示当前档位
        LinearLayout rows = new LinearLayout(this);
        rows.setOrientation(LinearLayout.VERTICAL);
        menuView = rows;
        for (int i = 0; i < MENU_TITLES.length; i++) {
            rows.addView(buildMenuRow(i));
        }
        builder.setView(rows);
        builder.setNegativeButton("完成", null);

        final AlertDialog dialog = builder.create();
        activeMenu = dialog;
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                menuShowing = false;
                menuView = null;
                if (activeMenu == dialog) activeMenu = null;
            }
        });
        menuShowing = true;
        try {
            dialog.show();
            // show() 会重建窗口，再套一次 flags，避免闪系统栏
            applyImmersiveToDialogWindow(dialog.getWindow());
        } catch (Throwable t) {
            menuShowing = false;
            menuView = null;
            Log.w(TAG, "show function menu failed: " + t);
        }
    }

    /** 与项目里 immersiveBuilder() 同款：create()/show() 都套沉浸 flags（服务里没有 Activity 基类，自己实现一份） */
    private AlertDialog.Builder immersiveBuilder() {
        return new AlertDialog.Builder(this) {
            @Override
            public AlertDialog create() {
                AlertDialog dialog = super.create();
                applyImmersiveToDialogWindow(dialog.getWindow());
                return dialog;
            }

            @Override
            public AlertDialog show() {
                AlertDialog dialog = super.show();
                applyImmersiveToDialogWindow(dialog.getWindow());
                return dialog;
            }
        };
    }

    private void applyImmersiveToDialogWindow(Window window) {
        if (window == null) {
            return;
        }
        boolean immersive = DisplayController.isAppImmersiveEnabled(this);
        if (immersive) window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        else window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        window.getDecorView().setSystemUiVisibility(immersive ? IMMERSIVE_FLAGS : View.SYSTEM_UI_FLAG_VISIBLE);
        // 服务没有 Activity token，普通弹窗会 BadTokenException；
        // 本 App 是 platform 签名 system app 且已持有悬浮窗权限，用 overlay 类型即可显示。
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                window.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY);
            } else {
                window.setType(WindowManager.LayoutParams.TYPE_PHONE);
            }
        } catch (Throwable t) {
            Log.w(TAG, "set dialog window type failed: " + t);
        }
    }

    /** 构造一行菜单。点整行或右侧按钮都会循环切档，选完 Toast 提示当前档位。 */
    private View buildMenuRow(final int index) {
        RelativeLayout row = new RelativeLayout(this);
        int padding = dp(14);
        row.setPadding(padding, padding, padding, padding);
        row.setMinimumHeight(dp(64));
        row.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                cycleMenuItem(index);
            }
        });

        TextView title = new TextView(this);
        title.setId(android.R.id.title);
        title.setText(MENU_TITLES[index]);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f);
        title.setTextColor(getResources().getColor(R.color.ios_text));
        title.setTypeface(Typeface.DEFAULT_BOLD);

        TextView subtitle = new TextView(this);
        subtitle.setId(android.R.id.summary);
        subtitle.setText(MENU_SUBTITLES[index]);
        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        subtitle.setTextColor(getResources().getColor(R.color.ios_subtext));
        RelativeLayout.LayoutParams subLp = new RelativeLayout.LayoutParams(
                RelativeLayout.LayoutParams.WRAP_CONTENT, RelativeLayout.LayoutParams.WRAP_CONTENT);
        subLp.addRule(RelativeLayout.BELOW, android.R.id.title);
        subLp.topMargin = dp(3);

        Button button = new Button(this);
        button.setId(android.R.id.button1);
        button.setText(menuValueLabel(index));
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        button.setAllCaps(false);
        button.setMinHeight(dp(48));
        GradientDrawable pill = new GradientDrawable();
        pill.setShape(GradientDrawable.RECTANGLE);
        pill.setCornerRadius(dp(999));
        pill.setColor(0x1A007AFF);
        button.setBackground(pill);
        button.setTextColor(0xFF007AFF);
        button.setPadding(dp(18), dp(8), dp(18), dp(8));
        button.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                cycleMenuItem(index);
            }
        });
        RelativeLayout.LayoutParams btnLp = new RelativeLayout.LayoutParams(
                RelativeLayout.LayoutParams.WRAP_CONTENT, RelativeLayout.LayoutParams.WRAP_CONTENT);
        btnLp.addRule(RelativeLayout.ALIGN_PARENT_END, RelativeLayout.TRUE);
        btnLp.addRule(RelativeLayout.CENTER_VERTICAL, RelativeLayout.TRUE);
        button.setLayoutParams(btnLp);

        row.addView(title);
        row.addView(subtitle, subLp);
        row.addView(button, btnLp);
        row.setTag(button); // 切档后按行刷新按钮文案用
        return row;
    }

    /** 当前菜单行的右侧按钮文案 */
    private String menuValueLabel(int index) {
        switch (index) {
            case 0:
                return sizeLabel();
            case 1:
                return actionLabel();
            case 2:
                return BackKeyPrefs.getBallSide(this) == BackKeyPrefs.SIDE_LEFT ? "贴左边" : "贴右边";
            case 3:
                return BackKeyPrefs.isBallHidden(this) ? "已隐藏" : "显示中";
            case 4:
            default:
                return DisplayController.isGlobalImmersiveEnabled(this) ? "已开启·点关闭" : "未开启";
        }
    }

    /** 整行/按钮点击：循环切档 + Toast + 立即生效 */
    private void cycleMenuItem(int index) {
        String toast;
        switch (index) {
            case 0: {
                int next = BackKeyPrefs.getBallSize(this) + 1;
                if (next > BackKeyPrefs.SIZE_LARGE) {
                    next = BackKeyPrefs.SIZE_SMALL;
                }
                BackKeyPrefs.setBallSize(this, next);
                applySizeChange();
                toast = "悬浮球大小：" + sizeLabel();
                break;
            }
            case 1: {
                int next = BackKeyPrefs.getBallAction(this) + 1;
                if (next > BackKeyPrefs.ACTION_CLOSE) {
                    next = BackKeyPrefs.ACTION_BACK;
                }
                BackKeyPrefs.setBallAction(this, next);
                if (floatingView != null) floatingView.invalidate();
                toast = "点一下：" + actionLabel();
                break;
            }
            case 2: {
                int next = BackKeyPrefs.getBallSide(this) == BackKeyPrefs.SIDE_LEFT
                        ? BackKeyPrefs.SIDE_RIGHT : BackKeyPrefs.SIDE_LEFT;
                BackKeyPrefs.setBallSide(this, next);
                applySideChange();
                toast = "悬浮球已" + (next == BackKeyPrefs.SIDE_LEFT ? "贴左边" : "贴右边");
                break;
            }
            case 4: {
                // 全局沉浸紧急出口：只关不开启，开启走显示调优页（带风险确认）
                if (DisplayController.readPolicyControl(this).isEmpty()
                        && !DisplayController.isAppImmersiveEnabled(this)) {
                    toast = "沉浸未开启";
                } else {
                    toast = "正在关闭全局沉浸…";
                    DisplayController.emergencyExitAllImmersive(this, success -> {
                        boolean stillOn = !DisplayController.isAllImmersiveOff(this);
                        if (activeMenu != null) { activeMenu.dismiss(); activeMenu = null; }
                        Toast.makeText(getApplicationContext(),
                                success && !stillOn ? "已关闭全局沉浸，系统栏已恢复"
                                        : DisplayController.settingsFailureMessage(this,
                                                "关闭全局沉浸未生效，请到「系统控制」页沉浸卡点「全部关闭并恢复」"),
                                Toast.LENGTH_LONG).show();
                        refreshMenuLabels();
                    });
                }
                break;
            }
            case 3:
            default: {
                boolean hide = !BackKeyPrefs.isBallHidden(this);
                BackKeyPrefs.setBallHidden(this, hide);
                if (hide) {
                    removeFloatingButton();
                    toast = "悬浮球已隐藏";
                } else {
                    addFloatingButton();
                    if (!viewAdded) return;
                    toast = "悬浮球已显示";
                }
                break;
            }
        }
        Toast.makeText(getApplicationContext(), toast, Toast.LENGTH_SHORT).show();
        refreshMenuLabels();
    }

    /** 菜单保持打开时，切档后刷新所有行右侧按钮文案 */
    private void refreshMenuLabels() {
        if (menuView != null) {
            for (int i = 0; i < menuView.getChildCount(); i++) {
                View child = menuView.getChildAt(i);
                if (child instanceof RelativeLayout && child.getTag() instanceof Button) {
                    ((Button) child.getTag()).setText(menuValueLabel(i));
                }
            }
        }
    }

    /** 菜单内容 View（弹窗期间非空），用于切档后刷新按钮文案 */
    private ViewGroup menuView;

    /** 大小变化：重建球体背景（尺寸变了 drawable 要重画）+ 改 lp 宽高 + updateViewLayout 立即生效 */
    private void applySizeChange() {
        if (floatingView == null || layoutParams == null) {
            return;
        }
        int size = currentBallSizePx();
        boolean resnap = snapAnimator != null;
        cancelSnap();
        layoutParams.width = size;
        layoutParams.height = size;
        floatingView.invalidate();
        clampToScreen(layoutParams, screenSize());
        safeUpdateLayout();
        if (resnap) snapToNearestEdge();
        Log.i(TAG, "size changed: " + size + "px");
    }

    /** 贴边变化：把 x 挪到屏幕另一侧并 updateViewLayout 立即生效 */
    private void applySideChange() {
        if (layoutParams == null) {
            return;
        }
        cancelSnap();
        Point screen = screenSize();
        layoutParams.x = BackKeyPrefs.getBallSide(this) == BackKeyPrefs.SIDE_LEFT
                ? dp(EDGE_MARGIN_DP)
                : Math.max(0, screen.x - layoutParams.width - dp(EDGE_MARGIN_DP));
        clampToScreen(layoutParams, screen);
        safeUpdateLayout();
        BackKeyPrefs.savePosition(this, layoutParams.x, layoutParams.y);
        Log.i(TAG, "side changed: x=" + layoutParams.x);
    }

    private ValueAnimator snapAnimator;

    private void cancelSnap() {
        ValueAnimator old = snapAnimator;
        snapAnimator = null; // 先撤销写入权，cancel 抛错或同步回调也不能改位置
        if (old != null) {
            try {
                old.cancel();
            } catch (RuntimeException e) {
                Log.w(TAG, "cancel snap failed: " + e);
            }
        }
    }

    private void saveSnap(boolean toLeft) {
        BackKeyPrefs.setBallSide(this, toLeft ? BackKeyPrefs.SIDE_LEFT : BackKeyPrefs.SIDE_RIGHT);
        BackKeyPrefs.savePosition(this, layoutParams.x, layoutParams.y);
    }

    /** 拖放松手吸附最近边缘；只保存完成吸附的位置与方向。 */
    private void snapToNearestEdge() {
        cancelSnap();
        if (layoutParams == null || destroyed) return;
        Point screen = screenSize();
        boolean toLeft = layoutParams.x + layoutParams.width / 2 < screen.x / 2;
        final int targetX = toLeft ? dp(EDGE_MARGIN_DP)
                : Math.max(0, screen.x - layoutParams.width - dp(EDGE_MARGIN_DP));
        if (layoutParams.x == targetX) {
            saveSnap(toLeft);
            return;
        }
        try {
            snapAnimator = ValueAnimator.ofInt(layoutParams.x, targetX);
            snapAnimator.setDuration(180L);
            snapAnimator.addUpdateListener(animation -> {
                if (animation != snapAnimator || layoutParams == null || destroyed) return;
                layoutParams.x = (int) animation.getAnimatedValue();
                safeUpdateLayout();
                if (layoutParams.x == targetX) {
                    snapAnimator = null;
                    saveSnap(toLeft);
                }
            });
            snapAnimator.start();
        } catch (RuntimeException e) {
            Log.w(TAG, "snap failed: " + e);
            cancelSnap();
            if (layoutParams == null || destroyed) return;
            layoutParams.x = targetX;
            safeUpdateLayout();
            saveSnap(toLeft);
        }
    }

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

    /**
     * 首次显示时的默认纵向位置（px）：(屏幕高 - 球直径) * DEFAULT_Y_PERCENT / 100。
     * 1080 高、96px 球时 = (1080-96)*62/100 = 610，比旧的写死值 600 略低，
     * 落在拇指自然够到的高度；换分辨率也能按比例对齐。
     */
    private int defaultY(int screenHeight, int ballSizePx) {
        int usable = Math.max(0, screenHeight - ballSizePx);
        return Math.max(0, usable * DEFAULT_Y_PERCENT / 100);
    }

    /** dp → px */
    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
