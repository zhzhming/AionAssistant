package com.aion.assistant.tools;

import android.app.ActivityManager;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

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

    /** 当前可见的应用进程数。-1 表示列表不可用，避免将未知显示为 0。 */
    public static int countRunningProcesses(Context context) {
        ActivityManager am = getActivityManager(context);
        if (am == null) return -1;
        List<ActivityManager.RunningAppProcessInfo> processes = am.getRunningAppProcesses();
        if (processes == null) return -1;
        int count = 0;
        for (ActivityManager.RunningAppProcessInfo info : processes) {
            if (info != null && info.processName != null && !info.processName.isEmpty()) count++;
        }
        return count;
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

    /** Same application-owned cleanup lane as the selected-package page. */
    public static String cleanBackgroundProcessesReport(Context context) {
        ActivityManager am=getActivityManager(context);
        if (am==null) return "UNKNOWN：ActivityManager 不可用";
        List<ActivityManager.RunningAppProcessInfo> processes;
        try { processes=am.getRunningAppProcesses(); }
        catch (Throwable failure) { return "UNKNOWN：运行列表读取失败"; }
        if (processes==null) return "UNKNOWN：运行列表不可用";
        java.util.LinkedHashSet<String> targets=new java.util.LinkedHashSet<>();
        for (ActivityManager.RunningAppProcessInfo info:processes) {
            if (info==null) continue;
            if (info.pkgList!=null) java.util.Collections.addAll(targets,info.pkgList);
            else if (info.processName!=null) targets.add(extractPackageName(info.processName));
        }
        return com.aion.assistant.taskmgr.TaskManager.cleanPackagesReport(
                context,new java.util.ArrayList<>(targets),false);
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

    /** 读窗口动画倍率。未读到有效倍率时返回 NaN。 */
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
     * 不使用默认值重载，避免缺失或非法值显示成 1.0x。
     */
    public static float readAnimationScale(Context context, String key) {
        try {
            float value = Settings.Global.getFloat(context.getContentResolver(), key);
            return value >= 0f && !Float.isInfinite(value) ? value : Float.NaN;
        } catch (Exception e) {
            Log.w(TAG, "readAnimationScale(" + key + ") 失败: " + e.getMessage());
            return Float.NaN;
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
     * 写一个动画倍率设置项。
     *
     * 执行策略（P2-09 整改：主线程绝不 fork + wait）：
     * 1) 先走 Java 直写 Settings.Global.putFloat —— 同步的轻量 binder 调用，很快，可在主线程执行；
     * 2) 直写失败（个别 ROM 会拦）才退回 shell 兜底，而 shell 兜底**一定在后台线程**执行，
     *    完成后回主线程回调，不会把 UI 线程卡住。
     *
     * @param scale    倍率，负数按 0 处理（0 表示关闭动画）
     * @param callback 结果回调，可为 null；回调保证在【主线程】执行
     */
    public static void setAnimationScale(Context context, String key, float scale,
                                         ResultCallback callback) {
        com.aion.assistant.display.DisplayController.setAnimationScales(context,new String[]{key},scale,
                ok -> notifyResult(callback,ok));
    }

    /** Java 层直写一个动画倍率（同步、轻量）。返回 false 表示需要走 shell 兜底。 */
    private static boolean putAnimationScaleDirect(Context context, String key, float value) {
        try {
            boolean ok = Settings.Global.putFloat(context.getContentResolver(), key, value);
            if (ok) {
                Log.i(TAG, "setAnimationScale: " + key + " = " + value);
            } else {
                Log.w(TAG, "setAnimationScale: putFloat 返回 false, key=" + key);
            }
            return ok;
        } catch (Exception e) {
            Log.w(TAG, "setAnimationScale(" + key + ") 异常: " + e.getMessage());
            return false;
        }
    }

    /**
     * 同时设置三档动画倍率（0 = 关闭全部动画）。
     * 第一轮先逐项 Java 直写；只有直写失败的那些才排进后台线程用 shell 兜底，
     * 全部兜底任务结束后在主线程回调一次最终结果。
     */
    public static void setAllAnimationScales(Context context, float scale,
                                             final ResultCallback callback) {
        com.aion.assistant.display.DisplayController.setAnimationScales(context,new String[]{
                KEY_WINDOW_ANIMATION_SCALE,KEY_TRANSITION_ANIMATION_SCALE,KEY_ANIMATOR_DURATION_SCALE},
                scale,ok -> notifyResult(callback,ok));
    }

    /** 三档动画是否全部为 0（即「关闭动画」）；任一读取失败返回 null。 */
    public static Boolean isAnimationDisabled(Context context) {
        float[] scales = readAllAnimationScales(context);
        for (float scale : scales) {
            if (Float.isNaN(scale)) return null;
        }
        return scales[0] == 0f && scales[1] == 0f && scales[2] == 0f;
    }

    // =====================================================================
    // 6. 自动旋转
    // =====================================================================

    /**
     * 读取「自动旋转屏幕」开关。
     * Settings.System.ACCELEROMETER_ROTATION：1 = 开启，0 = 关闭（锁定当前方向），null = 未知。
     */
    public static Boolean isAutoRotateEnabled(Context context) {
        try {
            int value = Settings.System.getInt(context.getContentResolver(),
                    Settings.System.ACCELEROMETER_ROTATION);
            if (value != 0 && value != 1) return null;
            return value == 1;
        } catch (Exception e) {
            Log.w(TAG, "isAutoRotateEnabled 失败: " + e.getMessage());
            return null;
        }
    }

    /** 锁定方向展示值：0..3；-1 表示读取失败，不能显示成 0°。 */
    public static int readUserRotationForDisplay(Context context) {
        try {
            int value = Settings.System.getInt(context.getContentResolver(),
                    com.aion.assistant.display.DisplayController.KEY_USER_ROTATION);
            return value >= 0 && value <= 3 ? value : -1;
        } catch (Exception e) {
            return -1;
        }
    }

    /**
     * 设置「自动旋转屏幕」开关。
     *
     * 写 Settings.System 在 Android 6+ 受 appops 管控，本 App 为 system uid + 持有
     * WRITE_SECURE_SETTINGS，正常直接写入成功；若被 ROM 拦截则退回 settings 命令兜底 ——
     * 兜底同样在后台线程执行，完成后回主线程回调（主线程不会 fork + wait）。
     *
     * @param callback 结果回调，可为 null；回调保证在【主线程】执行
     */
    public static void setAutoRotateEnabled(Context context, boolean enabled,
                                            ResultCallback callback) {
        com.aion.assistant.display.DisplayController.setAutoRotateEnabled(context,enabled,
                ok -> notifyResult(callback,ok));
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
        if (Float.isNaN(scale) || Float.isInfinite(scale) || scale < 0f) return "未知";
        if (scale == 0f) {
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

    // =====================================================================
    // 异步 shell 兜底基础设施（P2-09 整改重点）
    // =====================================================================
    //
    // 背景：Settings 写入被 ROM 拦截时，兜底手段是执行 `settings put ...` 命令。
    // 原实现直接在调用线程（= 主线程，按钮点击回调）里 Runtime.exec + waitFor，
    // 一旦走到兜底分支，主线程就会 fork + 阻塞等待（三档动画还要来 3 次）→ 有 ANR 风险。
    // 现在改成：主线程只提交任务，fork 与 waitFor 全部在后台守护线程完成，
    // 结果经主线程 Handler 投递回 UI 线程；同时给 waitFor 加 3 秒超时强杀。
    // =====================================================================

    /** shell 兜底命令的超时时间：超时就强杀子进程，避免后台任务被挂死的子进程拖住 */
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
                Thread thread = new Thread(runnable, "aion-shell");
                // 守护线程：即使还有任务在排队，也不会拖住进程退出
                thread.setDaemon(true);
                return thread;
            });
        }
        return sShellExecutor;
    }

    /**
     * 提交一条 shell 兜底命令到后台线程执行，结果回到主线程回调。
     * 调用方可以放心在主线程调用本方法 —— 它只做一次任务提交就立刻返回。
     */
    private static void runShellAsync(final String command, final ResultCallback callback) {
        shellExecutor().execute(new Runnable() {
            @Override
            public void run() {
                boolean ok = runShellBlocking(command, SHELL_TIMEOUT_MS);
                notifyResult(callback, ok);
            }
        });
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
            // 后台线程：post 回主线程，保证回调线程语义一致
            mainHandler().post(new Runnable() {
                @Override
                public void run() {
                    callback.onResult(success);
                }
            });
        }
    }

    /**
     * 执行一条 shell 命令（仅作为 Settings 写入失败时的兜底手段），带超时强杀。
     *
     * 实现要点：
     * - 【禁止主线程调用】：方法开头直接拒绝主线程调用，杜绝 fork + wait 卡 UI（ANR）；
     * - 解释器用绝对路径 "/system/bin/sh"，不依赖 PATH；
     * - 阻塞的 process.waitFor() 放到独立线程里跑，本方法用 Thread.join(超时) 等它 ——
     *   不用 process.waitFor(超时, 单位) 是因为那是 API 26+ 才有的方法，本项目 minSdk 24；
     * - 超时直接 process.destroy() 并按失败返回，子进程不会变僵尸或挂死。
     *
     * 用 java.lang.Process 全限定名，避免和 android.os.Process 冲突。
     *
     * @return true 表示命令在超时内结束且退出码为 0
     */
    private static boolean runShellBlocking(String command, long timeoutMs) {
        // 防御：兜底命令绝不允许在主线程执行（主线程 fork + wait = ANR）
        if (Looper.myLooper() == Looper.getMainLooper()) {
            Log.e(TAG, "runShellBlocking 被主线程调用，已拒绝执行: " + command);
            return false;
        }

        java.lang.Process process = null;
        try {
            process = new ProcessBuilder("/system/bin/sh", "-c", command)
                    .redirectErrorStream(true)
                    .start();
            // 不向子进程写输入，直接关掉输入管道
            process.getOutputStream().close();
            final java.io.InputStream in = process.getInputStream();
            Thread drainer = new Thread(() -> {
                byte[] buf = new byte[512];
                try {
                    while (in.read(buf) != -1) { }
                } catch (Throwable ignored) { }
            }, "aion-tools-drain");
            drainer.setDaemon(true);
            drainer.start();

            // 单独开线程做阻塞的 waitFor，当前线程只按超时 join
            final java.lang.Process target = process;
            final int[] exitCode = {-1};
            Thread waiter = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        exitCode[0] = target.waitFor();
                    } catch (InterruptedException e) {
                        // 被打断就按失败处理（退出码保持 -1），并恢复中断标记
                        Thread.currentThread().interrupt();
                    }
                }
            }, "aion-shell-wait");
            waiter.setDaemon(true);
            waiter.start();
            waiter.join(timeoutMs);

            if (waiter.isAlive()) {
                // 超时：强杀子进程，避免它挂死后把后台线程也一起拖住
                Log.w(TAG, "runShellBlocking 超时(" + timeoutMs + "ms)，强制结束: " + command);
                process.destroy();
                return false;
            }
            if (exitCode[0] != 0) {
                Log.w(TAG, "runShellBlocking 退出码 " + exitCode[0] + ": " + command);
            }
            return exitCode[0] == 0;
        } catch (Exception e) {
            Log.w(TAG, "runShellBlocking 异常: " + command + " -> " + e.getMessage());
            return false;
        } finally {
            if (process != null) {
                process.destroy();
            }
        }
    }
}
