package com.aion.assistant.daynight;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

/**
 * 车灯状态监听前台服务。
 *
 * 机制来源：车灯信号来自 Settings.System "key_lamp_status"（实测 0/1 变化），
 * 该 key 不是标准 Android 广播，无法注册 receiver 监听变化，因此采用 Handler 定时轮询
 * （默认每 5 秒一次）；只有状态真正变化时才调用 DayNightController.applyByLamp() 发广播，
 * 避免每 5 秒重复给高德/飞音发送相同模式。
 *
 * Android 8.0+ 后台服务限制：必须用 startForegroundService() 启动，并在服务创建后
 * 5 秒内调用 startForeground()；这里通过 NotificationChannel 发布常驻低优先级通知。
 */
public class LampObserverService extends Service {

    private static final String TAG = "LampObserverService";

    private static final String CHANNEL_ID = "aion_daynight_channel";
    private static final CharSequence CHANNEL_NAME = "昼夜自动跟随";
    private static final int NOTIFICATION_ID = 20261221;
    /** 轮询间隔：5 秒 */
    private static final long POLL_INTERVAL_MS = 5000L;

    /** 上一次已处理的车灯状态；-1 表示尚未初始化，首次轮询必然应用一次 */
    private int lastLampStatus = -1;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable pollRunnable = new Runnable() {
        @Override
        public void run() {
            // 用户随时可能关闭自动跟随；关闭后停止服务，不再占用前台通知
            if (!DayNightController.isAutoFollowEnabled(LampObserverService.this)) {
                Log.i(TAG, "auto follow disabled, stop service");
                stopSelf();
                return;
            }

            int current = DayNightController.readLampStatus(LampObserverService.this);
            if (current != lastLampStatus) {
                Log.i(TAG, "lamp status changed: " + lastLampStatus + " -> " + current);
                lastLampStatus = current;
                DayNightController.applyByLamp(LampObserverService.this);
            }
            // 持续轮询
            handler.postDelayed(this, POLL_INTERVAL_MS);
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
        createNotificationChannel();
        // 必须在启动后短时间内调用，避免 Android 8+ 判定为 ANR / 后台服务违规
        startForeground(NOTIFICATION_ID, buildNotification());
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Log.i(TAG, "onStartCommand");
        // 防止重复 start 导致多个轮询任务叠加
        handler.removeCallbacks(pollRunnable);
        handler.post(pollRunnable);
        // 被系统杀死后自动重建；与开机自启开关配合
        return START_STICKY;
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("监听车灯状态并自动切换导航昼夜模式");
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
                    .setContentText("正在监听车灯状态")
                    .setOngoing(true)
                    .setCategory(Notification.CATEGORY_SERVICE)
                    .build();
        }
        // API 24/25 兼容分支（该构造器在较新 API 上已废弃，但 compileSdk 28 仍可编译）
        return new Notification.Builder(this)
                .setSmallIcon(android.R.drawable.ic_menu_day)
                .setContentTitle("昼夜自动跟随")
                .setContentText("正在监听车灯状态")
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .build();
    }

    @Override
    public void onDestroy() {
        Log.i(TAG, "onDestroy");
        handler.removeCallbacks(pollRunnable);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        // 纯后台轮询服务，不提供绑定
        return null;
    }
}
