package com.aion.assistant.tools;

import android.app.ActivityManager;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.os.Build;
import android.os.Process;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.WindowManager;

import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 系统工具 / 调优模块 —— 纯静态工具类，不持有 Context，不引第三方库。
 *
 * 覆盖能力：
 * 1. 内存信息      ActivityManager.MemoryInfo（totalMem / availMem / 使用率）
 * 2. 运行进程数    ActivityManager.getRunningAppProcesses()
 * 3. 清理后台      ActivityManager.killBackgroundProcesses(pkg)
 *                  —— 需要 KILL_BACKGROUND_PROCESSES 权限（normal 级别，安装即授予）
 * 4. 屏幕信息      DisplayMetrics（分辨率 / 密度 / 逻辑尺寸）
 * 5. 动画速度      Settings.Global 三个 scale（window / transition / animator）
 *                  读：getFloat；写：putFloat —— 需要 WRITE_SECURE_SETTINGS
 * 6. 自动旋转      Settings.System.ACCELEROMETER_ROTATION 读 / 写
 * 7. 设备信息      Build 相关字段
 *
 * 权限前提：本 App 以 sharedUserId=android.uid.system 的 system uid 运行，
 * WRITE_SECURE_SETTINGS 直接生效，不需要用户去「修改系统设置」页面手动授权。
 * 即便如此，所有写入都做了 try/catch 兜底：失败时返回 false 并由 UI 提示，
 * 不会因为某个 ROM 的策略差异把整个页面搞崩。
 */
public final class SystemTools {

    private static final String TAG = "AionSystemTools";

    /** 工具类不允许实例化 */
    private SystemTools() {
    }

    // =====================================================================
    // 1. 内存信息
    // =====================================================================

    /** 内存快照：容量单位均为字节（byte），百分比为 0-100 的整数。 */
    public static final class MemorySnapshot {
        /** 系统总内存 */
        public final long totalMem;
        /** 当前可用内存（系统统计的 availMem） */
        public final long availMem;
        /** 已用内存 = 总内存 - 可用内存 */
        public final long usedMem;
        /** 已用百分比，四舍五入取整，范围 0-100 */
        public final int usedPercent;
        /** 系统是否自认为处于低内存状态 */
        public final boolean lowMemory;
        /** 低内存判定阈值（低于该值即视为低内存） */
        public final long threshold;

        MemorySnapshot(long totalMem, long availMem, long usedMem,
                       int usedPercent, boolean lowMemory, long threshold) {
            this.totalMem = totalMem;
            this.availMem = availMem;
            this.usedMem = usedMem;
            this.usedPercent = usedPercent;
            this.lowMemory = lowMemory;
            this.threshold = threshold;
        }
    }

    /**
     * 读取当前内存快照（每次都实时向系统查询，无缓存）。
     * 注意：totalMem 是内核可见总内存，和「设置-存储」里显示的标称值可能略有差异。
     */
    public static MemorySnapshot readMemory(Context context) {
        ActivityManager am = getActivityManager(context);
        if (am == null) {
            return new MemorySnapshot(0L, 0L, 0L, 0, false, 0L);
        }
        ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
        // getMemoryInfo 是同步的轻量 binder 调用，可直接在主线程调用
        am.getMemoryInfo(info);

        long total = info.totalMem;
        long avail = info.availMem;
        long used = total > avail ? total - avail : 0L;
        int percent = total > 0 ? (int) Math.round(used * 100.0d / total) : 0;
        if (percent < 0) {
            percent = 0;
        } else if (percent > 100) {
            percent = 100;
        }
        return new MemorySnapshot(total, avail, used, percent, info.lowMemory, info.threshold);
    }

    /**
     * 把字节数格式化成人类可读的文本，如 "2.13 GB" / "512 MB"。
     * 采用 1024 进制（与 Android 系统统计口径一致）。
     */
    public static String formatBytes(long bytes) {
        if (bytes <= 0L) {
            return "0 B";
        }
        if (bytes < 1024L) {
            return bytes + " B";
        }
        double value = bytes;
        String[] units = {"KB", "MB", "GB", "TB"};
        int unitIndex = -1;
        // 每除一次 1024 升一级单位，最多升到 TB
        do {
            value /= 1024.0d;
            unitIndex++;
        } while (value >= 1024.0d && unitIndex < units.length - 1);

        if (value >= 100.0d) {
            // 数值较大时保留 0 位小数，避免文字过长
            return String.format(Locale.US, "%.0f %s", value, units[unitIndex]);
        }
        return String.format(Locale.US, "%.2f %s", value, units[unitIndex]);
    }

