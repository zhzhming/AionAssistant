package com.aion.assistant.wallpaper;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 车机壁纸模块配置中心。
 *
 * <p>全部状态只存本地 SharedPreferences，不联网、不读任何在线配置。
 * 壁纸引擎（{@link AionWallpaperService}）与设置页（com.aion.assistant.ui.WallpaperActivity）
 * 通过本类交换数据；写入前不需要调用 commit()，apply() 即可，
 * 引擎侧注册了 OnSharedPreferenceChangeListener 会立即收到通知。</p>
 *
 * <p>字段说明：</p>
 * <ul>
 *   <li>enabled：总开关；只有开启时才允许 attachSelf / 开机自恢复</li>
 *   <li>day_path / night_path：日间 / 夜间图源（本地文件绝对路径）</li>
 *   <li>day_is_video / night_is_video：对应图源是否为视频（mp4）</li>
 *   <li>crop_fx / crop_fy：裁剪焦点（0~1，0.5=正中）</li>
 *   <li>crop_zoom：缩放倍数（0.05~6）</li>
 *   <li>orig_component：接管前的原壁纸组件 flatten 字符串，用于还原</li>
 *   <li>engine_refresh_token：刷新令牌；每次 attach 递增，引擎收到变化后强制重绘</li>
 * </ul>
 */
public final class WallpaperPrefs {

    public static final String PREFS_NAME = "aion_wallpaper";

    public static final String KEY_ENABLED = "enabled";
    public static final String KEY_DAY_PATH = "day_path";
    public static final String KEY_NIGHT_PATH = "night_path";
    public static final String KEY_DAY_IS_VIDEO = "day_is_video";
    public static final String KEY_NIGHT_IS_VIDEO = "night_is_video";
    public static final String KEY_CROP_FX = "crop_fx";
    public static final String KEY_CROP_FY = "crop_fy";
    public static final String KEY_CROP_ZOOM = "crop_zoom";
    public static final String KEY_ORIG_COMPONENT = "orig_component";
    public static final String KEY_ENGINE_REFRESH_TOKEN = "engine_refresh_token";

    /** 日间 / 夜间图源默认值：留空，由用户在设置页选择 */
    public static final String DEFAULT_PATH = "";
    public static final float DEFAULT_FOCUS = 0.5f;
    public static final float DEFAULT_ZOOM = 1.0f;
    public static final float MIN_ZOOM = 0.05f;
    public static final float MAX_ZOOM = 6.0f;

    /** 还原兜底：原组件读不到时先试它，再失败才 clear() */
    public static final String FALLBACK_COMPONENT =
            "com.rightware.kanzi.carmodel/.LiveWallpaperService";

    private WallpaperPrefs() {
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public static boolean isEnabled(Context context) {
        return prefs(context).getBoolean(KEY_ENABLED, false);
    }

    public static void setEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply();
    }

    public static String getDayPath(Context context) {
        return prefs(context).getString(KEY_DAY_PATH, DEFAULT_PATH);
    }

    public static void setDayPath(Context context, String path) {
        prefs(context).edit().putString(KEY_DAY_PATH, path == null ? DEFAULT_PATH : path).apply();
    }

    public static String getNightPath(Context context) {
        return prefs(context).getString(KEY_NIGHT_PATH, DEFAULT_PATH);
    }

    public static void setNightPath(Context context, String path) {
        prefs(context).edit().putString(KEY_NIGHT_PATH, path == null ? DEFAULT_PATH : path).apply();
    }

    public static boolean isDayVideo(Context context) {
        return prefs(context).getBoolean(KEY_DAY_IS_VIDEO, false);
    }

    public static void setDayVideo(Context context, boolean video) {
        prefs(context).edit().putBoolean(KEY_DAY_IS_VIDEO, video).apply();
    }

    public static boolean isNightVideo(Context context) {
        return prefs(context).getBoolean(KEY_NIGHT_IS_VIDEO, false);
    }

    public static void setNightVideo(Context context, boolean video) {
        prefs(context).edit().putBoolean(KEY_NIGHT_IS_VIDEO, video).apply();
    }

    public static float getFocusX(Context context) {
        return clampFocus(prefs(context).getFloat(KEY_CROP_FX, DEFAULT_FOCUS));
    }

    public static void setFocusX(Context context, float fx) {
        prefs(context).edit().putFloat(KEY_CROP_FX, clampFocus(fx)).apply();
    }

    public static float getFocusY(Context context) {
        return clampFocus(prefs(context).getFloat(KEY_CROP_FY, DEFAULT_FOCUS));
    }

    public static void setFocusY(Context context, float fy) {
        prefs(context).edit().putFloat(KEY_CROP_FY, clampFocus(fy)).apply();
    }

    public static float getZoom(Context context) {
        return clampZoom(prefs(context).getFloat(KEY_CROP_ZOOM, DEFAULT_ZOOM));
    }

    public static void setZoom(Context context, float zoom) {
        prefs(context).edit().putFloat(KEY_CROP_ZOOM, clampZoom(zoom)).apply();
    }

    /** Source path and media type become visible as one preference transaction. */
    public static void setSource(Context context, boolean day, String path, boolean video) {
        prefs(context).edit()
                .putString(day ? KEY_DAY_PATH : KEY_NIGHT_PATH, path == null ? DEFAULT_PATH : path)
                .putBoolean(day ? KEY_DAY_IS_VIDEO : KEY_NIGHT_IS_VIDEO, video).apply();
    }

    /** One crop transaction per completed interaction; never per drag step. */
    public static void setCrop(Context context, float fx, float fy, float zoom) {
        prefs(context).edit().putFloat(KEY_CROP_FX, clampFocus(fx))
                .putFloat(KEY_CROP_FY, clampFocus(fy))
                .putFloat(KEY_CROP_ZOOM, clampZoom(zoom)).apply();
    }

    public static String getOriginalComponent(Context context) {
        return prefs(context).getString(KEY_ORIG_COMPONENT, "");
    }

    public static void setOriginalComponent(Context context, String flattened) {
        prefs(context).edit().putString(KEY_ORIG_COMPONENT,
                flattened == null ? "" : flattened).apply();
    }

    public static long getEngineRefreshToken(Context context) {
        return prefs(context).getLong(KEY_ENGINE_REFRESH_TOKEN, 0L);
    }

    public static void bumpEngineRefreshToken(Context context) {
        prefs(context).edit().putLong(KEY_ENGINE_REFRESH_TOKEN,
                getEngineRefreshToken(context) + 1L).apply();
    }

    public static void registerListener(Context context,
                                        SharedPreferences.OnSharedPreferenceChangeListener listener) {
        prefs(context).registerOnSharedPreferenceChangeListener(listener);
    }

    public static void unregisterListener(Context context,
                                          SharedPreferences.OnSharedPreferenceChangeListener listener) {
        prefs(context).unregisterOnSharedPreferenceChangeListener(listener);
    }

    /** 焦点只允许 0~1，避免异常配置导致画面移出屏幕。 */
    public static float clampFocus(float value) {
        if (Float.isNaN(value)) {
            return DEFAULT_FOCUS;
        }
        return Math.max(0f, Math.min(1f, value));
    }

    /** 缩放限制在 [0.05, 6]，与引擎矩阵计算共用同一套边界。 */
    public static float clampZoom(float value) {
        if (Float.isNaN(value)) {
            return DEFAULT_ZOOM;
        }
        return Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, value));
    }
}
