package com.aion.assistant.wallpaper;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;

import java.lang.reflect.Method;

/**
 * 车机壁纸切换 / 还原核心。
 *
 * <p>机制（已实证，勿自创）：</p>
 * <ol>
 *   <li>{@code WallpaperManager.class.getDeclaredMethod("setWallpaperComponent", ComponentName.class)}
 *       反射调用；platform 签名 system app 自动持有 SET_WALLPAPER_COMPONENT，无需在 manifest 声明。</li>
 *   <li>切换前先读 {@code getWallpaperInfo().getComponent().flattenToString()} 备份原组件；
 *       还原时按「备份 → 车模兜底组件 → clear()」三级回退。</li>
 *   <li>如果当前已经是我们组件，attach 时改用 {@link AionWallpaperServiceAlt} 子类，
 *       强制系统重新 bind（onSurfaceCreated → 重绘）。</li>
 * </ol>
 */
public final class WallpaperController {

    private static final String TAG = "AionWallpaper";

    /** setWallpaperComponent 反射方法缓存（volatile 保证跨线程可见）。 */
    private static volatile Method sSetWallpaperComponent;

    private WallpaperController() {
    }

    /** 我们的主壁纸组件。 */
    public static ComponentName ourComponent(Context context) {
        return new ComponentName(context.getPackageName(), AionWallpaperService.class.getName());
    }

    /** 强制重绑用的备用组件（空子类）。 */
    public static ComponentName ourAltComponent(Context context) {
        return new ComponentName(context.getPackageName(), AionWallpaperServiceAlt.class.getName());
    }

    /** 当前系统壁纸组件；不是动态壁纸 / 读不到时返回 null。 */
    public static ComponentName currentComponent(Context context) {
        try {
            android.app.WallpaperManager wm = android.app.WallpaperManager.getInstance(context);
            android.app.WallpaperInfo info = wm.getWallpaperInfo();
            if (info == null) {
                return null;
            }
            return info.getComponent();
        } catch (Throwable t) {
            Log.w(TAG, "currentComponent failed: " + t);
            return null;
        }
    }

    /** 当前壁纸是否已经是我们的组件（主 / Alt 都算）。 */
    public static boolean isOurWallpaper(Context context) {
        ComponentName current = currentComponent(context);
        if (current == null) {
            return false;
        }
        String cls = current.getClassName();
        return AionWallpaperService.class.getName().equals(cls)
                || AionWallpaperServiceAlt.class.getName().equals(cls);
    }

    /**
     * 记住当前原壁纸组件到 prefs。
     * 只在「当前不是我们组件」时调用，避免把我们的组件误当原组件备份。
     *
     * @return 备份下来的 flatten 字符串；读不到返回空串
     */
    public static String rememberOriginal(Context context) {
        ComponentName current = currentComponent(context);
        if (current == null || isOurWallpaper(context)) {
            return "";
        }
        String flattened = current.flattenToString();
        WallpaperPrefs.setOriginalComponent(context, flattened);
        Log.i(TAG, "rememberOriginal: " + flattened);
        return flattened;
    }

    /**
     * 开启 / 刷新壁纸：先备份原组件（若还没备份），再反射 setWallpaperComponent。
     * 若当前已经是我们组件，改用 Alt 子类强制系统重新 bind → onSurfaceCreated 重绘。
     *
     * @return true = 反射调用成功（系统是否最终 bind 成功由 logcat 确认）
     */
    public static boolean attachSelf(Context context) {
        Context app = context.getApplicationContext();
        if (!WallpaperPrefs.isEnabled(app)) {
            Log.w(TAG, "attachSelf: disabled, skip");
            return false;
        }
        if (!isOurWallpaper(app)) {
            rememberOriginal(app);
        }
        ComponentName target = isOurWallpaper(app) ? ourAltComponent(app) : ourComponent(app);
        WallpaperPrefs.bumpEngineRefreshToken(app);
        boolean ok = setComponent(app, target);
        Log.i(TAG, "attachSelf -> " + target.flattenToString() + " result=" + ok);
        return ok;
    }

    /**
     * 应用当前配置：打开开关时调用；如果已经接管则只 bump token 让引擎重绘。
     */
    public static void applyCurrent(Context context) {
        Context app = context.getApplicationContext();
        if (!WallpaperPrefs.isEnabled(app)) {
            return;
        }
        if (isOurWallpaper(app)) {
            // 已绑定：只递增刷新令牌；引擎侧 OnSharedPreferenceChangeListener 会触发 redraw
            WallpaperPrefs.bumpEngineRefreshToken(app);
        } else {
            attachSelf(app);
        }
    }

    private static boolean setComponent(Context context, ComponentName component) {
        return Boolean.TRUE.equals(requestComponent(context, component));
    }

    /** null 表示调用异常；显式 false 表示拒绝，不能因此扩大恢复回退范围。 */
    private static Boolean requestComponent(Context context, ComponentName component) {
        try {
            Method m = sSetWallpaperComponent;
            if (m == null) {
                m = android.app.WallpaperManager.class.getDeclaredMethod(
                        "setWallpaperComponent", ComponentName.class);
                m.setAccessible(true);
                sSetWallpaperComponent = m;
            }
            Object result = m.invoke(android.app.WallpaperManager.getInstance(context), component);
            return !Boolean.FALSE.equals(result); // 兼容 void 返回值
        } catch (Throwable t) {
            Log.e(TAG, "setWallpaperComponent failed: " + t);
            return null;
        }
    }

    /**
     * 还原原壁纸：备份组件 → 车模兜底组件 → clear() 三级回退。
     *
     * @return true = 恢复请求已提交，不保证最终显示
     */
    public static boolean restoreOriginal(Context context) {
        Context app = context.getApplicationContext();
        // 手动恢复即退出自动接管。失败也保留关闭意图，避免页面重建时再次绑定。
        WallpaperPrefs.setEnabled(app, false);
        String stored = WallpaperPrefs.getOriginalComponent(app);
        ComponentName original = null;
        if (stored != null && stored.length() > 0) {
            original = ComponentName.unflattenFromString(stored);
        }
        if (original != null) {
            Boolean result = requestComponent(app, original);
            Log.i(TAG, "restoreOriginal -> stored: " + original.flattenToString() + " result=" + result);
            if (result != null) return result;
        }
        ComponentName fallback = ComponentName.unflattenFromString(WallpaperPrefs.FALLBACK_COMPONENT);
        if (fallback != null) {
            Boolean result = requestComponent(app, fallback);
            Log.i(TAG, "restoreOriginal -> fallback: " + fallback.flattenToString() + " result=" + result);
            if (result != null) return result;
        }
        try {
            android.app.WallpaperManager.getInstance(app).clear();
            Log.i(TAG, "restoreOriginal -> clear()");
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "restoreOriginal clear failed: " + t);
            return false;
        }
    }

    /** 主 / Alt 之间切换时，把系统 binder 唤醒一次（给 Receiver 用）。 */
    public static void rebindIfNeeded(Context context) {
        if (isOurWallpaper(context)) {
            attachSelf(context);
        }
    }

    /** 主线程短提示（内部工具，设置页也有自己的 Toast；这里供 Receiver 等无 UI 场景使用）。 */
    static void toast(Context context, String text) {
        new Handler(Looper.getMainLooper()).post(() ->
                Toast.makeText(context.getApplicationContext(), text, Toast.LENGTH_SHORT).show());
    }

    /** 供外部显式拉起服务用的空 action（当前引擎由系统 bind，不需要手动 start）。 */
    public static Intent wallpaperServiceIntent(Context context) {
        return new Intent(context, AionWallpaperService.class);
    }
}
