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

    // ---- v0.5.0 悬浮球增强：长按菜单的四个档位开关（保留原有 key，不删） ----

    /** 悬浮球大小档位：0=小 / 1=中（默认，96dp）/ 2=大。档位值含义不变，像素见 BackKeyService */
    private static final String KEY_FLOAT_BALL_SIZE = "float_ball_size";
    /** 悬浮球点击行为：0=返回键（默认）/ 1=回主页(HOME) / 2=关闭悬浮球 */
    private static final String KEY_FLOAT_BALL_ACTION = "float_ball_action";
    /** 悬浮球贴边方向：0=贴左边 / 1=贴右边（默认） */
    private static final String KEY_FLOAT_BALL_SIDE = "float_ball_side";
    /** 悬浮球是否隐藏：true=已隐藏（视图移除），false=显示 */
    private static final String KEY_FLOAT_BALL_HIDDEN = "float_ball_hidden";

    /** 档位常量：大小 */
    public static final int SIZE_SMALL = 0;
    public static final int SIZE_MEDIUM = 1;
    public static final int SIZE_LARGE = 2;
    /** 档位常量：点击行为 */
    public static final int ACTION_BACK = 0;
    public static final int ACTION_HOME = 1;
    public static final int ACTION_CLOSE = 2;
    /** 档位常量：贴边方向 */
    public static final int SIDE_LEFT = 0;
    public static final int SIDE_RIGHT = 1;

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

    /** 同一次 apply 发布开关和隐藏状态，监听者不会读到半组值。 */
    static void setVisibility(Context context, boolean enabled, boolean hidden) {
        getPrefs(context).edit().putBoolean(KEY_ENABLED, enabled)
                .putBoolean(KEY_FLOAT_BALL_HIDDEN, hidden).apply();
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

    // ---- v0.5.0 悬浮球增强：档位读写（越界值自动归位到默认档） ----

    /** 悬浮球大小档位，默认「中」（SIZE_MEDIUM，对应 96dp）；已保存的档位 0/1/2 原样保留 */
    public static int getBallSize(Context context) {
        if (context == null) {
            return SIZE_MEDIUM;
        }
        int v = getPrefs(context).getInt(KEY_FLOAT_BALL_SIZE, SIZE_MEDIUM);
        return (v >= SIZE_SMALL && v <= SIZE_LARGE) ? v : SIZE_MEDIUM;
    }

    public static void setBallSize(Context context, int value) {
        if (context != null) {
            getPrefs(context).edit().putInt(KEY_FLOAT_BALL_SIZE, value).apply();
        }
    }

    /** 悬浮球点击行为，默认「返回键」 */
    public static int getBallAction(Context context) {
        if (context == null) {
            return ACTION_BACK;
        }
        int v = getPrefs(context).getInt(KEY_FLOAT_BALL_ACTION, ACTION_BACK);
        return (v >= ACTION_BACK && v <= ACTION_CLOSE) ? v : ACTION_BACK;
    }

    public static void setBallAction(Context context, int value) {
        if (context != null) {
            getPrefs(context).edit().putInt(KEY_FLOAT_BALL_ACTION, value).apply();
        }
    }

    /** 悬浮球贴边方向，默认「贴右边」（与旧版初始位置一致） */
    public static int getBallSide(Context context) {
        if (context == null) {
            return SIDE_RIGHT;
        }
        int v = getPrefs(context).getInt(KEY_FLOAT_BALL_SIDE, SIDE_RIGHT);
        return (v == SIDE_LEFT || v == SIDE_RIGHT) ? v : SIDE_RIGHT;
    }

    public static void setBallSide(Context context, int value) {
        if (context != null) {
            getPrefs(context).edit().putInt(KEY_FLOAT_BALL_SIDE, value).apply();
        }
    }

    /** 悬浮球是否隐藏，默认 false（显示） */
    public static boolean isBallHidden(Context context) {
        if (context == null) {
            return false;
        }
        return getPrefs(context).getBoolean(KEY_FLOAT_BALL_HIDDEN, false);
    }

    public static void setBallHidden(Context context, boolean hidden) {
        if (context != null) {
            getPrefs(context).edit().putBoolean(KEY_FLOAT_BALL_HIDDEN, hidden).apply();
        }
    }

    /** 仅在返回键卡片挂载时监听，长按菜单隐藏不会触发 Activity.onResume。 */
    public static void observe(Context context, SharedPreferences.OnSharedPreferenceChangeListener listener,
                               boolean attached) {
        SharedPreferences prefs = getPrefs(context);
        if (attached) prefs.registerOnSharedPreferenceChangeListener(listener);
        else prefs.unregisterOnSharedPreferenceChangeListener(listener);
    }

    public static boolean isVisibilityKey(String key) {
        return key == null || KEY_ENABLED.equals(key) || KEY_FLOAT_BALL_HIDDEN.equals(key);
    }

    private static SharedPreferences getPrefs(Context context) {
        return context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }
}