    // =====================================================================
    // 2. 运行进程
    // =====================================================================

    /**
     * 列出当前运行的应用进程名（形如 "com.foo.bar" 或 "com.foo.bar:remote"）。
     * 只包含「应用进程」，不含 native / 内核线程。
     * 注意：Android 8+ 对普通应用会做列表裁剪（只返回自己的进程），
     * 本 App 为 system uid，能拿到完整列表。
     */
    public static List<String> listRunningProcesses(Context context) {
        List<String> result = new ArrayList<>();
        ActivityManager am = getActivityManager(context);
        if (am == null) {
            return result;
        }
        List<ActivityManager.RunningAppProcessInfo> processes = am.getRunningAppProcesses();
        if (processes == null) {
            return result;
        }
        for (ActivityManager.RunningAppProcessInfo info : processes) {
            if (info != null && info.processName != null && !info.processName.isEmpty()) {
                result.add(info.processName);
            }
        }
        return result;
    }

    /** 当前运行的应用进程数量。 */
    public static int countRunningProcesses(Context context) {
        return listRunningProcesses(context).size();
    }

    // =====================================================================
    // 3. 清理后台
    // =====================================================================

    /**
     * 清理后台进程：遍历运行中的进程，对「非系统应用」逐个调用
     * ActivityManager.killBackgroundProcesses(pkg)。
     *
     * 说明与边界：
     * - killBackgroundProcesses 只会杀掉「可回收的后台进程」，前台/可见进程系统会拒绝杀，
     *   这是系统的安全策略，属于正常现象（所以「清理数量」≠ 进程总数）。
     * - 系统应用（FLAG_SYSTEM）一律跳过，避免把车机的系统服务/桌面搞挂。
     * - 自己（以及与自己同 uid 的进程，sharedUserId=system 时包括 system_server 等）一律跳过。
     * - 需要 KILL_BACKGROUND_PROCESSES 权限（normal 级别，安装即授予，无需运行时申请）。
     *
     * @return 实际发起清理的进程包名个数（0 表示没有可清理的第三方后台进程）
     */
    public static int cleanBackgroundProcesses(Context context) {
        ActivityManager am = getActivityManager(context);
        if (am == null) {
            return 0;
        }
        List<ActivityManager.RunningAppProcessInfo> processes = am.getRunningAppProcesses();
        if (processes == null) {
            return 0;
        }

        PackageManager pm = context.getPackageManager();
        String selfPackage = context.getPackageName();
        int myUid = Process.myUid();
        int killed = 0;

        for (ActivityManager.RunningAppProcessInfo info : processes) {
            if (info == null || info.processName == null || info.processName.isEmpty()) {
                continue;
            }
            // 多进程应用的进程名形如 "com.foo.bar:push"，取冒号前的部分作为包名
            String packageName = extractPackageName(info.processName);

            // 跳过自己
            if (packageName.equals(selfPackage)) {
                continue;
            }
            // 跳过与自身同 uid 的进程（system uid 下即所有 platform 签名系统进程）
            if (info.uid == myUid) {
                continue;
            }
            // 跳过系统应用
            if (isSystemPackage(pm, packageName)) {
                continue;
            }

            try {
                am.killBackgroundProcesses(packageName);
                killed++;
            } catch (SecurityException e) {
                // 缺少 KILL_BACKGROUND_PROCESSES 权限时才会走到这里，直接中止
                Log.w(TAG, "cleanBackgroundProcesses: 权限被拒绝 " + e.getMessage());
                break;
            } catch (Exception e) {
                // 单个包失败不影响其它包
                Log.w(TAG, "cleanBackgroundProcesses: " + packageName + " 失败 " + e.getMessage());
            }
        }
        Log.i(TAG, "cleanBackgroundProcesses: 已清理 " + killed + " 个后台进程");
        return killed;
    }

    /** 从进程名中取包名："com.a.b:remote" -> "com.a.b"；"com.a.b" -> "com.a.b"。 */
    private static String extractPackageName(String processName) {
        int index = processName.indexOf(':');
        return index > 0 ? processName.substring(0, index) : processName;
    }

