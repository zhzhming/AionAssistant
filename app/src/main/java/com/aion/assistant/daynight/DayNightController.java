package com.aion.assistant.daynight;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;

/**
 * 昼夜自动跟随控制器。
 *
 * 【机制来源，勿臆造】
 * 1) 高德车机版切换昼夜（高德标准广播协议）：
 *    am broadcast -a AUTONAVI_STANDARD_BROADCAST_RECV \
 *        --ei KEY_TYPE 10048 --ei EXTRA_DAY_NIGHT_MODE <0|1|2> \
 *        com.autonavi.amapauto
 *    - action = "AUTONAVI_STANDARD_BROADCAST_RECV"
 *    - intent.setPackage("com.autonavi.amapauto")：限定只发给高德
 *    - KEY_TYPE = 10048 (int)
 *    - EXTRA_DAY_NIGHT_MODE：0=自动, 1=日间, 2=夜间 (int)
 *    - addFlags(32)：flags=32（0x20）。0x20 实际是
 *      Intent.FLAG_INCLUDE_STOPPED_PACKAGES（允许包含已停止的包），
 *      并非 FLAG_RECEIVER_REGISTERED_ONLY_BEFORE_BOOT（后者为 0x04000000）。
 *      这里直接用标准常量 Intent.FLAG_INCLUDE_STOPPED_PACKAGES（值仍为 32），
 *      用标准常量表达，不引入错误语义的魔法数。
 * 2) 车灯信号源：Settings.System 的 "key_lamp_status"，实测 0/1 变化：
 *    0 = 关灯 = 日间(1)；1 = 开灯 = 夜间(2)。
 * 3) 飞音协议备选：action "FLY.ANDROID.NAVI.MSG.SENDER"，
 *    putExtra("FLY_KEY_VALUE", "MODE_DAY" / "MODE_NIGHT")。
 *    当前拿不到飞音包名，为避免隐式全网广播，暂不发送（详见 sendDayNightMode 注释）。
 *
 * 本类不依赖任何第三方库，仅使用 Android Framework API。
 */
public final class DayNightController {

    private static final String TAG = "DayNightController";

    /** 高德昼夜切换广播 action */
    private static final String ACTION_AMAP = "AUTONAVI_STANDARD_BROADCAST_RECV";
    /** 高德车机版包名，用于限定广播接收方 */
    private static final String AMAP_PACKAGE = "com.autonavi.amapauto";
    /** 高德车机版备用包名（部分 ROM / 版本改过包名），主包不存在时使用 */
    private static final String AMAP_PACKAGE_BACKUP = "com.autonavi.amapautp";
    /** 开机重试发广播的延时：0 / 3 / 8 / 15 / 30 / 60 / 120 秒（等高德进程起来，晚启动也覆盖） */
    private static final long[] BOOT_RETRY_DELAYS_MS =
            {0L, 3000L, 8000L, 15000L, 30000L, 60000L, 120000L};
    /** 高德协议固定 KEY_TYPE 值 */
    private static final int KEY_TYPE = 10048;
    /** 高德协议昼夜模式 extra 名 */
    private static final String EXTRA_MODE = "EXTRA_DAY_NIGHT_MODE";
    /**
     * 广播 flags=32（0x20）= Intent.FLAG_INCLUDE_STOPPED_PACKAGES
     * （广播也能送达已停止的包），不是 FLAG_RECEIVER_REGISTERED_ONLY_BEFORE_BOOT（0x04000000）。
     * 用标准常量表达。
     */
    private static final int AMAP_BROADCAST_FLAGS = Intent.FLAG_INCLUDE_STOPPED_PACKAGES;

    /**
     * 飞音协议备选广播 action（保留说明，当前不发送）。
     * 格式：action "FLY.ANDROID.NAVI.MSG.SENDER"，
     * putExtra("FLY_KEY_VALUE", "MODE_DAY" / "MODE_NIGHT")。
     * 未获取到飞音车机版包名，发隐式广播会变成全网广播且 Android 8.0+ 后台收不到，
     * 因此暂停发送，待确认包名后补 setPackage 再启用。
     */
    private static final String ACTION_FLY = "FLY.ANDROID.NAVI.MSG.SENDER";
    /** 飞音协议模式 extra 名（仅作文档保留，当前不发送） */
    private static final String FLY_KEY_VALUE = "FLY_KEY_VALUE";

    /** Settings.System 中车灯状态键（实测 0/1）——旧信号源，v0.3.5 起不再作为主信号 */
    private static final String KEY_LAMP_STATUS = "key_lamp_status";

