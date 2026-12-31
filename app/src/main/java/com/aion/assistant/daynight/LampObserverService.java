package com.aion.assistant.daynight;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Log;

/**
 * 车灯状态监听前台服务。
 *
 * 机制来源：车灯信号来自 Settings.System "key_lamp_status"（实测 0/1 变化）。
 * 该 key 不是标准 Android 广播，不能静态注册 receiver；为了不在后台 5 秒空转耗电，
 * 采用「ContentObserver 主监听 + 低频兜底轮询」：
 *  1) 主监听：registerContentObserver 监听 Settings.Secure 的 ui_night_mode URI，
 *     系统写入该值时立即收到 onChange 并检查，延迟通常在毫秒级；
 *  2) 兜底轮询：亮屏 15 秒 / 灭屏 30 秒一次（部分 ROM 不 notify 时仍能跟上），
 *     屏幕亮灭 / 解锁时立即校验一次并切换轮询间隔；
 *  3) 昼夜状态变化、亮屏唤醒、高德刚出现（进程从无到有）、高德被安装/更新、
 *     或距上次发送 >=15 秒时发广播（周期重申，覆盖高德晚启动 / 休眠唤醒错过广播的场景）。
 *
 * Android 8.0+ 后台服务限制：必须用 startForegroundService() 启动，并在服务创建后
 * 5 秒内调用 startForeground()；这里通过 NotificationChannel 发布常驻低优先级通知。
 */
public class LampObserverService extends Service {

    private static final String TAG = "LampObserverService";

    private static final String CHANNEL_ID = "aion_daynight_channel";
    private static final CharSequence CHANNEL_NAME = "昼夜自动跟随";
    private static final int NOTIFICATION_ID = 20261221;

    /** Settings.Secure 中车机昼夜设置键（v0.3.5：跟随车机昼夜设置，不再看车灯） */
    private static final String KEY_UI_NIGHT_MODE = "ui_night_mode";

    /** 兜底轮询间隔：亮屏 15 秒（ContentObserver 正常工作时几乎用不到） */
    private static final long POLL_INTERVAL_SCREEN_ON_MS = 15_000L;
    /** 兜底轮询间隔：灭屏 30 秒，进一步降低空转 */
    private static final long POLL_INTERVAL_SCREEN_OFF_MS = 30_000L;

    /** 上一次已处理的车机昼夜状态（1=夜间, 0=日间）；-1 表示尚未初始化，首次检查必然应用一次 */
    private int lastNight = -1;
    /** 上次实际发送昼夜广播的时间（elapsedRealtime）；状态未变时距此 >=15s 也重申一次 */
    private long lastSentAt = 0L;
    /**
     * 状态未变时的周期重申间隔（2026-12-24：60s → 15s）。
     * 高德晚启动 / 被强杀后重启 / 休眠唤醒后错过广播时，靠它在 15 秒内补上。
     */
    private static final long REASSERT_INTERVAL_MS = 15_000L;
    private boolean observerRegistered = false;
    private boolean screenReceiverRegistered = false;
    private boolean packageReceiverRegistered = false;
    /** 上一次检查时高德进程是否在跑；false→true 表示高德刚起来，立即补发一次 */
    private boolean amapRunning = false;
    /** 销毁或主动停服后不再接受迟到回调；下次启动重新启用。 */
    private boolean destroyed = false;
    private boolean stopped = false;
    /** 合并同一批亮屏/包变化/配置事件，避免多个检查任务叠加。 */
    private boolean pendingForce = false;

    private final Handler handler = new Handler(Looper.getMainLooper());

    /** 兜底轮询任务 */
    private final Runnable pollRunnable = new Runnable() {
        @Override
        public void run() {
            checkNow(false);
        }
    };

    /** 合并后的立即检查任务。 */
    private final Runnable checkRunnable = new Runnable() {
        @Override
        public void run() {
            boolean force = pendingForce;
            pendingForce = false;
            checkNow(force);
        }
    };

    private void requestCheck(boolean force) {
        if (destroyed || stopped) {
            return;
        }
        handler.removeCallbacks(checkRunnable);
        pendingForce |= force;
        handler.post(checkRunnable);
    }

    /**
     * ContentObserver：系统写入 ui_night_mode 时会回调 onChange，
     * 立即检查车机昼夜状态，不需要等兜底轮询。
     */
    private final ContentObserver lampObserver = new ContentObserver(handler) {
        @Override
        public void onChange(boolean selfChange) {
            onChange(selfChange, null);
        }

        @Override
        public void onChange(boolean selfChange, Uri uri) {
            Log.d(TAG, "ContentObserver onChange: " + uri);
            requestCheck(false);
        }
    };

