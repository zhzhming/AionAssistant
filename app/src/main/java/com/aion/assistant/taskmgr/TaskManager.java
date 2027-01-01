package com.aion.assistant.taskmgr;

import android.app.ActivityManager;
import android.content.Context;
import com.aion.assistant.core.SafetyPolicy;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Process;
import android.util.Log;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 后台管理（一键清理 + 白名单）静态工具类。
 *
 * <p>只依赖 Android Framework API：把「正在运行的进程」读出来，按 importance 过滤掉
 * 缓存进程，合并 getRunningTasks 的前台任务；清理时优先用反射调用隐藏 API
 * {@code ActivityManager.forceStopPackage(String)}（platform 签名 uid1000 可用），
 * 反射失败回退 {@code killBackgroundProcesses(String)}。所有反射调用都 setAccessible(true)
 * 并捕获 Throwable，任何机型上都不能崩。</p>
 *
 * <p>白名单是安全底线：车机核心服务（本 App、Kanzi 桌面、德赛西威组件、高德导航、
 * 语音、投屏、系统 UI/电话/桌面/输入法等）只显示、不清理。</p>
 */
public final class TaskManager {

    private static final String TAG = "TaskManager";

    /** 缓存进程 importance（不列入"正在运行"清单） */
    private static final int IMPORTANCE_CACHED = 600;
    /** 已消失进程 importance */
    private static final int IMPORTANCE_GONE = 1000;
    /** getRunningTasks 的查询上限 */
    private static final int MAX_TASKS = 30;

