package com.aion.assistant.core;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;
import com.aion.assistant.daynight.DayNightController;
import com.aion.assistant.daynight.LampObserverService;


/**
 * 开机广播接收器：开机后确保 ADB 状态被重新确认/恢复。
 *
 * 借鉴 BYD-ADB-Unlock 的多时机重试思路（开机 + 延时），
 * 避免厂商 ROM 在开机时把 adb_enabled 静默重置。
 */
public class BootReceiver extends BroadcastReceiver {

    private static final String TAG = "AionBoot";

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        Log.i(TAG, "onReceive: " + action);

        // 开机/解锁时读取当前 ADB 状态并记录；恢复逻辑在后续阶段补充
        // （避免在用户未配置时强行改状态）
        int adbEnabled = AdbController.readAdbEnabled(context);
        String tcpPort = AdbController.readTcpPort(context);
        Log.i(TAG, "boot state: adb_enabled=" + adbEnabled + ", tcp_port=" + tcpPort);

        com.aion.assistant.backkey.BackKeyService.startIfEnabled(context);

        // 当车机只投递主接收器时，仍按原偏好启动昼夜观察。已有服务负责合并检查。
        if (Intent.ACTION_BOOT_COMPLETED.equals(action) || Intent.ACTION_USER_UNLOCKED.equals(action)) {
            try {
                if (DayNightController.isAutoFollowEnabled(context)) {
                    LampObserverService.start(context);
                }
            } catch (RuntimeException e) {
                Log.w(TAG, "day/night startup rejected: action=" + action, e);
            }
        }
    }
}
