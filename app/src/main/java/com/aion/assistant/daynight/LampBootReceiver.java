package com.aion.assistant.daynight;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * 开机自启接收器：昼夜自动跟随模块。
 *
 * 机制：开机广播到达时，只要 DayNightController.isAutoFollowEnabled 为 true
 * （当前默认开启，可被用户关闭）就启动 LampObserverService；关闭后不再拉起服务，
 * 避免无谓占用前台通知和电量。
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
