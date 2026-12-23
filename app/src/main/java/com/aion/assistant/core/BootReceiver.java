package com.aion.assistant.core;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import com.aion.assistant.daynight.DayNightController;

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

        // 高德日夜同步：开机 0/3/8/15/30/60/120s 各补发一次（等高德起来后显式广播）
        try {
            DayNightController.scheduleBootRetries(context);
        } catch (Throwable t) {
            Log.w(TAG, "scheduleBootRetries failed: " + t);
        }
    }
}
