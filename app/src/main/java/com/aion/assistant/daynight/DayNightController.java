package com.aion.assistant.daynight;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.provider.Settings;
import android.util.Log;

/**
 * 昼夜自动跟随控制器。
 *
 * 【机制来源，勿臆造】
 * 1) 高德车机版切换昼夜（清风源码实锤）：
 *    am broadcast -a AUTONAVI_STANDARD_BROADCAST_RECV \
 *        --ei KEY_TYPE 10048 --ei EXTRA_DAY_NIGHT_MODE <0|1|2> \
 *        com.autonavi.amapauto
 *    - action = "AUTONAVI_STANDARD_BROADCAST_RECV"
 *    - intent.setPackage("com.autonavi.amapauto")：限定只发给高德
 *    - KEY_TYPE = 10048 (int)
 *    - EXTRA_DAY_NIGHT_MODE：0=自动, 1=日间, 2=夜间 (int)
 *    - addFlags(32)：清风源码中 flags=32，即
 *      FLAG_RECEIVER_REGISTERED_ONLY_BEFORE_BOOT(0x20)。该常量在 SDK 中是隐藏的，
 *      因此这里直接使用数值 32，保持与实锤广播完全一致。
 * 2) 车灯信号源：Settings.System 的 "key_lamp_status"，实测 0/1 变化：
 *    0 = 关灯 = 日间(1)；1 = 开灯 = 夜间(2)。
 * 3) 飞音协议备选：action "FLY.ANDROID.NAVI.MSG.SENDER"，
 *    putExtra("FLY_KEY_VALUE", "MODE_DAY" / "MODE_NIGHT")。
 *
 * 本类不依赖任何第三方库，仅使用 Android Framework API。
 */
public final class DayNightController {

    private static final String TAG = "DayNightController";

    /** 高德昼夜切换广播 action（清风源码实锤） */
    private static final String ACTION_AMAP = "AUTONAVI_STANDARD_BROADCAST_RECV";
    /** 高德车机版包名，用于限定广播接收方 */
    private static final String AMAP_PACKAGE = "com.autonavi.amapauto";
    /** 高德协议固定 KEY_TYPE 值（清风源码实锤） */
    private static final int KEY_TYPE = 10048;
    /** 高德协议昼夜模式 extra 名 */
    private static final String EXTRA_MODE = "EXTRA_DAY_NIGHT_MODE";
    /** 清风源码使用的 flags=32 = FLAG_RECEIVER_REGISTERED_ONLY_BEFORE_BOOT */
    private static final int AMAP_BROADCAST_FLAGS = 32;

    /** 飞音协议备选广播 action */
    private static final String ACTION_FLY = "FLY.ANDROID.NAVI.MSG.SENDER";
    /** 飞音协议模式 extra 名 */
    private static final String FLY_KEY_VALUE = "FLY_KEY_VALUE";

    /** Settings.System 中车灯状态键（实测 0/1） */
    private static final String KEY_LAMP_STATUS = "key_lamp_status";

    /** SharedPreferences 文件名与开关键 */
    private static final String PREFS_NAME = "daynight_prefs";
    private static final String PREF_AUTO_FOLLOW = "auto_follow_enabled";

    /** 昼夜模式：自动（由导航自行判断） */
    public static final int MODE_AUTO = 0;
    /** 昼夜模式：日间 */
    public static final int MODE_DAY = 1;
    /** 昼夜模式：夜间 */
    public static final int MODE_NIGHT = 2;

    private DayNightController() {
        // 工具类，禁止实例化
    }

    /**
     * 读取车灯状态。
     *
     * @return Settings.System key_lamp_status 的当前值；读取失败或不存在时默认 0（关灯）。
     */
    public static int readLampStatus(Context context) {
        if (context == null) {
            return 0;
        }
        try {
            int status = Settings.System.getInt(context.getContentResolver(), KEY_LAMP_STATUS, 0);
            Log.d(TAG, "readLampStatus: " + status);
            return status;
        } catch (Exception e) {
            // 某些 ROM 上该 key 不存在或不可读；按实锤默认值 0（关灯/日间）处理
            Log.w(TAG, "readLampStatus failed, fallback to 0: " + e.getMessage());
            return 0;
        }
    }

    /**
     * 兼容旧调用的布尔形式：车灯是否点亮。
     */
    public static boolean isLampOn(Context context) {
        return readLampStatus(context) != 0;
    }

