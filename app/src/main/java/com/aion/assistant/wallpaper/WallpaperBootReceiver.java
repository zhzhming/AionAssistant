package com.aion.assistant.wallpaper;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

/**
 * 开机后自动恢复车机壁纸。
 *
 * <p>开机时 WallpaperManagerService 和车模壁纸服务都要一段时间才就绪，直接 attach 会失败。
 * 所以这里每秒轮询一次：等原组件（备份的组件，或车模兜底组件）在 PackageManager 里可见、
 * 且系统壁纸服务已返回 WallpaperInfo 后，再延迟 2 秒调用
 * {@link WallpaperController#attachSelf(Context)}。</p>
 *
 * <p>最多轮询 60 次（1 分钟）；总开关关闭时完全不动作。</p>
 */
public class WallpaperBootReceiver extends BroadcastReceiver {

    private static final String TAG = "AionWallpaper";

    private static final long POLL_INTERVAL_MS = 1000L;
    private static final long ATTACH_DELAY_MS = 2000L;
    private static final int MAX_POLLS = 60;

    @Override
    public void onReceive(Context context, Intent intent) {
        final Context app = context.getApplicationContext();
        if (!WallpaperPrefs.isEnabled(app)) {
            Log.i(TAG, "BootReceiver: disabled, skip");
            return;
        }
        String action = intent == null ? "" : intent.getAction();
        Log.i(TAG, "BootReceiver: " + action + ", start polling original component");
        poll(app, 0);
    }

    /** 等原组件 "出现"（已安装且启用）后再延迟 2s attach。 */
    private void poll(final Context context, final int attempt) {
        if (attempt >= MAX_POLLS) {
            Log.w(TAG, "BootReceiver: original component not ready after " + MAX_POLLS + "s, give up");
            return;
        }
        if (componentReady(context)) {
            Log.i(TAG, "BootReceiver: original component ready, attach in 2s");
            new Handler(Looper.getMainLooper()).postDelayed(
                    () -> WallpaperController.attachSelf(context), ATTACH_DELAY_MS);
            return;
        }
        new Handler(Looper.getMainLooper()).postDelayed(
                () -> poll(context, attempt + 1), POLL_INTERVAL_MS);
    }

    /** 原组件（或车模兜底组件）是否已安装 / 启用；同时确认系统壁纸服务已就绪。 */
    private boolean componentReady(Context context) {
        if (WallpaperController.currentComponent(context) == null) {
            return false;
        }
        String stored = WallpaperPrefs.getOriginalComponent(context);
        if (stored == null || stored.length() == 0) {
            stored = WallpaperPrefs.FALLBACK_COMPONENT;
        }
        ComponentName target = ComponentName.unflattenFromString(stored);
        if (target == null) {
            return false;
        }
        try {
            PackageManager pm = context.getPackageManager();
            int enabled = pm.getComponentEnabledSetting(target);
            if (enabled == PackageManager.COMPONENT_ENABLED_STATE_DISABLED) {
                return false;
            }
            // 能查到 activityInfo（非 null）即认为该类存在；车模壁纸服务可能把 service 声明为
            // disabled-by-default，这时用 resolvedInfo 判空即可，不强制要求 ENABLED。
            return pm.getServiceInfo(target, 0) != null;
        } catch (Throwable t) {
            Log.d(TAG, "componentReady: " + target.flattenToString() + " -> " + t);
            return false;
        }
    }
}
