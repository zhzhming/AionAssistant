package com.aion.assistant.display;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Resources;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import com.aion.assistant.boottask.BootTaskExecutor;

import java.lang.reflect.Method;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 「显示调优」模块 —— 纯静态工具类，不持有 Context，不引第三方库。
 *
 * 覆盖四项系统设置（只动系统设置里必要的项，沉浸模式不再是系统级设置）：
 *
 * 1. 沉浸模式（双开关）
 *      本 App 沉浸（v0.5.1）：只写 SharedPreferences 标记 app_immersive_enabled=true，
 *           由 ImmersiveBaseActivity 套 IMMERSIVE_STICKY | HIDE_NAVIGATION | FULLSCREEN，
 *           只影响本 App，退出 App 系统栏自然恢复。
 *      全局沉浸（主人拍板新增，默认关）：写 Settings.Global policy_control
 *           "immersive.full=*,-com.aion.assistant"——全局隐藏系统栏但排除本 App 自身，
 *           开关永远够得着。首次开启前备份原值、合并保留其他规则、写后读回，
 *           关闭恢复原值。风险：车机底栏（主页/空调）可能一并被藏且上滑呼不出，
 *           紧急出口 = 悬浮球长按菜单「关闭全局沉浸」/ 本页恢复按钮 / ADB 删除该键。
 *      —— v0.5.0 写全局 "immersive.full=*" 会把 App 自己的开关按钮一起藏死（死锁），
 *         全局版必须带 -com.aion.assistant 排除自身（排除语法待实车验证本 ROM 是否认）。
 *
 * 2. 屏幕旋转
 *      Settings.System "accelerometer_rotation"（1 = 自动旋转，0 = 锁定）
 *      Settings.System "user_rotation"（0=0° 1=90° 2=180° 3=270°）
 *
 * 3. 亮度
 *      Settings.System "screen_brightness_mode"（1 = 自动亮度，0 = 手动）
 *      Settings.System "screen_brightness"（标准 AOSP 0-255；车机厂商档位 0-15）
 *      ⚠️ 车机亮度由厂商 sv 亮度服务按昼夜回写（日 12 / 夜 9），写后可能被立刻覆盖 ——
 *         本模块所有写入都要「写后读回」，读回不一致就如实显示读回值，由界面提示「已被系统覆盖」。
 *      ⚠️ v0.5.2 / B-005：埃安 S Plus（德赛 sv 亮度服务）真实档位只有 0-15，
 *         但 config_screenBrightnessSettingMaximum 仍是 255。滑条按 0-255 写 → 值远超车机档位
 *         → 被裁剪 / 被厂商服务覆盖，用户拖滑条「不生效」。
 *         现在统一用 {@link #getBrightnessMax(Context)} 取「本机真实档位上限」：
 *         persist.sv.brightness.day/night.last.value 存在且能解析成 1-100 → 15，否则回退 255。
 *
 * 4. 熄屏时间
 *      Settings.System "screen_off_timeout"（毫秒）
 *      预设五档：30 秒 / 1 分钟 / 2 分钟 / 5 分钟 / 10 分钟
 *
 * 权限前提：本 App 以 sharedUserId=android.uid.system 的 system uid 运行，
 * WRITE_SECURE_SETTINGS / WRITE_SETTINGS 直接生效。
 * 兼容性兜底：Java 直写失败（个别 ROM 拦 Settings API）时，退回 shell 的 `settings put`
 * —— 与 SystemTools 的既有做法一致：shell 一定在后台线程 fork + wait（带超时强杀），
 * 完成后把结果 post 回主线程，绝不在主线程阻塞（避免 ANR）。
 */
public final class DisplayController {

    private static final String TAG = "AionDisplay";

    /** 工具类不允许实例化 */
    private DisplayController() {
    }

    // =====================================================================
    // 0. 公共常量
    // =====================================================================

    /** 沉浸模式在 Settings.Global 里的键名（AOSP 没有公开常量，用字面量） */
    public static final String KEY_POLICY_CONTROL = "policy_control";
    /** 「全局全屏沉浸」的取值：隐藏所有系统栏（状态栏 + 导航栏） */
    public static final String IMMERSIVE_FULL = "immersive.full=*";
    /** 全局沉浸规则：全局隐藏系统栏，但排除本 App 自身，开关永远够得着（防 v0.5.0 死锁） */
    public static final String GLOBAL_IMMERSIVE_RULE = "immersive.full=*,-com.aion.assistant";

    /** 用户手动旋转方向在 Settings.System 里的键名：0=0° 1=90° 2=180° 3=270° */
    public static final String KEY_USER_ROTATION = "user_rotation";

    /** 亮度取值范围（AOSP 标准 0-255） */
    public static final int BRIGHTNESS_MIN = 0;
    public static final int BRIGHTNESS_MAX = 255;
    /**
     * 车机厂商亮度档位上限（0-15 级）—— v0.5.2 / B-005。
     *
     * 埃安 S Plus 车机（德赛 sv 亮度服务）真实亮度档位是 0-15（原车日 12 / 夜 9），
     * 但系统资源 config_screenBrightnessSettingMaximum 仍报 255。
     * 详见 {@link #getBrightnessMax(Context)}。
     */
    public static final int VENDOR_BRIGHTNESS_MAX = 15;
    /** 厂商亮度属性（德赛 sv 亮度服务）：白天最后一次下发的档位（实测 12） */
    public static final String PROP_BRIGHTNESS_DAY = "persist.sv.brightness.day.last.value";
    /** 厂商亮度属性（德赛 sv 亮度服务）：夜间最后一次下发的档位（实测 9） */
    public static final String PROP_BRIGHTNESS_NIGHT = "persist.sv.brightness.night.last.value";
    /** 厂商档位属性的合法区间：1-100（0 / 越界 / 非数字一律视为「不是亮度档位」） */
    private static final int VENDOR_PROP_MIN = 1;
    private static final int VENDOR_PROP_MAX = 100;
    /** 亮度模式：手动 */
    public static final int BRIGHTNESS_MODE_MANUAL = 0;
    /** 亮度模式：自动 */
    public static final int BRIGHTNESS_MODE_AUTO = 1;

    /** 熄屏「永不」档：写 Integer.MAX_VALUE（约 24.8 天），等同不熄屏 */
    public static final int SCREEN_OFF_NEVER = Integer.MAX_VALUE;
    /** 熄屏时间预设档位（毫秒）：30 秒 / 1 分钟 / 2 分钟 / 5 分钟 / 10 分钟 / 永不 */
    public static final int[] SCREEN_OFF_OPTIONS = {30000, 60000, 120000, 300000, 600000, SCREEN_OFF_NEVER};
    /** 熄屏时间预设档位对应的界面文字（与 SCREEN_OFF_OPTIONS 一一对应） */
    public static final String[] SCREEN_OFF_LABELS = {"30 秒", "1 分钟", "2 分钟", "5 分钟", "10 分钟", "永不（不熄屏）"};
    /** 熄屏时间读取失败时的默认值（1 分钟，AOSP 默认） */
    public static final int DEFAULT_SCREEN_OFF_TIMEOUT = 60000;

    /** 沉浸模式原值的备份（SharedPreferences 文件名 / 键名） */
    private static final String PREFS_NAME = "aion_display";
    /** 备份的 policy_control 原值（字符串，允许为空串） */
    private static final String PREF_POLICY_BACKUP = "policy_control_backup";
    /** 备份是否有效（用独立的布尔标记，这样「原值为空串」也能被区分出来） */
    private static final String PREF_POLICY_BACKUP_VALID = "policy_control_backup_valid";
    /** v0.5.1：App 内沉浸开关标记（只影响本 App 的 Activity，不写系统全局） */
    private static final String PREF_APP_IMMERSIVE_ENABLED = "app_immersive_enabled";
    /** 全局沉浸意图标记（真实状态以 policy_control 读回为准，此标记只记用户意图） */
    private static final String PREF_GLOBAL_IMMERSIVE_ENABLED = "global_immersive_enabled";

    // =====================================================================
    // 1. 沉浸模式（v0.5.1：App 内 View 级 sticky，不再写全局 policy_control）
    // =====================================================================

    /** 读取 App 内沉浸开关（ImmersiveBaseActivity 据此决定是否套 sticky flags）。 */
    public static boolean isAppImmersiveEnabled(Context context) {
        return context != null && prefs(context).getBoolean(PREF_APP_IMMERSIVE_ENABLED, false);
    }

    /** 直接写 App 内沉浸标记（同步、无副作用；Activity 在 onResume 时读取）。 */
    private static void setAppImmersiveEnabled(Context context, boolean enabled) {
        if (context == null) {
            return;
        }
        prefs(context).edit().putBoolean(PREF_APP_IMMERSIVE_ENABLED, enabled).apply();
    }

    /**
     * 读取 Settings.Global "policy_control" 的原始值。
     * 系统里没这个键时返回空串（不用 null，方便界面直接显示）。
     */
    public static String readPolicyControl(Context context) {
        if (context == null) {
            return "";
        }
        try {
            String value = Settings.Global.getString(context.getContentResolver(), KEY_POLICY_CONTROL);
            return value == null ? "" : value;
        } catch (Exception e) {
            Log.w(TAG, "readPolicyControl 失败: " + e.getMessage());
            return "";
        }
    }

    /**
     * 解析 policy_control 值，判断是否处于「全局全屏沉浸」。
     *
     * AOSP 语法：多个规则用冒号分隔，每条是 <mode>=<packages>，包名之间用逗号分隔、-包名表示排除，
     * 例如 "immersive.full=*"、"immersive.status=*"、"immersive.navigation=*"、
     * "immersive.full=com.tencent.auto:com.autonavi.x"。
     * 这里只认 mode == "immersive.full" 且包名部分含 "*" 的情况。
     */
    public static boolean isImmersiveFull(Context context) {
        return containsImmersiveFull(readPolicyControl(context));
    }

    /** 纯字符串判断（便于单元测试 / 复用）。 */
    public static boolean containsImmersiveFull(String policyControl) {
        if (policyControl == null || policyControl.isEmpty()) {
            return false;
        }
        String[] rules = policyControl.split(":");
        for (String rule : rules) {
            if (rule == null) {
                continue;
            }
            String item = rule.trim();
            int eq = item.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String mode = item.substring(0, eq).trim();
            String packages = item.substring(eq + 1).trim();
            if ("immersive.full".equals(mode) && packages.contains("*")) {
                return true;
            }
        }
        return false;
    }

    /** 是否已经备份过 policy_control 的原值。 */
    public static boolean hasPolicyBackup(Context context) {
        return prefs(context).getBoolean(PREF_POLICY_BACKUP_VALID, false);
    }

    /**
     * 读取备份的 policy_control 原值。
     *
     * @return 没有备份时返回 null；有备份时返回备份值（可能是空串）
     */
    public static String readPolicyBackup(Context context) {
        if (context == null || !hasPolicyBackup(context)) {
            return null;
        }
        return prefs(context).getString(PREF_POLICY_BACKUP, "");
    }

    /**
     * 「恢复原值」之后 policy_control 应该等于什么 —— 界面拿它做写后读回校验。
     * 没有备份时视为「清空」，返回空串。
     */
    public static String expectedPolicyAfterRestore(Context context) {
        String backup = readPolicyBackup(context);
        return backup == null ? "" : backup;
    }

    /** 把 policy_control 当前值同步落盘备份进 SharedPreferences（防紧随其后断电丢失原车策略备份）。 */
    private static boolean savePolicyBackup(Context context, String value) {
        return prefs(context).edit()
                .putString(PREF_POLICY_BACKUP, value == null ? "" : value)
                .putBoolean(PREF_POLICY_BACKUP_VALID, true)
                .commit();
    }

    /** 清掉备份（同步落盘）。 */
    public static boolean clearPolicyBackup(Context context) {
        return prefs(context).edit()
                .remove(PREF_POLICY_BACKUP)
                .putBoolean(PREF_POLICY_BACKUP_VALID, false)
                .commit();
    }

    /**
     * 开启 App 内沉浸模式（v0.5.1）。
     *
     * 只写本 App 的 SharedPreferences 标记，绝不写全局 Settings.Global policy_control：
     * 沉浸只在本 App 的 Activity View 上生效，用户随时能上滑呼出系统栏 / 点开关关闭 /
     * 退出 App 自动恢复，不会再出现 v0.5.0 那种把自己的开关都藏死的死锁。
     *
     * @param callback 结果回调（主线程），可为 null
     */
    public static void enableImmersive(Context context, ResultCallback callback) {
        if (context == null) {
            notifyResult(callback, false);
            return;
        }
        setAppImmersiveEnabled(context, true);
        // 兼容清理历史版本遗留的全局沉浸值（不再写沉浸，只做清理）。
        clearLegacyPolicyControl(context, callback);
    }

    /**
     * 清理历史版本写下的全局 policy_control 沉浸值（如果有备份就恢复原值，否则清空）。
     * 注意：用户主动开启的全局沉浸（带 -com.aion.assistant 排除自身）不是历史遗留，
     * App 内沉浸开关绝不能把它清掉。
     */
    private static void clearLegacyPolicyControl(Context context, ResultCallback callback) {
        final Context app = context.getApplicationContext();
        shellExecutor().execute(() -> {
            if (!allowSettingsWrite(app)) { notifyResult(callback, false); return; }
            try {
                String policy = Settings.Global.getString(app.getContentResolver(), KEY_POLICY_CONTROL);
                if (!containsImmersiveFull(policy) || containsGlobalImmersiveRule(policy)) {
                    notifyResult(callback, true);
                    return;
                }
                putGlobalStringOrdered(app, KEY_POLICY_CONTROL, expectedPolicyAfterRestore(app), callback);
            } catch (Exception unknown) { notifyResult(callback, false); }
        });
    }

    // =====================================================================
    // 1b. 全局沉浸（默认关；写 policy_control，排除本 App 自身）
    // =====================================================================

    /** policy_control 里是否已有我们的全局沉浸规则（immersive.full 含 * 且排除本 App）。 */
    public static boolean containsGlobalImmersiveRule(String policyControl) {
        if (policyControl == null || policyControl.isEmpty()) {
            return false;
        }
        for (String rule : policyControl.split(":")) {
            if (rule == null) {
                continue;
            }
            String item = rule.trim();
            int eq = item.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String mode = item.substring(0, eq).trim();
            String packages = item.substring(eq + 1).trim();
            if ("immersive.full".equals(mode) && packages.contains("*")
                    && packages.contains("-com.aion.assistant")) {
                return true;
            }
        }
        return false;
    }

    /** 全局沉浸是否已开启（以 policy_control 读回为准，不信本地标记）。 */
    public static boolean isGlobalImmersiveEnabled(Context context) {
        return containsGlobalImmersiveRule(readPolicyControl(context));
    }

    /**
     * 把全局沉浸规则合并进现有 policy_control：保留非沉浸规则，
     * 替换掉已有的 immersive.* 规则（避免多条沉浸规则互相冲突），末尾追加我们的规则。
     * 纯字符串函数，便于测试。
     */
    public static String mergeGlobalImmersive(String existing) {
        StringBuilder sb = new StringBuilder();
        if (existing != null) {
            for (String rule : existing.split(":")) {
                if (rule == null) {
                    continue;
                }
                String item = rule.trim();
                if (item.isEmpty()) {
                    continue;
                }
                int eq = item.indexOf('=');
                String mode = eq > 0 ? item.substring(0, eq).trim() : item;
                if (mode.startsWith("immersive.")) {
                    continue;
                }
                if (sb.length() > 0) {
                    sb.append(':');
                }
                sb.append(item);
            }
        }
        if (sb.length() > 0) {
            sb.append(':');
        }
        sb.append(GLOBAL_IMMERSIVE_RULE);
        return sb.toString();
    }

    /**
     * 从 policy_control 里摘掉沉浸规则、保留其他规则（关闭全局沉浸且无法精确恢复原值时用）。
     * 纯字符串函数，便于测试。
     */
    public static String stripImmersiveRules(String existing) {
        StringBuilder sb = new StringBuilder();
        if (existing != null) {
            for (String rule : existing.split(":")) {
                if (rule == null) {
                    continue;
                }
                String item = rule.trim();
                if (item.isEmpty()) {
                    continue;
                }
                int eq = item.indexOf('=');
                String mode = eq > 0 ? item.substring(0, eq).trim() : item;
                if (mode.startsWith("immersive.")) {
                    continue;
                }
                if (sb.length() > 0) {
                    sb.append(':');
                }
                sb.append(item);
            }
        }
        return sb.toString();
    }

    /**
     * 开启全局沉浸：首次开启前备份 policy_control 原值（含空值），
     * 合并保留其他规则后写入。已开启时不重复备份（避免把沉浸值备份成「原值」）。
     * 调用方必须写后读回校验（厂商可能回写）。
     */
    public static void enableGlobalImmersive(Context context, ResultCallback callback) {
        if (context == null) {
            notifyResult(callback, false);
            return;
        }
        final Context app = context.getApplicationContext();
        shellExecutor().execute(() -> {
            if (!allowSettingsWrite(app)) { notifyResult(callback, false); return; }
            try {
                String current = Settings.Global.getString(app.getContentResolver(), KEY_POLICY_CONTROL);
                if (!containsGlobalImmersiveRule(current)) savePolicyBackup(app, current);
                prefs(app).edit().putBoolean(PREF_GLOBAL_IMMERSIVE_ENABLED, true).apply();
                putGlobalStringOrdered(app, KEY_POLICY_CONTROL, mergeGlobalImmersive(current), callback);
            } catch (Exception unknown) { notifyResult(callback, false); }
        });
    }

    /**
     * 关闭全局沉浸并恢复原值：当前值正是「备份合并沉浸规则」的结果时精确恢复备份；
     * 期间 policy_control 被别处改过则只摘掉沉浸规则、保留其他规则，不覆盖别人的改动。
     * 无备份时摘掉沉浸规则（结果可能为空串，等价于无沉浸策略）。
     */
    public static void disableGlobalImmersive(Context context, ResultCallback callback) {
        if (context == null) {
            notifyResult(callback, false);
            return;
        }
        final Context app = context.getApplicationContext();
        shellExecutor().execute(() -> {
            if (!allowSettingsWrite(app)) { notifyResult(callback, false); return; }
            try {
                String current = Settings.Global.getString(app.getContentResolver(), KEY_POLICY_CONTROL);
                String backup = readPolicyBackup(app);
                String target = backup != null && mergeGlobalImmersive(backup).equals(current)
                        ? backup : stripImmersiveRules(current);
                prefs(app).edit().putBoolean(PREF_GLOBAL_IMMERSIVE_ENABLED, false).apply();
                putGlobalStringOrdered(app, KEY_POLICY_CONTROL, target, callback);
            } catch (Exception unknown) { notifyResult(callback, false); }
        });
    }

    /** Emergency exit removes all immersive rules, never re-enables a historical one. */
    public static void exitAllImmersive(Context context, ResultCallback callback) {
        if (context == null) { notifyResult(callback, false); return; }
        final Context app = context.getApplicationContext();
        // Keep the policy read/transform/write in one transaction. A queued older
        // policy write must not be followed by an exit derived from a stale value.
        shellExecutor().execute(() -> {
            if (!allowSettingsWrite(app)) { notifyResult(callback, false); return; }
            setAppImmersiveEnabled(app, false);
            prefs(app).edit().putBoolean(PREF_GLOBAL_IMMERSIVE_ENABLED, false).apply();
            final String current;
            try { current = Settings.Global.getString(app.getContentResolver(), KEY_POLICY_CONTROL); }
            catch (Exception unknown) { notifyResult(callback, false); return; }
            putGlobalStringOrdered(app, KEY_POLICY_CONTROL, stripImmersiveRules(current), callback);
        });
    }

    /**
     * 关闭沉浸模式（v0.5.1）：清掉 App 内标记（Activity 恢复 SYSTEM_UI_FLAG_VISIBLE），
     * 并兼容清理历史版本遗留的全局 policy_control 沉浸值。
     *
     * @param callback 结果回调（主线程），可为 null
     */
    public static void restorePolicyControl(Context context, ResultCallback callback) {
        if (context == null) {
            notifyResult(callback, false);
            return;
        }
        setAppImmersiveEnabled(context, false);
        clearLegacyPolicyControl(context, callback);
    }

    /** 界面一句话说明当前 policy_control 是什么（空值用「（空）」表示，避免一片空白看不懂）。 */
    public static String describePolicyControl(String policyControl) {
        if (policyControl == null || policyControl.trim().isEmpty()) {
            return "（空）";
        }
        return policyControl;
    }

    // =====================================================================
    // 2. 屏幕旋转
    // =====================================================================

    /**
     * 读「自动旋转」开关：Settings.System.ACCELEROMETER_ROTATION
     * 1 = 开启（跟随重力传感器），0 = 关闭（锁定在 user_rotation 指定的方向）。
     */
    public static boolean isAutoRotateEnabled(Context context) {
        return readSystemInt(context, Settings.System.ACCELEROMETER_ROTATION, 0) != 0;
    }

    /** 读「锁定方向」：user_rotation 0/1/2/3，对应 0°/90°/180°/270°。越界值会收敛到 0-3。 */
    public static int readUserRotation(Context context) {
        int value = readSystemInt(context, KEY_USER_ROTATION, 0);
        return ((value % 4) + 4) % 4;
    }

    /** 把 user_rotation 的 0/1/2/3 转成界面文字："0°" / "90°" / "180°" / "270°"。 */
    public static String rotationDegreesText(int rotation) {
        switch (((rotation % 4) + 4) % 4) {
            case 1:
                return "90°";
            case 2:
                return "180°";
            case 3:
                return "270°";
            case 0:
            default:
                return "0°";
        }
    }

    /**
     * 设置「自动旋转」开关。
     * 写 Settings.System.putInt，失败则后台 shell：settings put system accelerometer_rotation 0/1
     *
     * @param callback 结果回调（主线程），可为 null
     */
    /** Queue the entire direct/fallback/readback transaction, never only its fallback. */
    public static void setAutoRotateEnabled(Context context, boolean enabled, ResultCallback callback) {
        if (context == null) { notifyResult(callback, false); return; }
        final Context app = context.getApplicationContext();
        shellExecutor().execute(() -> setAutoRotateEnabledOrdered(app, enabled, success ->
                notifyResult(callback, success && systemValuesMatch(app, new String[]{Settings.System.ACCELEROMETER_ROTATION}, new int[]{enabled ? 1 : 0}))));
    }

    private static void setAutoRotateEnabledOrdered(Context context, boolean enabled,
                                            ResultCallback callback) {
        if (!allowSettingsWrite(context)) { callback.onResult(false); return; }
        if (context == null) {
            callback.onResult(false);
            return;
        }
        final int value = enabled ? 1 : 0;
        if (putSystemIntDirect(context, Settings.System.ACCELEROMETER_ROTATION, value)) {
            notifySystemChanged(context, Settings.System.ACCELEROMETER_ROTATION);
            callback.onResult(true);
            return;
        }
        runShellAsync(context, "settings put system " + Settings.System.ACCELEROMETER_ROTATION + " " + value,
                callback);
    }

    /**
     * 锁定屏幕方向：先关掉自动旋转（accelerometer_rotation = 0），再写 user_rotation。
     *
     * 顺序很关键：一定要先把 accelerometer_rotation 置 0，WindowManagerService 才会
     * 采用 user_rotation 作为显示方向；如果两个值只写进去一个，方向不会变。
     * 两项各自独立尝试直写，哪一项失败就只给哪一项排 shell 兜底，全部结束后回调一次。
     *
     * @param rotation 0/1/2/3（会自动收敛到 0-3）
     * @param callback 结果回调（主线程），可为 null
     */
    /** Queue the entire direct/fallback/readback transaction, never only its fallback. */
    public static void setUserRotationLocked(Context context, final int rotation, ResultCallback callback) {
        if (context == null) { notifyResult(callback, false); return; }
        final Context app = context.getApplicationContext();
        shellExecutor().execute(() -> setUserRotationLockedOrdered(app, rotation, success ->
                notifyResult(callback, success && systemValuesMatch(app, new String[]{Settings.System.ACCELEROMETER_ROTATION, KEY_USER_ROTATION}, new int[]{0, ((rotation % 4) + 4) % 4}))));
    }

    private static void setUserRotationLockedOrdered(Context context, final int rotation,
                                             final ResultCallback callback) {
        if (!allowSettingsWrite(context)) { callback.onResult(false); return; }
        if (context == null) {
            callback.onResult(false);
            return;
        }
        final int target = ((rotation % 4) + 4) % 4;

        boolean autoOk = putSystemIntDirect(context, Settings.System.ACCELEROMETER_ROTATION, 0);
        boolean rotationOk = putSystemIntDirect(context, KEY_USER_ROTATION, target);
        notifySystemChanged(context, Settings.System.ACCELEROMETER_ROTATION);
        notifySystemChanged(context, KEY_USER_ROTATION);

        if (autoOk && rotationOk) {
            // 两项都直写成功：仍在同一串行事务内完成读回
            callback.onResult(true);
            return;
        }

        // 兜底的 shell 命令：只补写失败的那几项（用 ; 串起来一次执行）
        StringBuilder cmd = new StringBuilder();
        if (!autoOk) {
            cmd.append("settings put system ")
                    .append(Settings.System.ACCELEROMETER_ROTATION).append(" 0");
        }
        if (!rotationOk) {
            if (cmd.length() > 0) {
                cmd.append("; ");
            }
            cmd.append("settings put system ").append(KEY_USER_ROTATION).append(' ').append(target);
        }
        runShellAsync(context, cmd.toString(), callback);
    }

    // =====================================================================
    // 3. 亮度
    // =====================================================================

    /** 读亮度模式：1 = 自动（screen_brightness_mode），0 = 手动。 */
    public static int readBrightnessMode(Context context) {
        return readSystemInt(context, Settings.System.SCREEN_BRIGHTNESS_MODE,
                BRIGHTNESS_MODE_MANUAL);
    }

    /** 是否处于自动亮度。 */
    public static boolean isAutoBrightnessEnabled(Context context) {
        return readBrightnessMode(context) == BRIGHTNESS_MODE_AUTO;
    }

    /**
     * 读当前亮度（screen_brightness 原始值，0-255）。
     * 车机上这个值常被厂商 sv 亮度服务按昼夜回写（日 12 / 夜 9），所以只信「读回来的值」。
     *
     * 注意：这里返回的是系统里真实存着的原始值（只按 AOSP 的 0-255 收敛），
     * 不会按厂商档位（0-15）裁剪 —— 写后读回校验要用原始值才看得出「被覆盖 / 越界」。
     * 界面展示 / 滑条范围请用 {@link #getBrightnessMax(Context)}。
     */
    public static int readBrightness(Context context) {
        // 键不存在时的默认值：标准设备 128（半亮），车机 7（0-15 的中间档）
        final int fallback = Math.min(128, getBrightnessMax(context));
        int value = readSystemInt(context, Settings.System.SCREEN_BRIGHTNESS, fallback);
        return clamp(value, BRIGHTNESS_MIN, BRIGHTNESS_MAX);
    }

    /**
     * 读设备真实的亮度档位上限（只读，用于界面提示）。
     *
     * 标准 AOSP 是 0-255，但车机常改小（例如 0-15）。这里读系统资源
     * config_screenBrightnessSettingMaximum，读不到就返回 255。
     * 注意：这个值在埃安 S Plus 上仍是 255（不可信），实际生效的档位上限请用
     * {@link #getBrightnessMax(Context)}。
     */
    public static int readBrightnessMax() {
        try {
            Resources system = Resources.getSystem();
            int id = system.getIdentifier("config_screenBrightnessSettingMaximum",
                    "integer", "android");
            if (id > 0) {
                int max = system.getInteger(id);
                if (max > 0) {
                    return max;
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "readBrightnessMax 失败: " + e.getMessage());
        }
        return BRIGHTNESS_MAX;
    }

    /**
     * 反射读系统属性（android.os.SystemProperties.get）。
     *
     * SystemProperties 是 @hide API，编译期拿不到，只能反射；
     * 属性不存在时 SystemProperties.get 返回空串。任何异常都吞掉返回 null。
     */
    private static String readSystemProperty(String key) {
        try {
            Class<?> systemProperties = Class.forName("android.os.SystemProperties");
            Method get = systemProperties.getMethod("get", String.class);
            Object value = get.invoke(null, key);
            return value == null ? null : String.valueOf(value).trim();
        } catch (Throwable t) {
            // NoSuchMethodException / InvocationTargetException / ClassNotFound / 安全异常……
            Log.w(TAG, "readSystemProperty(" + key + ") 失败: " + t.getMessage());
            return null;
        }
    }

    /** 把厂商亮度属性解析成 1..100 的整数；空串 / 0 / 越界 / 非数字一律返回 -1。 */
    private static int parseVendorBrightnessLevel(String raw) {
        if (raw == null || raw.isEmpty()) {
            return -1;
        }
        try {
            int value = Integer.parseInt(raw.trim());
            if (value >= VENDOR_PROP_MIN && value <= VENDOR_PROP_MAX) {
                return value;
            }
        } catch (NumberFormatException ignored) {
            // 非数字：当作没有这个属性
        }
        return -1;
    }

    /**
     * 读车机厂商亮度档位（德赛 sv 亮度服务写在 persist.sv.brightness.* 里的值）。
     *
     * 真车实测：persist.sv.brightness.day.last.value = 12，night.last.value = 9，
     * 说明这台车机的亮度档位是 0-15（日 12 / 夜 9 都在 0-15 内）。
     *
     * @return 白天 / 夜间两个属性里任一个能解析成 1..100 的整数时返回该值（白天优先）；
     *         两个属性都不存在 / 不合法时返回 -1 —— 说明不是这台车机，走 AOSP 0-255 逻辑。
     */
    public static int readVendorBrightnessLevel() {
        int day = parseVendorBrightnessLevel(readSystemProperty(PROP_BRIGHTNESS_DAY));
        int night = parseVendorBrightnessLevel(readSystemProperty(PROP_BRIGHTNESS_NIGHT));
        if (day > 0) {
            return day;
        }
        if (night > 0) {
            return night;
        }
        return -1;
    }

    /** 本机是否是「车机厂商档位」设备（有 persist.sv.brightness.* 且取值合法）。 */
    public static boolean isVendorBrightnessScale() {
        return readVendorBrightnessLevel() >= 0;
    }

    /**
     * 取「本机实际生效的亮度档位上限」—— v0.5.2 / B-005 的修复核心。
     *
     * 埃安 S Plus 车机（德赛 sv 亮度服务）真实亮度档位是 0-15（原车日 12 / 夜 9），
     * 但系统资源 config_screenBrightnessSettingMaximum 仍报 255。
     * 之前滑条按 0-255 写 screen_brightness，写进去的值远超车机档位 → 被裁剪 / 被厂商服务覆盖，
     * 用户拖滑条「不生效」。所以这里先认厂商档位：
     *
     * 1) persist.sv.brightness.day.last.value / persist.sv.brightness.night.last.value
     *    存在且能解析成 1..100 的整数 → 认为车机用厂商档位，返回 {@link #VENDOR_BRIGHTNESS_MAX}（15）；
     * 2) 否则回退到 AOSP 的 {@link #readBrightnessMax()}（config_screenBrightnessSettingMaximum，通常 255）。
     *
     * 没有 sv 属性的设备（redroid 模拟器 / 普通 AOSP）保持原行为 0-255。
     * 每次实时读属性（不缓存）：属性被改掉（setprop 清掉 / 重启）后立刻回到 255。
     */
    public static int getBrightnessMax(Context context) {
        if (readVendorBrightnessLevel() >= 0) {
            return VENDOR_BRIGHTNESS_MAX;
        }
        return readBrightnessMax();
    }

    /**
     * 设置「自动亮度」开关：写 screen_brightness_mode（1 自动 / 0 手动）。
     *
     * @param callback 结果回调（主线程），可为 null
     */
    /** Queue the entire direct/fallback/readback transaction, never only its fallback. */
    public static void setAutoBrightnessEnabled(Context context, boolean auto, ResultCallback callback) {
        if (context == null) { notifyResult(callback, false); return; }
        final Context app = context.getApplicationContext();
        shellExecutor().execute(() -> setAutoBrightnessEnabledOrdered(app, auto, success ->
                notifyResult(callback, success && systemValuesMatch(app, new String[]{Settings.System.SCREEN_BRIGHTNESS_MODE}, new int[]{auto ? BRIGHTNESS_MODE_AUTO : BRIGHTNESS_MODE_MANUAL}))));
    }

    private static void setAutoBrightnessEnabledOrdered(Context context, boolean auto,
                                                ResultCallback callback) {
        if (!allowSettingsWrite(context)) { callback.onResult(false); return; }
        if (context == null) {
            callback.onResult(false);
            return;
        }
        final int mode = auto ? BRIGHTNESS_MODE_AUTO : BRIGHTNESS_MODE_MANUAL;
        if (putSystemIntDirect(context, Settings.System.SCREEN_BRIGHTNESS_MODE, mode)) {
            notifyBrightnessChanged(context);
            callback.onResult(true);
            return;
        }
        runShellAsync(context, "settings put system " + Settings.System.SCREEN_BRIGHTNESS_MODE + " " + mode,
                callback);
    }

    /**
     * 手动设置亮度（按本机真实档位上限 clamp）。
     *
     * AOSP 标准做法：
     * 1) 若当前是自动亮度，先把 screen_brightness_mode 关成 0（否则写的亮度不生效）；
     * 2) 写 screen_brightness；
     * 3) 主动 notifyChange —— 个别 ROM 不通知的话 PowerManagerService 收不到亮度变化。
     *
     * 任何一步直写失败都只给失败项排 shell 兜底，全部结束后回调一次。
     * ⚠️ 车机的厂商亮度服务可能在这之后立刻回写（日 12 / 夜 9），
     *    所以调用方必须「写后读回」校验，不一致就提示「已被系统覆盖」。
     *
     * v0.5.2 / B-005：clamp 上界从固定 255 改成 {@link #getBrightnessMax(Context)}
     * —— 车机是 0-15 级（写 0-255 会被裁剪 / 覆盖，表现为「拖滑条不生效」），
     * 没有 sv 属性的设备仍是 0-255。
     *
     * @param value    目标亮度，越界会被收敛到 0..getBrightnessMax(context)
     * @param callback 结果回调（主线程），可为 null
     */
    /** Queue the entire direct/fallback/readback transaction, never only its fallback. */
    public static void setManualBrightness(Context context, int value, ResultCallback callback) {
        if (context == null) { notifyResult(callback, false); return; }
        final Context app = context.getApplicationContext();
        shellExecutor().execute(() -> setManualBrightnessOrdered(app, value, success ->
                notifyResult(callback, success && systemValuesMatch(app, new String[]{Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS}, new int[]{BRIGHTNESS_MODE_MANUAL, clamp(value, BRIGHTNESS_MIN, getBrightnessMax(app))}))));
    }

    private static void setManualBrightnessOrdered(Context context, int value, final ResultCallback callback) {
        if (!allowSettingsWrite(context)) { callback.onResult(false); return; }
        if (context == null) {
            callback.onResult(false);
            return;
        }
        // 上界用「本机真实档位上限」：车机 15，标准 AOSP 255
        final int max = getBrightnessMax(context);
        final int target = clamp(value, BRIGHTNESS_MIN, max);

        // 只有当前不是手动模式时才需要动 screen_brightness_mode，少写一次少一次风险
        boolean modeOk = true;
        if (readBrightnessMode(context) != BRIGHTNESS_MODE_MANUAL) {
            modeOk = putSystemIntDirect(context, Settings.System.SCREEN_BRIGHTNESS_MODE,
                    BRIGHTNESS_MODE_MANUAL);
        }
        boolean valueOk = putSystemIntDirect(context, Settings.System.SCREEN_BRIGHTNESS, target);
        notifyBrightnessChanged(context);

        if (modeOk && valueOk) {
            callback.onResult(true);
            return;
        }

        StringBuilder cmd = new StringBuilder();
        if (!modeOk) {
            cmd.append("settings put system ").append(Settings.System.SCREEN_BRIGHTNESS_MODE)
                    .append(' ').append(BRIGHTNESS_MODE_MANUAL);
        }
        if (!valueOk) {
            if (cmd.length() > 0) {
                cmd.append("; ");
            }
            cmd.append("settings put system ").append(Settings.System.SCREEN_BRIGHTNESS)
                    .append(' ').append(target);
        }
        runShellAsync(context, cmd.toString(), callback);
    }

    /** 主动通知亮度设置变了（Settings.System 的 URI），让系统重新读亮度。 */
    private static void notifyBrightnessChanged(Context context) {
        try {
            ContentResolver cr = context.getContentResolver();
            cr.notifyChange(Settings.System.getUriFor(Settings.System.SCREEN_BRIGHTNESS), null);
            cr.notifyChange(Settings.System.getUriFor(Settings.System.SCREEN_BRIGHTNESS_MODE), null);
        } catch (Exception e) {
            Log.w(TAG, "notifyBrightnessChanged 失败: " + e.getMessage());
        }
    }

    /** 通知某个 Settings.System 键变化（旋转类用）。 */
    private static void notifySystemChanged(Context context, String key) {
        try {
            context.getContentResolver().notifyChange(Settings.System.getUriFor(key), null);
        } catch (Exception e) {
            Log.w(TAG, "notifySystemChanged(" + key + ") 失败: " + e.getMessage());
        }
    }

    // =====================================================================
    // 4. 熄屏时间
    // =====================================================================

    /** 读熄屏时间（毫秒）。读不到时返回默认值 1 分钟。 */
    public static int readScreenOffTimeout(Context context) {
        return readSystemInt(context, Settings.System.SCREEN_OFF_TIMEOUT,
                DEFAULT_SCREEN_OFF_TIMEOUT);
    }

    /**
     * 写熄屏时间（毫秒）：Settings.System "screen_off_timeout"。
     * 失败退回 shell：settings put system screen_off_timeout <ms>
     *
     * @param callback 结果回调（主线程），可为 null
     */
    /** Queue the entire direct/fallback/readback transaction, never only its fallback. */
    public static void setScreenOffTimeout(Context context, int millis, ResultCallback callback) {
        if (context == null) { notifyResult(callback, false); return; }
        final Context app = context.getApplicationContext();
        shellExecutor().execute(() -> setScreenOffTimeoutOrdered(app, millis, success ->
                notifyResult(callback, success && systemValuesMatch(app, new String[]{Settings.System.SCREEN_OFF_TIMEOUT}, new int[]{millis}))));
    }

    private static void setScreenOffTimeoutOrdered(Context context, int millis,
                                           final ResultCallback callback) {
        if (!allowSettingsWrite(context)) { callback.onResult(false); return; }
        if (context == null || millis <= 0) {
            callback.onResult(false);
            return;
        }
        if (putSystemIntDirect(context, Settings.System.SCREEN_OFF_TIMEOUT, millis)) {
            notifySystemChanged(context, Settings.System.SCREEN_OFF_TIMEOUT);
            callback.onResult(true);
            return;
        }
        runShellAsync(context, "settings put system " + Settings.System.SCREEN_OFF_TIMEOUT + " " + millis,
                callback);
    }

    /** 把毫秒格式化成界面文字：「30 秒」「1 分钟」「1 分 30 秒」等。 */
    public static String formatTimeout(int millis) {
        if (millis >= SCREEN_OFF_NEVER) {
            return "永不（不熄屏）";
        }
        if (millis <= 0) {
            return "未知";
        }
        int seconds = millis / 1000;
        if (seconds < 60) {
            return seconds + " 秒";
        }
        int minutes = seconds / 60;
        int remainSeconds = seconds % 60;
        if (remainSeconds == 0) {
            return minutes + " 分钟";
        }
        return minutes + " 分 " + remainSeconds + " 秒";
    }

    /** 找到 millis 对应的预设档位下标；不是预设档位时返回 -1（界面就不高亮任何按钮）。 */
    public static int findScreenOffOptionIndex(int millis) {
        for (int i = 0; i < SCREEN_OFF_OPTIONS.length; i++) {
            if (SCREEN_OFF_OPTIONS[i] == millis) {
                return i;
            }
        }
        return -1;
    }

    // =====================================================================
    // 5. 底层读写 / 兜底基础设施
    // =====================================================================

    /** 读一个 Settings.System 整数（异常时返回默认值，绝不把异常抛给界面）。 */
    private static int readSystemInt(Context context, String key, int defaultValue) {
        if (context == null) {
            return defaultValue;
        }
        try {
            return Settings.System.getInt(context.getContentResolver(), key, defaultValue);
        } catch (Exception e) {
            Log.w(TAG, "readSystemInt(" + key + ") 失败: " + e.getMessage());
            return defaultValue;
        }
    }

    /** Java 层直写一个 Settings.System 整数（同步、轻量）。返回 false 表示需要走 shell 兜底。 */
    private static boolean putSystemIntDirect(Context context, String key, int value) {
        try {
            boolean ok = Settings.System.putInt(context.getContentResolver(), key, value);
            if (!ok) {
                Log.w(TAG, "putSystemIntDirect(" + key + "=" + value + ") 返回 false");
            }
            return ok;
        } catch (Exception e) {
            Log.w(TAG, "putSystemIntDirect(" + key + "=" + value + ") 异常: " + e.getMessage());
            return false;
        }
    }

    /** 写一个 Settings.Global 字符串；失败退回 shell。null 按空串处理。 */
    private static void putGlobalString(Context context, String key, String value,
                                        ResultCallback callback) {
        final String target = value == null ? "" : value;
        final Context app = context.getApplicationContext();
        // Direct write, fallback and verification share one queue. A stale fallback can
        // never run after a newer emergency-exit callback has reported success.
        shellExecutor().execute(() -> putGlobalStringOrdered(app, key, target, callback));
    }

    /** Already on the settings lane; never enqueue a nested write behind newer work. */
    private static void putGlobalStringOrdered(Context app, String key, String target,
                                                ResultCallback callback) {
            if (!allowSettingsWrite(app)) { notifyResult(callback, false); return; }
            boolean written = false;
            try { written = Settings.Global.putString(app.getContentResolver(), key, target); }
            catch (Exception failure) { Log.w(TAG, "global write failed", failure); }
            if (!written) written = runShellBlocking(app,
                    "settings put global " + key + " " + shellQuote(target), SHELL_TIMEOUT_MS);
            boolean verified = false;
            try {
                String actual = Settings.Global.getString(app.getContentResolver(), key);
                verified = target.equals(actual == null ? "" : actual);
            } catch (Exception unknown) { Log.w(TAG, "global readback unavailable", unknown); }
            notifyResult(callback, written && verified);
    }

    /** Tools uses this SAME lane: animation direct/fallback/readback cannot bypass quarantine. */
    public static void setAnimationScales(Context context, String[] requestedKeys, float scale,
                                          ResultCallback callback) {
        if (context==null || requestedKeys==null || requestedKeys.length==0
                || Float.isNaN(scale) || Float.isInfinite(scale)) { notifyResult(callback,false); return; }
        final String[] keys=requestedKeys.clone();
        for (String key:keys) {
            if (!"window_animation_scale".equals(key) && !"transition_animation_scale".equals(key)
                    && !"animator_duration_scale".equals(key)) { notifyResult(callback,false); return; }
        }
        final Context app=context.getApplicationContext();
        final float value=Math.max(0f,scale);
        shellExecutor().execute(() -> {
            if (!allowSettingsWrite(app)) { notifyResult(callback,false); return; }
            boolean all=true;
            for (String key:keys) {
                // A previous fallback in THIS transaction may have quarantined the lane.
                if (!allowSettingsWrite(app)) { all=false; break; }
                boolean written=false;
                try { written=Settings.Global.putFloat(app.getContentResolver(),key,value); }
                catch (Exception unknown) { Log.w(TAG,"animation direct write failed",unknown); }
                if (!written) written=runShellBlocking(app,"settings put global "+key+" "+Float.toString(value),SHELL_TIMEOUT_MS);
                boolean match=false;
                try { match=Float.compare(Settings.Global.getFloat(app.getContentResolver(),key),value)==0; }
                catch (Exception unknown) { Log.w(TAG,"animation strict readback unavailable",unknown); }
                all &= written && match;
            }
            notifyResult(callback,all);
        });
    }

    /** Shared emergency-exit postcondition: unknown reads are never success. */
    public static boolean isAllImmersiveOff(Context context) {
        if (context == null || isAppImmersiveEnabled(context)) return false;
        try {
            String actual = Settings.Global.getString(context.getContentResolver(), KEY_POLICY_CONTROL);
            actual = actual == null ? "" : actual;
            return actual.equals(stripImmersiveRules(actual));
        } catch (Exception unknown) { return false; }
    }

    /** 给 shell 命令做单引号转义（policy_control 的取值里有 = * , 等字符，必须引起来）。 */
    private static String shellQuote(String value) {
        if (value == null) {
            return "''";
        }
        return "'" + value.replace("'", "'\\''") + "'";
    }

    /** int 收敛到 [min, max]。 */
    private static int clamp(int value, int min, int max) {
        if (value < min) {
            return min;
        }
        return Math.min(value, max);
    }

    /** 取本模块专用的 SharedPreferences（用于备份 policy_control 原值）。 */
    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    // =====================================================================
    // 6. 异步 shell 兜底（与 SystemTools 同一套做法）
    // =====================================================================
    //
    // 背景：Settings 写入被 ROM 拦截时，兜底手段是执行 `settings put ...`。
    // 规则：主线程只提交任务；fork + waitFor 全部在后台守护线程完成（带超时强杀），
    //       结果经主线程 Handler 投递回 UI 线程 —— 主线程绝不阻塞（避免 ANR）。
    // =====================================================================

    /** shell 兜底命令的超时时间：超时强杀子进程，避免被挂死的子进程拖住后台任务 */
    private static final long SHELL_TIMEOUT_MS = 3000L;

    /**
     * 写入结果回调。
     * 约定：回调保证运行在【主线程】，实现方可以直接操作 UI（Toast / 刷新控件）。
     */
    public interface ResultCallback {
        /**
         * @param success true 表示这次写入（Java 直写或 shell 兜底）最终成功
         */
        void onResult(boolean success);
    }

    /** 主线程 Handler（懒加载），只用于把 shell 兜底结果投递回 UI 线程 */
    private static Handler sMainHandler;

    /** shell 兜底专用单线程执行器（懒加载）：串行执行命令，守护线程，不阻止进程退出 */
    private static ExecutorService sShellExecutor;

    private static synchronized Handler mainHandler() {
        if (sMainHandler == null) {
            // 显式指定主线程 Looper，避免依赖已废弃的无参构造
            sMainHandler = new Handler(Looper.getMainLooper());
        }
        return sMainHandler;
    }

    private static synchronized ExecutorService shellExecutor() {
        if (sShellExecutor == null) {
            sShellExecutor = Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "aion-display-shell");
                thread.setDaemon(true);
                return thread;
            });
        }
        return sShellExecutor;
    }

    /** 提交一条 shell 兜底命令到后台线程执行，结果回到主线程回调。 */
    private static void runShellAsync(Context context, final String command, final ResultCallback callback) {
        callback.onResult(runShellBlocking(context, command, SHELL_TIMEOUT_MS));
    }

    private static boolean systemValuesMatch(Context context, String[] keys, int[] expected) {
        try {
            for (int i = 0; i < keys.length; i++)
                if (Settings.System.getInt(context.getContentResolver(), keys[i]) != expected[i]) return false;
            return true;
        } catch (Exception unknown) { return false; }
    }

    /** 把结果投递到主线程执行（当前已在主线程则直接执行）；callback 为 null 时什么都不做。 */
    private static void notifyResult(final ResultCallback callback, final boolean success) {
        if (callback == null) {
            return;
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            // 已经在主线程（例如 Java 直写成功的情况），直接回调，省一次 post
            callback.onResult(success);
        } else {
            mainHandler().post(new Runnable() {
                @Override
                public void run() {
                    callback.onResult(success);
                }
            });
        }
    }

    // Written BEFORE a fallback is allowed to start. A crash or unconfirmed cleanup
    // keeps the durable latch set, so recreating the Activity/process cannot permit B.
    private static final String PREF_SHELL_PENDING = "settings_shell_pending_v1";
    private static final String PREF_SHELL_PENDING_BOOT = "settings_shell_pending_boot_v1";
    private static volatile boolean sSettingsQuarantined;

    private static String readKernelBootId() {
        try (java.io.BufferedReader reader = new java.io.BufferedReader(
                new java.io.FileReader("/proc/sys/kernel/random/boot_id"))) {
            String value = reader.readLine();
            if (value != null && value.matches("[0-9a-fA-F-]{36}")) return value;
        } catch (Exception unavailable) { }
        return "";
    }

    /** Clear stale persisted shell-pending latch when no active uncleaned shell group remains. */
    public static boolean resetSettingsQuarantine(Context context) {
        if (context == null || BootTaskExecutor.isShellQuarantined()) return false;
        try {
            if (!prefs(context).edit()
                    .putBoolean(PREF_SHELL_PENDING, false)
                    .remove(PREF_SHELL_PENDING_BOOT)
                    .commit()) {
                return false;
            }
            sSettingsQuarantined = false;
            return true;
        } catch (Exception failure) {
            return false;
        }
    }

    /**
     * 用户显式触发的紧急逃生出口（悬浮球「关闭全局沉浸」/ 显示页「全部关闭并恢复」）：
     * 绝不因历史 shell 隔离锁死小白车主的原车底栏恢复；若无活跃未清 shell 组则顺带自动复位锁，
     * 并优先使用无子进程副作用的 Java Settings.Global 直写移除全部沉浸规则。
     */
    public static void emergencyExitAllImmersive(Context context, ResultCallback callback) {
        if (context == null) { notifyResult(callback, false); return; }
        final Context app = context.getApplicationContext();
        shellExecutor().execute(() -> {
            try {
                setAppImmersiveEnabled(app, false);
                prefs(app).edit().putBoolean(PREF_GLOBAL_IMMERSIVE_ENABLED, false).apply();
            } catch (Exception ignored) { }
            if (!BootTaskExecutor.isShellQuarantined()) {
                resetSettingsQuarantine(app);
            }
            final String current;
            try {
                current = Settings.Global.getString(app.getContentResolver(), KEY_POLICY_CONTROL);
            } catch (Exception unknown) {
                notifyResult(callback, false);
                return;
            }
            String target = stripImmersiveRules(current);
            if (!sSettingsQuarantined && !BootTaskExecutor.isShellQuarantined()) {
                putGlobalStringOrdered(app, KEY_POLICY_CONTROL, target, callback);
                return;
            }
            // Even if shell fallback is quarantined, still attempt safe Java direct API rescue!
            boolean ok = false;
            try {
                if (Settings.Global.putString(app.getContentResolver(), KEY_POLICY_CONTROL, target)) {
                    String after = Settings.Global.getString(app.getContentResolver(), KEY_POLICY_CONTROL);
                    String normTarget = target == null ? "" : target;
                    String normAfter = after == null ? "" : after;
                    ok = normTarget.equals(normAfter);
                }
            } catch (Exception directFailed) {
                ok = false;
            }
            notifyResult(callback, ok);
        });
    }

    /** Read-only quarantine diagnosis. Never clears latches or starts a writer. */
    public static String settingsQuarantineDiagnostic(Context context) {
        StringBuilder reasons = new StringBuilder();
        try {
            // This is the preference view, not proof of disk persistence after a failed commit.
            if (prefs(context).getBoolean(PREF_SHELL_PENDING, false))
                reasons.append("\n持久化标记 pending：写入或清理尚未确认；新写入仍被门禁拦截");
        } catch (Exception unreadable) {
            reasons.append("\n无法读取 pending 标记，按未知处理");
        }
        if (sSettingsQuarantined) reasons.append("\n当前进程已隔离设置写入");
        if (BootTaskExecutor.isShellQuarantined()) reasons.append("\nShell 进程组清理未确认");
        return reasons.length() == 0 ? "设置写入：未发现隔离标记" : "设置写入受限：" + reasons;
    }

    /** 隔离时优先显示实际原因，不再猜测权限不足或建议重试。 */
    public static String settingsFailureMessage(Context context, String fallback) {
        String diagnostic = settingsQuarantineDiagnostic(context);
        return diagnostic.startsWith("设置写入受限：") ? diagnostic.replace('\n', ' ') : fallback;
    }

    private static boolean allowSettingsWrite(Context context) {
        try {
            if (!sSettingsQuarantined && !BootTaskExecutor.isShellQuarantined()) {
                android.content.SharedPreferences p = prefs(context);
                if (!p.getBoolean(PREF_SHELL_PENDING, false)) return true;
                String savedBoot = p.getString(PREF_SHELL_PENDING_BOOT, "");
                String currentBoot = readKernelBootId();
                if (!savedBoot.isEmpty() && !currentBoot.isEmpty() && !savedBoot.equals(currentBoot)) {
                    if (p.edit().putBoolean(PREF_SHELL_PENDING, false)
                            .remove(PREF_SHELL_PENDING_BOOT).commit()) {
                        Log.i(TAG, "跨开机周期自动清除旧次断电遗留的 settings pending 标记");
                        return true;
                    }
                }
            }
        } catch (Exception unknown) { /* Read failure is not permission to write. */ }
        sSettingsQuarantined = true;
        Log.w(TAG, "设置作业清理 UNKNOWN，禁止后续直写和回退；须先核实残留");
        return false;
    }

    /** Owned group cleanup, not destroy(), defines when the next writer may start. */
    private static boolean runShellBlocking(Context context, String command, long timeoutMs) {
        if (Looper.myLooper() == Looper.getMainLooper() || !allowSettingsWrite(context)) return false;
        try {
            android.content.SharedPreferences.Editor startEd = prefs(context).edit()
                    .putBoolean(PREF_SHELL_PENDING, true);
            String bootId = readKernelBootId();
            if (!bootId.isEmpty()) startEd.putString(PREF_SHELL_PENDING_BOOT, bootId);
            if (!startEd.commit()) {
                sSettingsQuarantined = true;
                return false;
            }
            BootTaskExecutor.Result result = BootTaskExecutor.execResult(command, timeoutMs);
            if (BootTaskExecutor.isShellQuarantined()) {
                sSettingsQuarantined = true;
                return false; // Durable pending remains set, including across process death.
            }
            if (!prefs(context).edit().putBoolean(PREF_SHELL_PENDING, false)
                    .remove(PREF_SHELL_PENDING_BOOT).commit()) {
                sSettingsQuarantined = true;
                return false;
            }
            return result.isSuccess();
        } catch (Throwable unknown) {
            sSettingsQuarantined = true;
            Log.w(TAG, "设置回退结果或清理 UNKNOWN", unknown);
            return false;
        }
    }

    // =====================================================================
    // 7. 小工具：批量读取当前全部显示状态（界面一次刷新用）
    // =====================================================================

    /** 显示状态快照：界面刷新时一次性读出来，避免同一帧里反复查 Settings。 */
    public static final class DisplayState {
        /** policy_control 原始值（空串表示没设置） */
        public final String policyControl;
        /** 是否处于「immersive.full=*」全局全屏沉浸 */
        public final boolean immersiveFull;
        /** 备份的 policy_control 原值；没有备份时为 null */
        public final String policyBackup;
        /** 自动旋转是否开启 */
        public final boolean autoRotate;
        /** 锁定方向 0/1/2/3 */
        public final int userRotation;
        /** 亮度模式：1 自动 / 0 手动 */
        public final int brightnessMode;
        /** 当前亮度 0-255 */
        public final int brightness;
        /** 设备亮度档位上限（通常 255，车机可能是 15） */
        public final int brightnessMax;
        /** 熄屏时间（毫秒） */
        public final int screenOffTimeout;

        DisplayState(String policyControl, boolean immersiveFull, String policyBackup,
                     boolean autoRotate, int userRotation, int brightnessMode, int brightness,
                     int brightnessMax, int screenOffTimeout) {
            this.policyControl = policyControl;
            this.immersiveFull = immersiveFull;
            this.policyBackup = policyBackup;
            this.autoRotate = autoRotate;
            this.userRotation = userRotation;
            this.brightnessMode = brightnessMode;
            this.brightness = brightness;
            this.brightnessMax = brightnessMax;
            this.screenOffTimeout = screenOffTimeout;
        }
    }

    /** 读取当前全部显示相关设置（每次都实时读，不缓存 —— 厂商服务可能随时回写）。 */
    public static DisplayState readState(Context context) {
        String policy = readPolicyControl(context);
        return new DisplayState(
                policy,
                containsImmersiveFull(policy),
                readPolicyBackup(context),
                isAutoRotateEnabled(context),
                readUserRotation(context),
                readBrightnessMode(context),
                readBrightness(context),
                getBrightnessMax(context),
                readScreenOffTimeout(context));
    }

}
