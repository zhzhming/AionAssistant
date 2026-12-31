package com.aion.assistant.wallpaper;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

/**
 * 开机后自动恢复车机壁纸。
 *
 * <p>开机时 WallpaperManagerService 和车模壁纸服务都要一段时间才就绪，直接 attach 会失败。
 * 所以这里每秒轮询一次：等原组件（备份的组件，或车模兜底组件）在 PackageManager 里可见、
 * 且系统壁纸服务已返回 WallpaperInfo 后，再延迟 2 秒调用
 * {@link WallpaperController#restoreTakeoverIfNeeded(Context)}。</p>
 *
 * <p>最多轮询 60 次（1 分钟）；总开关关闭时完全不动作。</p>
 */
public class WallpaperBootReceiver extends BroadcastReceiver {

    private static final String TAG = "AionWallpaper";

    private static final long POLL_INTERVAL_MS = 1000L;
    private static final long ATTACH_DELAY_MS = 2000L;
    private static final int MAX_POLLS = 60;

    // Receiver 实例可能不同；进程主线程上只保留一个自动恢复批次。
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static Recovery pending;

    @Override
    public void onReceive(Context context, Intent intent) {
        Context app = context.getApplicationContext();
        if (pending != null || !WallpaperPrefs.isEnabled(app)) return;
        Recovery next = new Recovery(app);
        pending = next;
        WallpaperPrefs.registerListener(app, next);
        next.run();
    }

    private static final class Recovery implements Runnable, SharedPreferences.OnSharedPreferenceChangeListener {
        private final Context app;
        private int attempts;
        private boolean ready;

        Recovery(Context app) { this.app = app; }

        @Override public void onSharedPreferenceChanged(SharedPreferences prefs, String key) {
            if (key == null || WallpaperPrefs.KEY_ENABLED.equals(key)) {
                if (!WallpaperPrefs.isEnabled(app)) finish();
            }
        }

        private void finish() {
            if (pending != this) return;
            pending = null;
            MAIN.removeCallbacks(this);
            WallpaperPrefs.unregisterListener(app, this);
        }

        @Override public void run() {
            if (pending != this) return;
            if (!WallpaperPrefs.isEnabled(app)) { finish(); return; }
            if (ready) {
                finish();
                WallpaperController.restoreTakeoverIfNeeded(app);
            } else if (componentReady(app)) {
                ready = true;
                if (!MAIN.postDelayed(this, ATTACH_DELAY_MS)) finish();
            } else if (++attempts < MAX_POLLS) {
                if (!MAIN.postDelayed(this, POLL_INTERVAL_MS)) finish();
            } else {
                Log.w(TAG, "BootReceiver: original component not ready, give up");
                finish();
            }
        }
    }

    /** 原组件（或车模兜底组件）是否已安装 / 启用；同时确认系统壁纸服务已就绪。 */
    private static boolean componentReady(Context context) {
        if (WallpaperController.currentComponent(context) == null) {
            return false;
        }
        String stored = WallpaperPrefs.getOriginalComponent(context);
        if (stored == null || stored.length() == 0 || WallpaperController.STATIC_ORIGINAL.equals(stored)) {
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