    /**
     * 查询昼夜自动跟随开关是否开启。
     * 默认关闭（opt-in），只有显式 setAutoFollowEnabled(context, true) 后守护服务才随开机启动。
     */
    public static boolean isAutoFollowEnabled(Context context) {
        if (context == null) {
            return false;
        }
        return getPrefs(context).getBoolean(PREF_AUTO_FOLLOW, false);
    }

    /**
     * 设置昼夜自动跟随开关。
     */
    public static void setAutoFollowEnabled(Context context, boolean enabled) {
        if (context == null) {
            return;
        }
        getPrefs(context).edit().putBoolean(PREF_AUTO_FOLLOW, enabled).apply();
        Log.i(TAG, "setAutoFollowEnabled: " + enabled);
    }

    private static SharedPreferences getPrefs(Context context) {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    /**
     * 根据车灯状态换算高德昼夜模式。
     * 实测语义：1=开灯=夜间=2；0=关灯=日间=1。非 0/1 值按关灯处理。
     */
    public static int modeForLampStatus(int lampStatus) {
        return lampStatus == 1 ? MODE_NIGHT : MODE_DAY;
    }

    /**
     * 发送昼夜模式广播。
     *
     * 同时发送两路：
     *  - 高德：AUTONAVI_STANDARD_BROADCAST_RECV + KEY_TYPE=10048 + EXTRA_DAY_NIGHT_MODE=mode，
     *    限定包名 com.autonavi.amapauto，flags=32（清风源码实锤）。
     *  - 飞音：FLY.ANDROID.NAVI.MSG.SENDER + FLY_KEY_VALUE="MODE_DAY"/"MODE_NIGHT"（备选协议）。
     *    MODE_AUTO 在飞音协议中没有对应取值，仅记录日志、不发送。
     *
     * @param mode MODE_AUTO(0) / MODE_DAY(1) / MODE_NIGHT(2)
     */
    public static void sendDayNightMode(Context context, int mode) {
        if (context == null) {
            return;
        }

        // 高德车机版：清风源码实锤的广播格式
        Intent amap = new Intent(ACTION_AMAP);
        amap.setPackage(AMAP_PACKAGE);
        amap.putExtra("KEY_TYPE", KEY_TYPE);
        amap.putExtra(EXTRA_MODE, mode);
        amap.addFlags(AMAP_BROADCAST_FLAGS); // 32 = FLAG_RECEIVER_REGISTERED_ONLY_BEFORE_BOOT
        context.sendBroadcast(amap);
        Log.i(TAG, "send AMAP day/night: action=" + ACTION_AMAP
                + " pkg=" + AMAP_PACKAGE + " KEY_TYPE=" + KEY_TYPE
                + " EXTRA_DAY_NIGHT_MODE=" + mode + " flags=" + AMAP_BROADCAST_FLAGS);

        // 飞音协议备选：只定义日间/夜间两种取值
        String flyValue;
        if (mode == MODE_DAY) {
            flyValue = "MODE_DAY";
        } else if (mode == MODE_NIGHT) {
            flyValue = "MODE_NIGHT";
        } else {
            Log.i(TAG, "skip FLY broadcast for MODE_AUTO (no defined value)");
            return;
        }
        Intent fly = new Intent(ACTION_FLY);
        fly.putExtra(FLY_KEY_VALUE, flyValue);
        context.sendBroadcast(fly);
        Log.i(TAG, "send FLY day/night: action=" + ACTION_FLY + " " + FLY_KEY_VALUE + "=" + flyValue);
    }

    /**
     * 兼容旧调用名：等价于 sendDayNightMode。
     */
    public static void sendMode(Context context, int mode) {
        sendDayNightMode(context, mode);
    }

    /**
     * 读取车灯状态 → 换算模式 → 发送广播。
     * 开灯(1) → MODE_NIGHT(2)；关灯(0) → MODE_DAY(1)。
     *
     * @return 本次实际发送的模式，便于调用方记录日志
     */
    public static int applyByLamp(Context context) {
        int lampStatus = readLampStatus(context);
        int mode = modeForLampStatus(lampStatus);
        Log.i(TAG, "applyByLamp: lampStatus=" + lampStatus + " -> mode=" + mode);
        sendDayNightMode(context, mode);
        return mode;
    }
}