    /** 判断某个包是否为系统应用（查不到包信息时按「系统」处理，宁可不杀）。 */
    private static boolean isSystemPackage(PackageManager pm, String packageName) {
        if (pm == null) {
            return true;
        }
        try {
            ApplicationInfo info = pm.getApplicationInfo(packageName, 0);
            return (info.flags & ApplicationInfo.FLAG_SYSTEM) != 0
                    || (info.flags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0;
        } catch (PackageManager.NameNotFoundException e) {
            // 查不到包信息（已卸载残留 / 隔离进程等）：保守处理，不清理
            return true;
        } catch (Exception e) {
            return true;
        }
    }

    // =====================================================================
    // 4. 屏幕信息
    // =====================================================================

    /** 屏幕信息快照。 */
    public static final class ScreenInfo {
        /** 物理宽度（px，含状态栏/导航栏区域） */
        public final int widthPx;
        /** 物理高度（px，含状态栏/导航栏区域） */
        public final int heightPx;
        /** 屏幕密度（dpi，如 160 / 240 / 320） */
        public final int densityDpi;
        /** 密度缩放倍数（如 1.5） */
        public final float density;
        /** 字体缩放倍数 */
        public final float scaledDensity;
        /** 逻辑宽度（dp） */
        public final int widthDp;
        /** 逻辑高度（dp） */
        public final int heightDp;

        ScreenInfo(int widthPx, int heightPx, int densityDpi, float density,
                   float scaledDensity, int widthDp, int heightDp) {
            this.widthPx = widthPx;
            this.heightPx = heightPx;
            this.densityDpi = densityDpi;
            this.density = density;
            this.scaledDensity = scaledDensity;
            this.widthDp = widthDp;
            this.heightDp = heightDp;
        }
    }

    /**
     * 读取屏幕分辨率与密度。
     * 优先用 WindowManager.getDefaultDisplay().getRealMetrics()：拿到的是「真实」物理尺寸，
     * 包含状态栏 / 导航栏占用的区域，比 Resources.getDisplayMetrics() 更贴近车机标称分辨率；
     * 拿不到时回退到 Resources.getDisplayMetrics()。
     */
    @SuppressWarnings("deprecation")
    public static ScreenInfo readScreenInfo(Context context) {
        Resources res = context.getResources();
        DisplayMetrics dm = new DisplayMetrics();
        boolean got = false;

        WindowManager wm = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
        if (wm != null) {
            // getDefaultDisplay() 在 API 30 起标记为废弃，但 minSdk 24 / targetSdk 28 上仍是标准用法
            Display display = wm.getDefaultDisplay();
            if (display != null) {
                display.getRealMetrics(dm);
                got = dm.widthPixels > 0 && dm.heightPixels > 0;
            }
        }
        if (!got) {
            // 兜底：拷贝一份 Resources 里的 DisplayMetrics（不能直接改原对象）
            dm = new DisplayMetrics();
            dm.setTo(res.getDisplayMetrics());
        }

        float density = dm.density > 0f ? dm.density : 1f;
        int widthDp = Math.round(dm.widthPixels / density);
        int heightDp = Math.round(dm.heightPixels / density);
        return new ScreenInfo(dm.widthPixels, dm.heightPixels, dm.densityDpi,
                dm.density, dm.scaledDensity, widthDp, heightDp);
    }

    // =====================================================================
    // 5. 系统动画速度
    // =====================================================================

    /** 窗口动画倍率（Activity 窗口打开/关闭动画） */
    public static final String KEY_WINDOW_ANIMATION_SCALE = Settings.Global.WINDOW_ANIMATION_SCALE;
    /** 过渡动画倍率（Activity 之间切换动画） */
    public static final String KEY_TRANSITION_ANIMATION_SCALE = Settings.Global.TRANSITION_ANIMATION_SCALE;
    /** 动画时长倍率（属性动画 / Animator 的全局时长缩放） */
    public static final String KEY_ANIMATOR_DURATION_SCALE = Settings.Global.ANIMATOR_DURATION_SCALE;

    /** 动画倍率默认值（系统出厂值 1.0） */
    public static final float DEFAULT_ANIMATION_SCALE = 1.0f;

    /** 读窗口动画倍率。设置项不存在时返回默认值 1.0。 */
    public static float readWindowAnimationScale(Context context) {
        return readAnimationScale(context, KEY_WINDOW_ANIMATION_SCALE);
    }

    /** 读过渡动画倍率。 */
    public static float readTransitionAnimationScale(Context context) {
        return readAnimationScale(context, KEY_TRANSITION_ANIMATION_SCALE);
    }

    /** 读动画时长倍率。 */
    public static float readAnimatorDurationScale(Context context) {
        return readAnimationScale(context, KEY_ANIMATOR_DURATION_SCALE);
    }

    /**
     * 读任意一个动画倍率设置项。
     * getFloat 带默认值的重载在设置项缺失时直接返回默认值，不抛异常。
     */
    public static float readAnimationScale(Context context, String key) {
        try {
            return Settings.Global.getFloat(context.getContentResolver(), key,
                    DEFAULT_ANIMATION_SCALE);
        } catch (Exception e) {
            Log.w(TAG, "readAnimationScale(" + key + ") 失败: " + e.getMessage());
            return DEFAULT_ANIMATION_SCALE;
        }
    }

    /**
     * 一次性读出三档倍率：[0] 窗口动画、[1] 过渡动画、[2] 动画时长。
     */
    public static float[] readAllAnimationScales(Context context) {
        return new float[]{
                readWindowAnimationScale(context),
                readTransitionAnimationScale(context),
                readAnimatorDurationScale(context)
        };
    }

    /**
     * 写一个动画倍率设置项（Settings.Global.putFloat）。
     * 需要 WRITE_SECURE_SETTINGS 权限；system uid 下直接生效。
     *
     * @param scale 倍率，负数按 0 处理（0 表示关闭动画）
     * @return true 表示写入成功
     */
    public static boolean setAnimationScale(Context context, String key, float scale) {
        float value = scale < 0f ? 0f : scale;
        try {
            boolean ok = Settings.Global.putFloat(context.getContentResolver(), key, value);
            if (ok) {
                Log.i(TAG, "setAnimationScale: " + key + " = " + value);
                return true;
            }
            Log.w(TAG, "setAnimationScale: putFloat 返回 false, key=" + key);
        } catch (Exception e) {
            Log.w(TAG, "setAnimationScale(" + key + ") 异常: " + e.getMessage());
        }
        // 兜底：个别 ROM 会拦 Java 层写入，改走 settings 命令（同样是 system uid 执行）
        return runShell("settings put global " + key + " " + formatNumber(value));
    }

    /** 同时设置三档动画倍率（0 = 关闭全部动画）。 */
    public static boolean setAllAnimationScales(Context context, float scale) {
        boolean okWindow = setAnimationScale(context, KEY_WINDOW_ANIMATION_SCALE, scale);
        boolean okTransition = setAnimationScale(context, KEY_TRANSITION_ANIMATION_SCALE, scale);
        boolean okAnimator = setAnimationScale(context, KEY_ANIMATOR_DURATION_SCALE, scale);
        return okWindow && okTransition && okAnimator;
    }

    /** 三档动画是否全部为 0（即「关闭动画」）。 */
    public static boolean isAnimationDisabled(Context context) {
        float[] scales = readAllAnimationScales(context);
        return scales[0] == 0f && scales[1] == 0f && scales[2] == 0f;
    }

    // =====================================================================
    // 6. 自动旋转
    // =====================================================================

    /**
     * 读取「自动旋转屏幕」开关。
     * Settings.System.ACCELEROMETER_ROTATION：1 = 开启，0 = 关闭（锁定当前方向）。
     */
    public static boolean isAutoRotateEnabled(Context context) {
        try {
            int value = Settings.System.getInt(context.getContentResolver(),
                    Settings.System.ACCELEROMETER_ROTATION, 0);
            return value != 0;
        } catch (Exception e) {
            Log.w(TAG, "isAutoRotateEnabled 失败: " + e.getMessage());
            return false;
        }
    }

    /**
     * 设置「自动旋转屏幕」开关（Settings.System.putInt）。
     * 写 Settings.System 在 Android 6+ 受 appops 管控，本 App 为 system uid + 持有
     * WRITE_SECURE_SETTINGS，正常可直接写入；若被 ROM 拦截则退回 settings 命令兜底。
     *
     * @return true 表示写入成功
     */
    public static boolean setAutoRotateEnabled(Context context, boolean enabled) {
        int value = enabled ? 1 : 0;
        try {
            boolean ok = Settings.System.putInt(context.getContentResolver(),
                    Settings.System.ACCELEROMETER_ROTATION, value);
            if (ok) {
                Log.i(TAG, "setAutoRotateEnabled: " + value);
                return true;
            }
            Log.w(TAG, "setAutoRotateEnabled: putInt 返回 false");
        } catch (Exception e) {
            Log.w(TAG, "setAutoRotateEnabled 异常: " + e.getMessage());
        }
        // 兜底：用 settings 命令写（仍是本 App 的 system uid 身份执行）
        return runShell("settings put system " + Settings.System.ACCELEROMETER_ROTATION + " " + value);
    }

    // =====================================================================
    // 7. 设备信息
    // =====================================================================

    /** 设备信息快照（全部来自 android.os.Build）。 */
    public static final class DeviceInfo {
        /** 厂商（如 "Aion"） */
        public final String manufacturer;
        /** 品牌 */
        public final String brand;
        /** 型号 */
        public final String model;
        /** 设备代号 */
        public final String device;
        /** 产品名 */
        public final String product;
        /** 主板名 */
        public final String board;
        /** 硬件名 */
        public final String hardware;
        /** Android 版本号（如 "8.1.0"） */
        public final String androidVersion;
        /** SDK 等级（如 27） */
        public final int sdkInt;
        /** 主 CPU 架构（如 "arm64-v8a"） */
        public final String abi;
        /** 系统构建指纹 */
        public final String fingerprint;

        DeviceInfo(String manufacturer, String brand, String model, String device,
                   String product, String board, String hardware, String androidVersion,
                   int sdkInt, String abi, String fingerprint) {
            this.manufacturer = manufacturer;
            this.brand = brand;
            this.model = model;
            this.device = device;
            this.product = product;
            this.board = board;
            this.hardware = hardware;
            this.androidVersion = androidVersion;
            this.sdkInt = sdkInt;
            this.abi = abi;
            this.fingerprint = fingerprint;
        }
    }

    /** 读取设备信息（Build 字段都是静态常量，随时可读，无需权限）。 */
    public static DeviceInfo readDeviceInfo() {
        String abi = "unknown";
        String[] abis = Build.SUPPORTED_ABIS;
        if (abis != null && abis.length > 0 && abis[0] != null) {
            abi = abis[0];
        }
        return new DeviceInfo(
                safe(Build.MANUFACTURER),
                safe(Build.BRAND),
                safe(Build.MODEL),
                safe(Build.DEVICE),
                safe(Build.PRODUCT),
                safe(Build.BOARD),
                safe(Build.HARDWARE),
                safe(Build.VERSION.RELEASE),
                Build.VERSION.SDK_INT,
                abi,
                safe(Build.FINGERPRINT));
    }

    // =====================================================================
    // 公共小工具
    // =====================================================================

    /**
     * 把倍率/浮点数格式化成紧凑文本：1.0 -> "1.0"，0.5 -> "0.5"，0.25 -> "0.25"。
     * 用 Locale.US 固定小数点，避免某些语言环境下出现逗号。
     */
    public static String formatNumber(float value) {
        DecimalFormat df = new DecimalFormat("0.0#",
                DecimalFormatSymbols.getInstance(Locale.US));
        return df.format(value);
    }

    /**
     * 把动画倍率格式化成界面文字：0 -> "关闭"，1.0 -> "1.0x"，0.5 -> "0.5x"。
     */
    public static String formatScale(float scale) {
        if (scale <= 0f) {
            return "关闭";
        }
        return formatNumber(scale) + "x";
    }

    /** 取 ActivityManager（拿不到返回 null，调用方自行兜底）。 */
    private static ActivityManager getActivityManager(Context context) {
        if (context == null) {
            return null;
        }
        return (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
    }

    /** Build 字段理论上非空，这里做一次空值保护。 */
    private static String safe(String value) {
        return value == null ? "" : value;
    }

    /**
     * 执行一条 shell 命令（仅作为 Settings 写入失败时的兜底手段）。
     * 用 java.lang.Process 全限定名，避免和 android.os.Process 冲突。
     *
     * @return true 表示命令退出码为 0
     */
    private static boolean runShell(String command) {
        java.lang.Process process = null;
        try {
            process = Runtime.getRuntime().exec(new String[]{"sh", "-c", command});
            // 不向子进程写输入，直接关掉输入管道
            process.getOutputStream().close();
            // settings 命令通常几十到几百毫秒返回，这里同步等待退出码
            int code = process.waitFor();
            if (code != 0) {
                Log.w(TAG, "runShell 退出码 " + code + ": " + command);
            }
            return code == 0;
        } catch (Exception e) {
            Log.w(TAG, "runShell 异常: " + command + " -> " + e.getMessage());
            return false;
        } finally {
            if (process != null) {
                process.destroy();
            }
        }
    }
}