    /**
     * 亮/灭屏 + 解锁监听：立即校验一次，并按新的屏幕状态重排兜底轮询间隔。
     * 亮屏（多来自休眠唤醒）与解锁（USER_PRESENT）都强制重申一次，
     * 补上休眠/锁屏期间错过的昼夜切换。
     */
    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent == null ? null : intent.getAction();
            Log.d(TAG, "screen state changed: " + action);
            boolean wake = Intent.ACTION_SCREEN_ON.equals(action)
                    || Intent.ACTION_USER_PRESENT.equals(action);
            requestCheck(wake);
        }
    };

    /**
     * 高德包安装/更新/卸载监听（动态注册，Android 8+ 隐式广播限制下静态注册收不到 PACKAGE_ADDED）。
     * 高德更新或重装后进程会重启，重启前发的广播等于白发 —— 这里立刻补发一次。
     */
    private final BroadcastReceiver packageReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent == null ? null : intent.getAction();
            Uri data = intent == null ? null : intent.getData();
            String pkg = data == null ? null : data.getSchemeSpecificPart();
            if (!DayNightController.isAmapPackage(pkg)) {
                Log.d(TAG, "package event ignored: " + action + " pkg=" + pkg);
                return;
            }
            Log.i(TAG, "amap package event: " + action + " pkg=" + pkg + " -> force re-send");
            requestCheck(true);
        }
    };

    /**
     * 统一启动入口：Android 8.0+ 用 startForegroundService，低版本用 startService。
     * 调用方（BootReceiver / 设置页）无需关心版本差异。
     */
    public static void start(Context context) {
        if (context == null) {
            return;
        }
        Intent intent = new Intent(context, LampObserverService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent);
        } else {
            context.startService(intent);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        Log.i(TAG, "onCreate");
        destroyed = false;
        stopped = false;
        pendingForce = false;
        createNotificationChannel();
        // 必须在启动后短时间内调用，避免 Android 8+ 判定为 ANR / 后台服务违规
        startForeground(NOTIFICATION_ID, buildNotification());
        registerLampObserver();
        registerScreenReceiver();
        registerPackageReceiver();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Log.i(TAG, "onStartCommand");
        // 防止重复 start 导致多个检查/轮询任务叠加；被重新拉起时强制重申一次
        stopped = false;
        handler.removeCallbacks(checkRunnable);
        handler.removeCallbacks(pollRunnable);
        pendingForce = true;
        handler.post(checkRunnable);
        // 被系统杀死后自动重建；与开机自启开关配合
        return START_STICKY;
    }

    /**
     * 系统配置变化（昼夜切换会改 uiMode）时立即检查——车机切「白天/夜晚」立即跟随。
     */
    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        Log.d(TAG, "onConfigurationChanged: uiMode=" + Integer.toHexString(newConfig.uiMode));
        requestCheck(false);
    }

    /**
     * 核心检查逻辑：开关判断 → 读车机昼夜 → 变化/强制/高德刚出现/距上次发送 >=15s 时发广播 → 排下一次轮询。
     * 只在变化时发会漏掉「高德晚启动、服务被休眠杀掉后唤醒」等错过广播的场景，故加周期重申。
     */
    private void checkNow(boolean force) {
        if (destroyed || stopped) {
            return;
        }
        handler.removeCallbacks(pollRunnable);
        handler.removeCallbacks(checkRunnable);
        pendingForce = false;
        boolean active = true;
        try {
            if (!DayNightController.isAutoFollowEnabled(this)) {
                Log.i(TAG, "auto follow disabled, stop service");
                active = false;
                stopped = true;
                stopSelf();
                return;
            }

            // v0.3.5：跟随车机昼夜设置（Configuration.uiMode / ui_night_mode），不看车灯
            int current = DayNightController.isSystemNight(this) ? 1 : 0;
            // 高德进程从无到有（刚启动 / 被强杀后重启 / 更新后重启）：立刻补发一次
            boolean amapNow = DayNightController.isAmapProcessRunning(this);
            boolean amapAppeared = amapNow && !amapRunning;
            amapRunning = amapNow;
            long now = android.os.SystemClock.elapsedRealtime();
            boolean changed = current != lastNight;
            boolean reassert = now - lastSentAt >= REASSERT_INTERVAL_MS;
            if (changed || force || reassert || amapAppeared) {
                Log.i(TAG, "send day/night: night=" + current + " changed=" + changed
                        + " force=" + force + " reassert=" + reassert
                        + " amapAppeared=" + amapAppeared);
                // 判定、去重和发送使用同一次采样；只有发送成功才更新去重记录，失败由下一轮重试。
                try {
                    DayNightController.sendDayNightMode(this, DayNightController.modeForSystemNight(current == 1));
                    lastNight = current;
                    lastSentAt = now;
                } catch (RuntimeException e) {
                    Log.w(TAG, "send day/night failed: " + e);
                }
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "check failed: " + e);
        } finally {
            if (active && !destroyed) {
                scheduleNextPoll();
            }
        }
    }

    private void scheduleNextPoll() {
        if (destroyed || stopped) {
            return;
        }
        handler.removeCallbacks(pollRunnable);
        handler.postDelayed(pollRunnable, nextPollInterval());
    }

    /** 根据屏幕状态选择兜底轮询间隔：亮屏 15s，灭屏 30s */
    private long nextPollInterval() {
        boolean interactive;
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            interactive = pm == null || pm.isInteractive();
        } catch (RuntimeException e) {
            Log.w(TAG, "read interactive state failed: " + e);
            interactive = true;
        }
        return interactive ? POLL_INTERVAL_SCREEN_ON_MS : POLL_INTERVAL_SCREEN_OFF_MS;
    }

    private void registerLampObserver() {
        if (observerRegistered) {
            return;
        }
        try {
            Uri uri = Settings.Secure.getUriFor(KEY_UI_NIGHT_MODE);
            getContentResolver().registerContentObserver(uri, false, lampObserver);
            observerRegistered = true;
            Log.i(TAG, "ContentObserver registered: " + uri);
        } catch (Exception e) {
            // 注册失败时仍由低频兜底轮询兜底
            Log.w(TAG, "register ContentObserver failed: " + e.getMessage());
        }
    }

    private void unregisterLampObserver() {
        if (!observerRegistered) {
            return;
        }
        try {
            getContentResolver().unregisterContentObserver(lampObserver);
        } catch (Exception e) {
            Log.w(TAG, "unregister ContentObserver failed: " + e.getMessage());
        }
        observerRegistered = false;
    }

    private void registerScreenReceiver() {
        if (screenReceiverRegistered) {
            return;
        }
        try {
            IntentFilter filter = new IntentFilter();
            filter.addAction(Intent.ACTION_SCREEN_ON);
            filter.addAction(Intent.ACTION_SCREEN_OFF);
            filter.addAction(Intent.ACTION_USER_PRESENT);
            registerReceiver(screenReceiver, filter);
            screenReceiverRegistered = true;
        } catch (Exception e) {
            Log.w(TAG, "register screen receiver failed: " + e.getMessage());
        }
    }

    private void unregisterScreenReceiver() {
        if (!screenReceiverRegistered) {
            return;
        }
        try {
            unregisterReceiver(screenReceiver);
        } catch (Exception e) {
            Log.w(TAG, "unregister screen receiver failed: " + e.getMessage());
        }
        screenReceiverRegistered = false;
    }

    /** 动态注册包事件监听（PACKAGE_ADDED/REPLACED/REMOVED 必须带 data scheme=package 才收得到） */
    private void registerPackageReceiver() {
        if (packageReceiverRegistered) {
            return;
        }
        try {
            IntentFilter filter = new IntentFilter();
            filter.addAction(Intent.ACTION_PACKAGE_ADDED);
            filter.addAction(Intent.ACTION_PACKAGE_REPLACED);
            filter.addAction(Intent.ACTION_PACKAGE_REMOVED);
            filter.addDataScheme("package");
            registerReceiver(packageReceiver, filter);
            packageReceiverRegistered = true;
            Log.i(TAG, "package receiver registered (amap install/replace)");
        } catch (Exception e) {
            Log.w(TAG, "register package receiver failed: " + e.getMessage());
        }
    }

    private void unregisterPackageReceiver() {
        if (!packageReceiverRegistered) {
            return;
        }
        try {
            unregisterReceiver(packageReceiver);
        } catch (Exception e) {
            Log.w(TAG, "unregister package receiver failed: " + e.getMessage());
        }
        packageReceiverRegistered = false;
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("跟随车机昼夜设置并自动切换导航昼夜模式");
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) {
                manager.createNotificationChannel(channel);
            }
        }
    }

    private Notification buildNotification() {
        // 使用系统内置图标，避免引入第三方库或新增资源文件
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return new Notification.Builder(this, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.ic_menu_day)
                    .setContentTitle("昼夜自动跟随")
                    .setContentText("跟随车机昼夜模式")
                    .setOngoing(true)
                    .setCategory(Notification.CATEGORY_SERVICE)
                    .build();
        }
        // API 24/25 兼容分支（该构造器在较新 API 上已废弃，但 compileSdk 28 仍可编译）
        return new Notification.Builder(this)
                .setSmallIcon(android.R.drawable.ic_menu_day)
                .setContentTitle("昼夜自动跟随")
                .setContentText("跟随车机昼夜模式")
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .build();
    }

    @Override
    public void onDestroy() {
        Log.i(TAG, "onDestroy");
        destroyed = true;
        stopped = true;
        pendingForce = false;
        handler.removeCallbacks(checkRunnable);
        handler.removeCallbacks(pollRunnable);
        unregisterLampObserver();
        unregisterScreenReceiver();
        unregisterPackageReceiver();
        stopForeground(true);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        // 纯后台监听服务，不提供绑定
        return null;
    }
}