    /**
     * 白名单——精确包名。命中这些包名的进程只显示、不允许清理。
     */
    private static final Set<String> WHITELIST_EXACT = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(
                    // 本 App：把自己干掉会导致界面消失
                    "com.aion.assistant",
                    // 导航（含备用包名）
                    "com.autonavi.amapauto", "com.autonavi.amapautp",
                    // 德赛西威车机媒体 / HiCar
                    "com.desaysv_automotive.svmedia", "com.desay.hicar", "com.desaysv.hicar",
                    // 手机互联投屏
                    "carlifeapp", "carplayapp", "com.baidu.carlife", "com.baidu.carlifevehicle",
                    // 语音 / 应用管理 / 文件管理
                    "com.iflytek.autofly.voicecoreservice", "com.iflytek.autofly", "com.iflytek.xiri",
                    "com.yunpan.appmanage", "com.gj.openfile",
                    // Android 核心
                    "android", "systemui", "telephony",
                    "com.android.systemui", "com.android.phone",
                    "com.android.providers.telephony", "com.android.server.telecom",
                    "com.android.telecom", "com.android.settings",
                    "com.android.launcher", "com.android.launcher2", "com.android.launcher3",
                    "com.android.inputmethod.latin"
            )));

    /**
     * 白名单——前缀规则。覆盖 Kanzi 桌面全家桶、德赛西威全家桶、高德插件、
     * 讯飞语音全家桶以及 Android 系统核心同族包。
     */
    private static final String[] WHITELIST_PREFIXES = {
            "com.rightware.kanzi",
            "com.desay",                       // 含 com.desaysv.*
            "com.autonavi",                    // 高德及其插件（含 amapautp）
            "com.iflytek.autofly",
            "com.yunpan",
            "com.gj.openfile",
            "com.baidu.carlife",
            "com.android.systemui",
            "com.android.launcher",
            "com.android.inputmethod",
            "com.android.providers.settings",
            "com.android.providers.telephony",
            "com.android.server.telecom",
            "com.android.telephony",
            "com.android.settings"
    };

    /** 一条正在运行的 App 进程信息。 */
    public static final class RunningApp {
        /** 用于清理的包名（进程名冒号前的部分） */
        public final String packageName;
        /** 原始进程名 */
        public final String processName;
        /** 应用名（取不到时退化为包名） */
        public final String label;
        public final int uid;
        public final int pid;
        public final int importance;
        /** PSS 内存，单位 KB */
        public final long memoryKb;
        /** 是否在白名单 / 同 uid 保护范围内 */
        public final boolean protectedApp;
        /** 列表默认是否勾选清理：仅非保护进程勾选 */
        public boolean selected;

        RunningApp(String packageName, String processName, String label, int uid, int pid,
                   int importance, long memoryKb, boolean protectedApp) {
            this.packageName = packageName;
            this.processName = processName;
            this.label = label;
            this.uid = uid;
            this.pid = pid;
            this.importance = importance;
            this.memoryKb = memoryKb;
            this.protectedApp = protectedApp;
            this.selected = !protectedApp;
        }

        /** 展示用内存文本。 */
        public String memoryText() {
            return formatMemory(memoryKb);
        }

        /** 展示用运行状态。 */
        public String importanceText() {
            if (importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND) {
                return "前台";
            }
            if (importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE) {
                return "可见";
            }
            if (importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_PERCEPTIBLE) {
                return "感知中";
            }
            if (importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE) {
                return "后台服务";
            }
            return "后台";
        }
    }

    private TaskManager() {
        // 静态工具类，禁止实例化
    }

    // ------------------------------------------------------------------
    // 白名单
    // ------------------------------------------------------------------

    /**
     * 判断包名是否在白名单中（null / 空包名按保护处理，宁可不清理）。
     */
    public static boolean isWhitelisted(String packageName) {
        if (packageName == null || packageName.isEmpty()) {
            return true;
        }
        if (WHITELIST_EXACT.contains(packageName)) {
            return true;
        }
        for (String prefix : WHITELIST_PREFIXES) {
            if (packageName.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /** 从进程名取包名："com.foo:push" → "com.foo"。 */
    private static String packageOf(String processName) {
        if (processName == null) {
            return "";
        }
        int idx = processName.indexOf(':');
        return idx > 0 ? processName.substring(0, idx) : processName;
    }

    /** 取应用名，取不到就返回包名。 */
    private static String labelOf(PackageManager pm, String packageName) {
        if (pm != null) {
            try {
                ApplicationInfo ai = pm.getApplicationInfo(packageName, 0);
                CharSequence label = pm.getApplicationLabel(ai);
                if (label != null && label.length() > 0) {
                    return label.toString();
                }
            } catch (Throwable t) {
                // 隔离进程 / 已卸载残留：用包名兜底
            }
        }
        return packageName;
    }

    /**
     * 按需解析应用名：label 已解析过（非空且不等于包名）就直接用，否则查 PackageManager。
     * 供 withDetails=false 的轻量列表在真正展示时取标签（最多几条预览，避免冷读几十个 APK）。
     */
    public static String resolveLabel(Context context, RunningApp app) {
        if (app == null) {
            return "";
        }
        if (app.label != null && !app.label.isEmpty() && !app.label.equals(app.packageName)) {
            return app.label;
        }
        return labelOf(context == null ? null : context.getPackageManager(), app.packageName);
    }

    // ------------------------------------------------------------------
    // 列进程
    // ------------------------------------------------------------------

    /**
     * 列出正在运行的 App 进程：getRunningAppProcesses() 为主体，
     * getRunningTasks(30) 补前台任务，按 importance 过滤掉缓存 / 已消失进程。
     */
    public static List<RunningApp> listRunningApps(Context context) {
        return listRunningApps(context, true);
    }

    /**
     * 列出正在运行的 App 进程。
     *
     * @param withDetails true：逐个 PID 读 PSS 内存并解析应用名（应用管理详情页用，较慢）；
     *                    false：不调 getProcessMemoryInfo（memoryKb=0）、不解析应用名
     *                    （label 暂填包名，需要时用 {@link #resolveLabel} 按需解析）。
     */
    public static List<RunningApp> listRunningApps(Context context, boolean withDetails) {
        List<RunningApp> result = new ArrayList<>();
        if (context == null) {
            return result;
        }
        ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        if (am == null) {
            return result;
        }
        PackageManager pm = context.getPackageManager();
        int myUid = Process.myUid();
        // 以包名为 key 合并同名多进程，保留最靠前的状态和最大的内存读数
        Map<String, RunningApp> merged = new LinkedHashMap<>();

        List<ActivityManager.RunningAppProcessInfo> processes = null;
        try {
            processes = am.getRunningAppProcesses();
        } catch (Throwable t) {
            Log.w(TAG, "getRunningAppProcesses failed: " + t);
        }
        if (processes != null) {
            // 先按 importance 过滤，只对最终保留的 PID 读内存（/proc/<pid>/smaps 很贵）
            List<ActivityManager.RunningAppProcessInfo> kept = new ArrayList<>();
            List<String> keptPkgs = new ArrayList<>();
            for (int i = 0; i < processes.size(); i++) {
                ActivityManager.RunningAppProcessInfo info = processes.get(i);
                if (info == null || info.processName == null || info.processName.isEmpty()) {
                    continue;
                }
                // 按 importance 过滤：缓存进程、已消失进程不列入
                if (info.importance >= IMPORTANCE_CACHED || info.importance >= IMPORTANCE_GONE) {
                    continue;
                }
                String pkg = packageOf(info.processName);
                if (pkg.isEmpty()) {
                    continue;
                }
                kept.add(info);
                keptPkgs.add(pkg);
            }
            android.os.Debug.MemoryInfo[] memInfos = null;
            if (withDetails && !kept.isEmpty()) {
                int[] pids = new int[kept.size()];
                for (int i = 0; i < kept.size(); i++) {
                    pids[i] = kept.get(i).pid;
                }
                try {
                    memInfos = am.getProcessMemoryInfo(pids);
                } catch (Throwable t) {
                    Log.w(TAG, "getProcessMemoryInfo failed: " + t);
                }
            }
            for (int i = 0; i < kept.size(); i++) {
                ActivityManager.RunningAppProcessInfo info = kept.get(i);
                long memoryKb = 0;
                if (memInfos != null && i < memInfos.length && memInfos[i] != null) {
                    android.os.Debug.MemoryInfo m = memInfos[i];
                    memoryKb = (long) m.dalvikPss + m.nativePss + m.otherPss;
                }
                putMerged(merged, pm, myUid, keptPkgs.get(i), info.processName, info.uid, info.pid,
                        info.importance, memoryKb, withDetails);
            }
        }

        // 前台任务兜底：某些 ROM 上 getRunningAppProcesses 会漏掉前台 Activity
        // （getRunningTasks 在 5.0+ 只能看到自己的任务，拿不到就跳过，不影响主流程）
        try {
            List<ActivityManager.RunningTaskInfo> tasks = am.getRunningTasks(MAX_TASKS);
            if (tasks != null) {
                for (ActivityManager.RunningTaskInfo task : tasks) {
                    if (task == null || task.topActivity == null) {
                        continue;
                    }
                    String pkg = task.topActivity.getPackageName();
                    if (pkg == null || pkg.isEmpty()) {
                        continue;
                    }
                    RunningApp existing = merged.get(pkg);
                    if (existing == null) {
                        int uid = -1;
                        try {
                            uid = pm.getApplicationInfo(pkg, PackageManager.MATCH_DISABLED_COMPONENTS).uid;
                        } catch (Exception ignored) { }
                        putMerged(merged, pm, myUid, pkg, pkg, uid, 0,
                                ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND, 0, withDetails);
                    } else if (existing.importance > ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND) {
                        // 保持最靠前的状态；RunningApp.importance 为 final，这里只记录日志
                        Log.d(TAG, "task suggests foreground app: " + pkg);
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "getRunningTasks failed (expected on modern Android): " + t);
        }

        result.addAll(merged.values());
        // 前台在前、内存大的在前
        Collections.sort(result, new Comparator<RunningApp>() {
            @Override
            public int compare(RunningApp a, RunningApp b) {
                if (a.importance != b.importance) {
                    return a.importance < b.importance ? -1 : 1;
                }
                return a.memoryKb > b.memoryKb ? -1 : (a.memoryKb < b.memoryKb ? 1 : 0);
            }
        });
        Log.i(TAG, "listRunningApps: " + result.size() + " apps");
        return result;
    }

    private static void putMerged(Map<String, RunningApp> merged, PackageManager pm, int myUid,
                                  String pkg, String processName, int uid, int pid,
                                  int importance, long memoryKb, boolean withDetails) {
        boolean protectedApp = isWhitelisted(pkg) || uid <= 0
                || (uid % 100000) < 10000 || uid == myUid;
        RunningApp old = merged.get(pkg);
        if (old == null) {
            merged.put(pkg, new RunningApp(pkg, processName,
                    withDetails ? labelOf(pm, pkg) : pkg,
                    uid, pid, importance, memoryKb, protectedApp));
            return;
        }
        // 同名多进程：取更靠前的 importance 和更大的内存；任一进程受保护则整体受保护
        if (importance < old.importance) {
            // importance 是 final：用新对象替换，保留勾选状态
            RunningApp fresh = new RunningApp(pkg, processName, old.label,
                    old.uid == 0 ? uid : old.uid, old.pid == 0 ? pid : old.pid,
                    importance, Math.max(old.memoryKb, memoryKb), old.protectedApp || protectedApp);
            fresh.selected = old.selected;
            merged.put(pkg, fresh);
        }
    }

    // ------------------------------------------------------------------
    // 清理
    // ------------------------------------------------------------------

    /**
     * 清理选中的包：跳过白名单（双重保险），优先反射 forceStopPackage，
     * 失败回退 killBackgroundProcesses。返回实际执行成功的 App 数量。
     */
    public static int cleanPackages(Context context, List<String> packageNames) {
        if (context == null || packageNames == null || packageNames.isEmpty()) {
            return 0;
        }
        ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        if (am == null) {
            return 0;
        }
        int cleaned = 0;
        for (String pkg : packageNames) {
            if (pkg == null || pkg.isEmpty() || isWhitelisted(pkg)
                    || SafetyPolicy.blocksDestructiveOperation(context, pkg)) {
                Log.i(TAG, "skip protected package: " + pkg);
                continue;
            }
            if (forceStop(am, pkg)) {
                cleaned++;
            }
        }
        Log.i(TAG, "cleanPackages: cleaned=" + cleaned);
        return cleaned;
    }

    /** Per-package outcomes are request submission, NEVER a claim that the process exited. */
    public static String cleanPackagesReport(Context context, List<String> packages, boolean force) {
        if (context==null || packages==null) return "UNKNOWN：上下文或目标缺失";
        ActivityManager am=(ActivityManager)context.getSystemService(Context.ACTIVITY_SERVICE);
        if (am==null) return "UNKNOWN：ActivityManager 不可用";
        StringBuilder log=new StringBuilder("清理结果（SUBMITTED 仅代表调用已提交，不代表进程已退出）\n");
        for (String pkg:new java.util.LinkedHashSet<>(packages)) {
            if (Thread.currentThread().isInterrupted()) { log.append("后续目标取消，未提交\n"); break; }
            if (log.length()>60000) { log.append("日志预算用尽，后续目标未提交\n"); break; }
            boolean protectedTarget=pkg==null || pkg.isEmpty() || isWhitelisted(pkg)
                    || SafetyPolicy.blocksDestructiveOperation(context,pkg);
            if (!force && !protectedTarget) {
                try {
                    ApplicationInfo info=context.getPackageManager().getApplicationInfo(pkg,0);
                    protectedTarget=(info.flags & (ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP))!=0;
                } catch (Throwable unknown) { protectedTarget=true; }
            }
            if (protectedTarget) {
                log.append(pkg).append(" : PROTECTED/UNKNOWN，未提交\n"); continue;
            }
            boolean submitted=false;
            if (force) submitted=forceStop(am,pkg);
            else try { am.killBackgroundProcesses(pkg); submitted=true; }
            catch (Throwable failure) { Log.w(TAG,"background request failed "+pkg,failure); }
            log.append(pkg).append(submitted ? " : SUBMITTED（退出状态未核实）\n" : " : FAILED（请求失败）\n");
        }
        return log.toString();
    }

    /**
     * 反射调用隐藏 API ActivityManager.forceStopPackage(String)。
     * platform 签名 / uid1000 下可用；任何异常都吞掉，失败由调用方回退。
     */
    private static boolean forceStop(ActivityManager am, String pkg) {
        try {
            Method method = am.getClass().getMethod("forceStopPackage", String.class);
            method.setAccessible(true);
            method.invoke(am, pkg);
            Log.i(TAG, "forceStopPackage ok: " + pkg);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "forceStopPackage failed for " + pkg + ": " + t);
        }
        // 回退：公开 API，只需 KILL_BACKGROUND_PROCESSES 权限（manifest 已有）
        try {
            am.killBackgroundProcesses(pkg);
            Log.i(TAG, "killBackgroundProcesses ok: " + pkg);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "killBackgroundProcesses failed for " + pkg + ": " + t);
            return false;
        }
    }

    /** 把 KB 格式化成白话内存文本。 */
    public static String formatMemory(long kb) {
        if (kb <= 0) {
            return "内存 --";
        }
        if (kb < 1024) {
            return kb + " KB";
        }
        return String.format("%.1f MB", kb / 1024.0);
    }
}
