package com.aion.assistant.daynight;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * 开机自启接收器：昼夜自动跟随模块。
 *
 * 机制：开机广播到达时，只有用户在 SharedPreferences 中显式开启过自动跟随
 * （DayNightController.isAutoFollowEnabled == true）才启动 LampObserverService，
 * 避免默认情况下无谓地占用前台通知和电量。
 *
 * 注意：Android 8.0+ 后台服务限制由 LampObserverService.start() 内部统一处理
 * （startForegroundService + startForeground + NotificationChannel）。
 */
public class LampBootReceiver extends BroadcastReceiver {

    private static final String TAG = "LampBootReceiver";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) {
            return;
        }
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_USER_UNLOCKED.equals(action)) {
            return;
        }
        if (!DayNightController.isAutoFollowEnabled(context)) {
            Log.i(TAG, "auto follow disabled, skip start on " + action);
            return;
        }
        Log.i(TAG, "auto follow enabled, start LampObserverService on " + action);
        LampObserverService.start(context);
    }
}
