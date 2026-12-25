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
 * 2026-12-24：
 *  - 只有「真开机」(BOOT_COMPLETED / LOCKED_BOOT_COMPLETED) 才排 0/3/8/15/30/60/120s 补发，
 *    解锁 / 时间变化 / 自身被更新只拉起服务（onStartCommand 会强制重申一次），
 *    避免每次解锁都多打 7 次广播；
 *  - 新增 ACTION_MY_PACKAGE_REPLACED（本 App 被覆盖安装后服务被杀，靠它拉回来）；
 *  - 新增 ACTION_DATE_CHANGED（跨天 0 点，系统会发这个豁免隐式广播，用作跨天补发触发点）；
 *  - 整个 onReceive 包 try/catch：LOCKED_BOOT_COMPLETED 等早期广播里读 prefs 可能抛异常，
 *    绝不让接收器崩掉（崩了会弹 ANR 对话框）。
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
        // 休眠唤醒不走 BOOT_COMPLETED，服务还可能已被杀：解锁/亮屏后解锁/时间变化
        // 这几个隐式广播豁免 action 也用来把服务拉回来并补发（Android 8+ 可静态注册）
        boolean boot = Intent.ACTION_BOOT_COMPLETED.equals(action)
                || Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(action);
        if (!boot
                && !Intent.ACTION_USER_UNLOCKED.equals(action)
                && !Intent.ACTION_USER_PRESENT.equals(action)
                && !Intent.ACTION_TIME_CHANGED.equals(action)
                && !Intent.ACTION_TIMEZONE_CHANGED.equals(action)
                && !Intent.ACTION_DATE_CHANGED.equals(action)
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            return;
        }
        try {
            if (!DayNightController.isAutoFollowEnabled(context)) {
                Log.i(TAG, "auto follow disabled, skip start on " + action);
                return;
            }
            Log.i(TAG, "auto follow enabled, start LampObserverService on " + action);
            try {
                LampObserverService.start(context);
            } finally {
                if (boot) {
                    // 服务启动失败也保留「等高德起来」的开机补发。
                    DayNightController.scheduleBootRetries(context);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "onReceive failed: " + action + " " + t);
        }
    }
}