    /** Settings.Secure 中车机昼夜设置键（1=日间 NO, 2=夜间 YES, 0=自动）——v0.3.5 起主信号 */
    private static final String KEY_UI_NIGHT_MODE = "ui_night_mode";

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
     * 2026-12-21 用户要求：昼夜广播做成「后台隐藏」功能 —— 默认开启，无需用户手动设置。
     */
    public static boolean isAutoFollowEnabled(Context context) {
        if (context == null) {
            return false;
        }
        return getPrefs(context).getBoolean(PREF_AUTO_FOLLOW, true);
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
        // getApplicationContext() 在极少数场景（如某些系统进程/测试桩）可能返回 null，做兜底防 NPE
        Context app = context.getApplicationContext();
        if (app == null) {
            app = context;
        }
        return app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    /**
     * 根据车灯状态换算高德昼夜模式。
     * 实测语义：1=开灯=夜间=2；0=关灯=日间=1。非 0/1 值按关灯处理。
     * @deprecated v0.3.5 起改用 {@link #isSystemNight(Context)} / {@link #applyBySystem(Context)}
     *             （车灯与车机昼夜并不一致，用户要求跟车机设置走）。
     */
    @Deprecated
    public static int modeForLampStatus(int lampStatus) {
        return lampStatus == 1 ? MODE_NIGHT : MODE_DAY;
    }

    // ------------------------------------------------------------------
    // v0.3.5：跟车机昼夜设置走（不看车灯）；v0.5.3 调整读取优先级
    //   - 主：Settings.Secure "ui_night_mode" 明确值（2=夜间, 1=日间）
    //   - 自动（0）时：Configuration.uiMode 的 UI_MODE_NIGHT_YES / NO（实际生效状态）
    //   - 夜间 → MODE_NIGHT(2)；日间 → MODE_DAY(1)
    // ------------------------------------------------------------------

    /**
     * 读取车机当前是否处于夜间模式（跟车机设置走，不看车灯）。
     * Settings.Secure ui_night_mode 为明确值（1=日间 / 2=夜间）时以它为准——
     * 那是车机/用户的明确选择；为 0（自动）或读不到时看 Configuration.uiMode
     * 的实际生效状态。两者不一致时（部分 ROM 只写 setting 不刷 config）以 setting 为准。
     */
    public static boolean isSystemNight(Context context) {
        if (context == null) {
            return false;
        }
        // 两个原始值都读出来打进同一行日志：实车出现「延迟切换」时靠它定根因
        // （setting 先变还是 config 先变、唤醒时读到的是不是旧值）
        int setting = -1;
        try {
            setting = Settings.Secure.getInt(context.getContentResolver(), KEY_UI_NIGHT_MODE, -1);
        } catch (Throwable t) {
            Log.w(TAG, "isSystemNight ui_night_mode read failed: " + t);
        }
        int uiModeNight = Configuration.UI_MODE_NIGHT_UNDEFINED;
        try {
            uiModeNight = context.getResources().getConfiguration().uiMode
                    & Configuration.UI_MODE_NIGHT_MASK;
        } catch (Throwable t) {
            Log.w(TAG, "isSystemNight uiMode read failed: " + t);
        }
        boolean night;
        if (setting == 2) {
            night = true;
        } else if (setting == 1) {
            night = false;
        } else {
            night = uiModeNight == Configuration.UI_MODE_NIGHT_YES;
        }
        Log.d(TAG, "isSystemNight: ui_night_mode=" + setting
                + " uiModeNight=" + (uiModeNight == Configuration.UI_MODE_NIGHT_YES ? "YES"
                        : uiModeNight == Configuration.UI_MODE_NIGHT_NO ? "NO" : "UNDEFINED")
                + " -> night=" + night);
        return night;
    }

    /** 车机昼夜 → 高德模式：夜间 → MODE_NIGHT(2)，日间 → MODE_DAY(1)。 */
    public static int modeForSystemNight(boolean isNight) {
        return isNight ? MODE_NIGHT : MODE_DAY;
    }

    /**
     * 读车机昼夜状态 → 换算模式 → 发高德广播（v0.3.5 主路径，替代 applyByLamp）。
     *
     * @return 本次实际发送的模式（1 或 2）
     */
    public static int applyBySystem(Context context) {
        boolean night = isSystemNight(context);
        int mode = modeForSystemNight(night);
        Log.i(TAG, "applyBySystem: isSystemNight=" + night + " -> mode=" + mode);
        sendDayNightMode(context, mode);
        return mode;
    }

    /**
     * 发送昼夜模式广播。
     *
     * 当前仅发送高德广播：
     *  - AUTONAVI_STANDARD_BROADCAST_RECV + KEY_TYPE=10048 + EXTRA_DAY_NIGHT_MODE=mode，
     *    限定包名 com.autonavi.amapauto，flags=32（标准常量即
     *    Intent.FLAG_INCLUDE_STOPPED_PACKAGES）。
     *  - 飞音协议备选（FLY.ANDROID.NAVI.MSG.SENDER + FLY_KEY_VALUE）因未拿到飞音包名，
     *    不能发隐式广播（会变成全网广播且 Android 8.0+ 后台收不到），暂不发送，仅保留日志/注释。
     *
     * @param mode MODE_AUTO(0) / MODE_DAY(1) / MODE_NIGHT(2)
     */
    public static void sendDayNightMode(Context context, int mode) {
        if (context == null) {
            return;
        }

        // 高德车机版标准广播格式；主包不存在时自动切备用包名
        String amapPackage = resolveAmapPackage(context);
        Intent amap = new Intent(ACTION_AMAP);
        amap.setPackage(amapPackage);
        amap.putExtra("KEY_TYPE", KEY_TYPE);
        amap.putExtra(EXTRA_MODE, mode);
        amap.addFlags(AMAP_BROADCAST_FLAGS); // 32 = 0x20 = Intent.FLAG_INCLUDE_STOPPED_PACKAGES
        context.sendBroadcast(amap);
        Log.i(TAG, "send AMAP day/night: action=" + ACTION_AMAP
                + " pkg=" + amapPackage + " KEY_TYPE=" + KEY_TYPE
                + " EXTRA_DAY_NIGHT_MODE=" + mode + " flags=" + AMAP_BROADCAST_FLAGS);

        // 飞音协议备选不发送：拿不到飞音包名，隐式广播会全网扩散且后台收不到。
        // 待确认飞音车机版包名后，改为 new Intent(ACTION_FLY).setPackage(飞音包名)
        // 并 putExtra(FLY_KEY_VALUE, MODE_DAY?"MODE_DAY":"MODE_NIGHT") 再发送。
        Log.d(TAG, "FLY backup broadcast skipped (no package name): action=" + ACTION_FLY
                + " extra=" + FLY_KEY_VALUE + " mode=" + mode);
    }

    /**
     * 兼容旧调用名：等价于 sendDayNightMode。
     */
    public static void sendMode(Context context, int mode) {
        sendDayNightMode(context, mode);
    }

    /**
     * 解析高德包名：主包 com.autonavi.amapauto 不存在时改用备用包 com.autonavi.amapautp。
     * 两个都没装时仍按主包发（广播无害，等高德起来后由开机重试再补发）。
     */
    private static String resolveAmapPackage(Context context) {
        try {
            PackageManager pm = context.getPackageManager();
            if (pm != null) {
                try {
                    pm.getApplicationInfo(AMAP_PACKAGE, 0);
                    return AMAP_PACKAGE;
                } catch (Throwable ignored) {
                    // 主包不存在，试备用包
                }
                try {
                    pm.getApplicationInfo(AMAP_PACKAGE_BACKUP, 0);
                    return AMAP_PACKAGE_BACKUP;
                } catch (Throwable ignored) {
                    // 备用包也不存在
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "resolveAmapPackage failed: " + t);
        }
        return AMAP_PACKAGE;
    }

    /**
     * 开机后重试补发昼夜广播：0 / 3 / 8 / 15 / 30 / 60 / 120 秒各发一次，等高德导航进程起来。
     * 每次都重新读车机当前昼夜状态（applyBySystem），不破坏现有 ui_night_mode / 车灯逻辑。
     * 由 BootReceiver / LampBootReceiver 在开机时调用即可（本次不改这些模块）。
     */
    public static void scheduleBootRetries(Context context) {
        if (context == null || !isAutoFollowEnabled(context)) {
            return;
        }
        final Context app = context.getApplicationContext() == null
                ? context : context.getApplicationContext();
        final Handler handler = new Handler(Looper.getMainLooper());
        for (final long delay : BOOT_RETRY_DELAYS_MS) {
            handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (isAutoFollowEnabled(app)) applyBySystem(app);
                    } catch (Throwable t) {
                        Log.w(TAG, "boot retry failed: " + t);
                    }
                }
            }, delay);
        }
        Log.i(TAG, "scheduleBootRetries: scheduled " + BOOT_RETRY_DELAYS_MS.length + " retries");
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
