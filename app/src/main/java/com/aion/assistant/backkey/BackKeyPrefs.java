package com.aion.assistant.backkey;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

/**
 * 悬浮返回键的持久化开关（SharedPreferences）。
 *
 * 独立性：使用单独的 prefs 文件 "backkey_prefs"，不跟昼夜（daynight_prefs）等模块混用，
 * 删掉本模块也不会影响别的开关。
 *
 * 开关默认值：{@link #DEFAULT_ENABLED} = false（默认关闭，由用户在界面里手动打开）。
 * 如果总监希望「默认开启、后台隐藏」，把 DEFAULT_ENABLED 改成 true 即可，
 * isEnabled() 的默认返回值会跟着变。
 */
public final class BackKeyPrefs {

    private static final String TAG = "BackKeyPrefs";

    /** SharedPreferences 文件名 */
    private static final String PREFS_NAME = "backkey_prefs";

    /** 开关 key：悬浮返回键是否开启 */
    private static final String KEY_ENABLED = "backkey_enabled";

    /** 悬浮按钮上次停留位置 X（px）；不存在时用默认位置 */
    private static final String KEY_POS_X = "backkey_pos_x";

    /** 悬浮按钮上次停留位置 Y（px）；不存在时用默认位置 */
    private static final String KEY_POS_Y = "backkey_pos_y";

    /** 开关默认值：默认关闭 */
    public static final boolean DEFAULT_ENABLED = false;

    private BackKeyPrefs() {
        // 工具类，禁止实例化
    }

    /**
     * 读取悬浮返回键开关。
     *
     * @return true 表示开启；context 为 null 时返回默认值
     */
    public static boolean isEnabled(Context context) {
        if (context == null) {
            return DEFAULT_ENABLED;
        }
        return getPrefs(context).getBoolean(KEY_ENABLED, DEFAULT_ENABLED);
    }

    /**
     * 写入悬浮返回键开关。
     * 用 apply()：内存中的值会立刻生效（同进程马上读得到 true），磁盘写入异步完成。
     */
    public static void setEnabled(Context context, boolean enabled) {
        if (context == null) {
            return;
        }
        getPrefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply();
        Log.i(TAG, "setEnabled: " + enabled);
    }

    /**
     * 记住悬浮按钮的屏幕位置（拖动结束后调用），下次启动服务时复原。
     */
    public static void savePosition(Context context, int x, int y) {
        if (context == null) {
            return;
        }
        getPrefs(context).edit().putInt(KEY_POS_X, x).putInt(KEY_POS_Y, y).apply();
    }

    /**
     * 读取上次保存的 X 坐标。
     *
     * @param defValue 未保存过时的默认值
     */
    public static int getPosX(Context context, int defValue) {
        if (context == null) {
            return defValue;
        }
        return getPrefs(context).getInt(KEY_POS_X, defValue);
    }

    /**
     * 读取上次保存的 Y 坐标。
     *
     * @param defValue 未保存过时的默认值
     */
    public static int getPosY(Context context, int defValue) {
        if (context == null) {
            return defValue;
        }
        return getPrefs(context).getInt(KEY_POS_Y, defValue);
    }

    private static SharedPreferences getPrefs(Context context) {
        return context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }
}
