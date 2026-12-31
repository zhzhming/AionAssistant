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
 *       确认无动态组件时记录静态基线；还原时回到系统默认壁纸，不复用旧动态备份。</li>
 *   <li>如果当前已经是我们组件，attach 时在主组件和 {@link AionWallpaperServiceAlt} 之间交替，
 *       强制系统重新 bind（onSurfaceCreated → 重绘）。</li>
 * </ol>
 */
public final class WallpaperController {

    private static final String TAG = "AionWallpaper";

    // 不是可展开的 ComponentName；与旧版无记录的空串区分。
    static final String STATIC_ORIGINAL = "@static";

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
            return readCurrentComponent(context);
        } catch (Throwable t) {
            Log.w(TAG, "currentComponent failed: " + t);
            return null;
        }
    }

    // 调用失败向接管入口传播，不能当作静态壁纸覆盖恢复记录。
    private static ComponentName readCurrentComponent(Context context) {
        android.app.WallpaperInfo info = android.app.WallpaperManager.getInstance(context)
                .getWallpaperInfo();
        return info == null ? null : info.getComponent();
    }

    /** 当前壁纸是否已经是我们的组件（主 / Alt 都算）。 */
    public static boolean isOurWallpaper(Context context) {
        ComponentName current = currentComponent(context);
        return ourComponent(context).equals(current) || ourAltComponent(context).equals(current);
    }

    /**
     * 开启 / 强制重绑：只读取一次当前组件；接管外部壁纸时更新本轮恢复记录。
     * 若已接管，则在主 / Alt 之间交替，避免向系统重复请求当前组件。
     *
     * @return true = 反射调用成功（系统是否最终 bind 成功由 logcat 确认）
     */
    public static boolean attachSelf(Context context) {
        Context app = context.getApplicationContext();
        if (!WallpaperPrefs.isEnabled(app)) {
            Log.w(TAG, "attachSelf: disabled, skip");
            return false;
        }
        ComponentName current;
        try {
            current = readCurrentComponent(app);
        } catch (Throwable t) {
            Log.w(TAG, "attachSelf: cannot read current wallpaper, skip", t);
            return false;
        }
        return attachFrom(app, current, false);
    }

    private static boolean attachFrom(Context app, ComponentName current, boolean rebindOnly) {
        ComponentName main = ourComponent(app);
        ComponentName alt = ourAltComponent(app);
        boolean onMain = main.equals(current);
        if (!onMain && !alt.equals(current)) {
            if (rebindOnly) return false;
            String original = current == null ? STATIC_ORIGINAL : current.flattenToString();
            WallpaperPrefs.setOriginalComponent(app, original);
            Log.i(TAG, "rememberOriginal: " + original);
        }
        ComponentName target = onMain ? alt : main;
        WallpaperPrefs.bumpEngineRefreshToken(app);
        boolean ok = setComponent(app, target);
        Log.i(TAG, "attachSelf -> " + target.flattenToString() + " result=" + ok);
        return ok;
    }

    /** 开机恢复不触发主/备强制切换，两次自动恢复不能重复接管已绑定壁纸。 */
    static void restoreTakeoverIfNeeded(Context app) {
        if (!WallpaperPrefs.isEnabled(app)) return;
        try {
            ComponentName current = readCurrentComponent(app);
            if (current != null && !ourComponent(app).equals(current) && !ourAltComponent(app).equals(current)) {
                attachFrom(app, current, false);
            }
        } catch (RuntimeException failure) {
            Log.w(TAG, "automatic takeover skipped", failure);
        }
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
     * 还原原壁纸：已知静态基线走 clear() 恢复系统默认（不保存静态图片）；
     * 动态或旧版无记录仍走备份组件 → 车模兜底组件 → clear()。
     *
     * @return true = 恢复请求已提交，不保证最终显示
     */
    public static boolean restoreOriginal(Context context) {
        Context app = context.getApplicationContext();
        // 手动恢复即退出自动接管。失败也保留关闭意图，避免页面重建时再次绑定。
        WallpaperPrefs.setEnabled(app, false);
        String stored = WallpaperPrefs.getOriginalComponent(app);
        if (STATIC_ORIGINAL.equals(stored)) {
            return restoreDefault(app);
        }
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
        return restoreDefault(app);
    }

    private static boolean restoreDefault(Context app) {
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
        Context app = context.getApplicationContext();
        if (WallpaperPrefs.isEnabled(app)) {
            attachFrom(app, currentComponent(app), true);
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
