package com.aion.assistant.apps;

import android.app.ActivityManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import com.aion.assistant.core.SafetyPolicy;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.text.Collator;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 应用管理核心逻辑（纯静态工具类，不含任何 UI）。
 *
 * <p>数据读取：PackageManager.getInstalledPackages(GET_PERMISSIONS) 一次拿到
 * 包名 / 应用名 / 版本 / 安装时间 / 更新时间 / 权限 / APK 路径，再用
 * {@code new File(sourceDir).length()} 算 APK 大小。整套扫描在调用方的后台线程里跑。</p>
 *
 * <p>操作实现（本 App 是 sharedUserId=android.uid.system 的 platform 签系统 App，uid=1000）：</p>
 * <ul>
 *   <li>强制停止：优先反射 ActivityManager.forceStopPackage(String)（隐藏 API，需要
 *       FORCE_STOP_PACKAGES 权限），失败则退回 {@code am force-stop} 命令；</li>
 *   <li>停用/启用：公开 API PackageManager.setApplicationEnabledSetting（需要
 *       CHANGE_COMPONENT_ENABLED_STATE 权限），失败退回 {@code pm disable-user / pm enable}；</li>
 *   <li>清除数据：框架没有"清别的应用数据"的公开 API（ActivityManager.clearApplicationUserData
 *       只能清自己），统一走 {@code pm clear}；</li>
 *   <li>卸载：公开 API PackageInstaller.uninstall(pkg, IntentSender)，持 DELETE_PACKAGES 权限时
 *       系统不弹确认框，结果通过 PendingIntent 广播异步回传（60 秒收不到回执会超时注销并回调失败）；
 *       失败退回 {@code pm uninstall}。</li>
 * </ul>
 *
 * <p>安全护栏：{@link #isCriticalSystemPackage(String)} 名单里的关键系统应用（SystemUI、设置、
 * 电话、桌面、输入法…）在强制停止 / 清除数据 / 停用启用 / 卸载四个入口一律直接拒绝（返回失败的
 * {@link OpResult}）。UI 层也会把这些按钮置灰，两处各拦一道，防止误操作把车机搞崩。</p>
 *
 * <p>注意：所有方法都会抛异常的地方都已 try/catch，统一返回 {@link OpResult}，
 * 调用方只需把结果丢给 Toast 即可。</p>
 */
public final class AppManager {

    private static final String TAG = "AionAppManager";

    /** shell 命令最长等待时间：超时直接 destroy 进程，避免后台线程被卡死 */
    private static final long SHELL_TIMEOUT_MS = 8000L;

    /**
     * 卸载结果等待超时：超过这个时间还没收到系统广播，就注销接收器并回调失败。
     * 不兜底的话，系统偶尔不回广播时接收器会一直挂在系统里，连带持有 callback（Activity）泄漏。
     */
    private static final long UNINSTALL_TIMEOUT_MS = 60000L;

    /**
     * 卸载 PendingIntent 的 requestCode 计数器。
     * 不用 packageName.hashCode()：同一个包连续两次卸载 requestCode 相同，会覆盖上一个 PendingIntent。
     */
    private static final AtomicInteger UNINSTALL_REQUEST_CODE = new AtomicInteger(1000);

    /** 操作被保护策略拦下时统一用这句提示（UI 的置灰按钮 Toast 也引用它，保证文案一致） */
    public static final String BLOCKED_MESSAGE = "关键系统应用，已禁止操作";

    /**
     * 关键系统应用黑名单（精确包名）。
     *
     * <p>这些包一停用 / 一清数据 / 一卸载，车机基本就废了：SystemUI 没了状态栏导航栏和
     * 所有弹窗，Settings 没了设置入口，providers.settings 没了全局设置存储，phone /
     * providers.telephony / server.telecom 挂了就没法打电话，launcher 没了就没桌面，
     * 输入法没了就没法输字。所以一律禁止在本模块里对它们做任何操作。</p>
     */
    private static final Set<String> CRITICAL_SYSTEM_PACKAGES = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(
                    "android",                          // framework 本体（framework-res.apk）
                    "com.android.systemui",             // 状态栏 / 导航栏 / 通知栏
                    "com.android.settings",             // 系统设置
                    "com.android.providers.settings",   // 全局设置数据库
                    "com.android.launcher3",            // 桌面（AOSP 8.1 默认 launcher）
                    "com.android.inputmethod.latin",    // AOSP 输入法
                    "com.android.phone",                // 电话（Telephony 入口）
                    "com.android.providers.telephony",  // 短信 / 电话数据库
                    "com.android.server.telecom"        // 通话服务
            )));

    /**
     * 关键系统应用前缀规则：各家 ROM 的包名会有变体
     * （com.android.launcher / launcher2 / launcher3、输入法 com.android.inputmethod.pinyin …），
     * 用前缀兜住这些同族包。
     */
    private static final String[] CRITICAL_PACKAGE_PREFIXES = {
            "com.android.launcher",             // 桌面系列
            "com.android.inputmethod",          // 输入法系列
            "com.android.systemui",             // 状态栏系列
            "com.android.providers.settings",   // 设置存储系列
            "com.android.providers.telephony",  // 通信数据系列
            "com.android.server.telecom",       // 通话服务系列
            "com.android.settings",             // 设置系列（含 settings.intelligence 之类插件）
            "com.android.phone"                 // 电话系列
    };

    /**
     * 判断某个包是否属于「关键系统应用」——即本模块禁止做任何操作的保护对象。
     *
     * <p>判断规则：先看 {@link #CRITICAL_SYSTEM_PACKAGES} 精确名单（Set.contains），
     * 再按 {@link #CRITICAL_PACKAGE_PREFIXES} 前缀兜住同族变体包。</p>
     */
    public static boolean isCriticalSystemPackage(String packageName) {
        if (packageName == null || packageName.isEmpty()) {
            return false;
        }
        if (SafetyPolicy.isProtectedName(packageName)) {
            return true;
        }
        if (CRITICAL_SYSTEM_PACKAGES.contains(packageName)) {
            return true;
        }
        for (int i = 0; i < CRITICAL_PACKAGE_PREFIXES.length; i++) {
            if (packageName.startsWith(CRITICAL_PACKAGE_PREFIXES[i])) {
                return true;
            }
        }
        return false;
    }

    /** 纯静态工具类，禁止实例化 */
    private AppManager() {
    }

    // ------------------------------------------------------------------
    // 操作结果
    // ------------------------------------------------------------------

    /** 一次操作的结果：成功与否 + 可直接显示的提示文本。 */
    public static final class OpResult {
        public final boolean ok;
        public final String message;

        private OpResult(boolean ok, String message) {
            this.ok = ok;
            this.message = message == null ? "" : message;
        }

        public static OpResult ok(String message) {
            return new OpResult(true, message);
        }

        public static OpResult fail(String message) {
            return new OpResult(false, message);
        }

        @Override
        public String toString() {
            return (ok ? "成功: " : "失败: ") + message;
        }
    }

    /** 异步操作（卸载）的回调，回调一定在主线程执行。 */
    public interface OpCallback {
        void onResult(OpResult result);
    }

    // ------------------------------------------------------------------
    // 读取已安装应用
    // ------------------------------------------------------------------

    /**
     * 扫描设备上全部已安装应用。
     *
     * <p><b>耗时操作，必须在后台线程调用</b>（要读上百个包的应用名资源和 APK 文件长度）。
     * 返回的列表已排序：用户应用在前、系统应用在后，同组内按名称排序（中文按拼音）。</p>
     */
    public static List<InstalledApp> loadInstalledApps(Context context) {
        final PackageManager pm = context.getPackageManager();
        List<PackageInfo> packages;
        try {
            // GET_PERMISSIONS：顺带把 requestedPermissions 一起读出来，详情对话框直接可用
            packages = pm.getInstalledPackages(PackageManager.GET_PERMISSIONS);
        } catch (Throwable t) {
            Log.w(TAG, "getInstalledPackages(GET_PERMISSIONS) 失败，退回不带权限的读取", t);
            try {
                packages = pm.getInstalledPackages(0);
            } catch (Throwable t2) {
                Log.e(TAG, "读取已安装应用失败", t2);
                packages = Collections.emptyList();
            }
        }

        final List<InstalledApp> list = new ArrayList<>(packages.size());
        for (int i = 0; i < packages.size(); i++) {
            final PackageInfo info = packages.get(i);
            // applicationInfo 为 null 的条目（理论不会有）直接跳过
            if (info == null || info.applicationInfo == null || info.packageName == null) {
                continue;
            }
            try {
                list.add(toInstalledApp(pm, info));
            } catch (Throwable t) {
                // 单个应用解析失败不能影响整张列表
                Log.w(TAG, "解析应用信息失败: " + info.packageName, t);
            }
        }

        sortApps(list);
        return list;
    }

    /** 把 PackageManager 给的 PackageInfo 映射成 UI 用的 InstalledApp。 */
    private static InstalledApp toInstalledApp(PackageManager pm, PackageInfo info) {
        final ApplicationInfo ai = info.applicationInfo;

        // 1) 应用名：取应用自己的 android:label，取不到就退回包名
        String label;
        try {
            CharSequence cs = pm.getApplicationLabel(ai);
            label = (cs == null || cs.length() == 0) ? info.packageName : cs.toString();
        } catch (Throwable t) {
            label = info.packageName;
        }

        // 2) 版本号：API 28 起 versionCode 是 long（getLongVersionCode），低版本只有 int 字段
        final long versionCode;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            versionCode = info.getLongVersionCode();
        } else {
            versionCode = info.versionCode;
        }

        // 3) 系统应用：预装在 /system /vendor 等分区带 FLAG_SYSTEM；
        //    被升级过的系统应用还带 FLAG_UPDATED_SYSTEM_APP，两个都算系统应用
        final boolean systemApp =
                (ai.flags & (ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0;

        // 4) APK 大小：base.apk 的文件长度（split APK 不计入，车机应用基本都是单 APK）
        long apkSize = 0L;
        if (ai.sourceDir != null) {
            File apk = new File(ai.sourceDir);
            if (apk.exists()) {
                apkSize = apk.length();
            }
        }

        // 5) 启用状态：用于列表打「已停用」标记 + 详情里决定按钮显示「停用」还是「启用」
        int enabledSetting;
        try {
            enabledSetting = pm.getApplicationEnabledSetting(info.packageName);
        } catch (Throwable t) {
            enabledSetting = PackageManager.COMPONENT_ENABLED_STATE_DEFAULT;
        }

        // 6) 安装时间 / 更新时间：PackageInfo 自带，无需额外查询
        return new InstalledApp(
                info.packageName,
                label,
                info.versionName,
                versionCode,
                systemApp,
                apkSize,
                info.firstInstallTime,
                info.lastUpdateTime,
                enabledSetting,
                ai.sourceDir,
                info.requestedPermissions);
    }

    /** 排序：用户应用在前，系统应用在后；同组内按应用名排（Collator 让中文按拼音排）。 */
    private static void sortApps(List<InstalledApp> list) {
        final Collator collator = Collator.getInstance(Locale.CHINA);
        Collections.sort(list, (a, b) -> {
            if (a.isSystemApp() != b.isSystemApp()) {
                return a.isSystemApp() ? 1 : -1;
            }
            int byName = collator.compare(a.getLabel(), b.getLabel());
            if (byName != 0) {
                return byName;
            }
            // 同名（例如系统里两个"设置"）时按包名兜底，保证顺序稳定
            return a.getPackageName().compareTo(b.getPackageName());
        });
    }

    // ------------------------------------------------------------------
    // 操作 1：强制停止
    // ------------------------------------------------------------------

    /**
     * 强制停止应用。
     *
     * <p>两条路径：</p>
     * <ol>
     *   <li>反射 {@code ActivityManager.forceStopPackage(String)} —— 隐藏 API，
     *       AOSP 8.1 里由 AMS 校验 FORCE_STOP_PACKAGES 权限（signature|privileged，
     *       platform 签名 + uid 1000 自动授予）；</li>
     *   <li>反射不可用/被拒时，退回 {@code am force-stop <pkg>}。</li>
     * </ol>
     */
    public static OpResult forceStop(Context context, String packageName) {
        if (!SafetyPolicy.isPackageInstalled(context, packageName)) {
            return OpResult.fail("该应用已卸载或不存在，请刷新列表");
        }
        // 安全护栏：关键系统应用一律拒绝
        if (isCriticalSystemPackage(packageName)
                || SafetyPolicy.blocksDestructiveOperation(context, packageName)) {
            Log.w(TAG, "拒绝强制停止关键系统应用: " + packageName);
            return OpResult.fail(BLOCKED_MESSAGE);
        }
        try {
            Context appContext = context.getApplicationContext();
            ActivityManager am = (ActivityManager) appContext.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                // 隐藏 API 编译期拿不到，用反射调用；Android 8.1 上该方法存在且可用
                Method method = ActivityManager.class.getMethod("forceStopPackage", String.class);
                method.invoke(am, packageName);
                Log.i(TAG, "forceStopPackage 反射调用成功: " + packageName);
                return OpResult.ok("已强制停止：" + packageName);
            }
        } catch (Throwable t) {
            // 反射失败（权限不足 / 厂商 ROM 改了方法签名）→ 继续走 shell
            Log.w(TAG, "forceStopPackage 反射不可用，改用 am 命令: " + t);
        }

        ShellResult r = execShell("am force-stop " + shellQuote(packageName));
        if (r.exitCode == 0 && !r.output.contains("Exception") && !r.output.contains("Error")) {
            Log.i(TAG, "am force-stop 成功: " + packageName);
            return OpResult.ok("已强制停止：" + packageName);
        }
        return OpResult.fail("强制停止失败：" + r.firstLine());
    }

    // ------------------------------------------------------------------
    // 操作 2：清除数据
    // ------------------------------------------------------------------

    /**
     * 清除应用数据（等价于系统设置里的「清除数据」）。
     *
     * <p>只能走 {@code pm clear}：框架层没有公开 API 能清别的应用的数据
     * （ActivityManager.clearApplicationUserData 仅限自己这个包，且隐藏版本在 8.x 之后已移除）。
     * 成功时 pm 会输出 "Success"。</p>
     */
    public static OpResult clearData(Context context, String packageName) {
        if (!SafetyPolicy.isPackageInstalled(context, packageName)) {
            return OpResult.fail("该应用已卸载或不存在，请刷新列表");
        }
        // 安全护栏：关键系统应用一律拒绝
        if (isCriticalSystemPackage(packageName)
                || SafetyPolicy.blocksDestructiveOperation(context, packageName)) {
            Log.w(TAG, "拒绝清除关键系统应用数据: " + packageName);
            return OpResult.fail(BLOCKED_MESSAGE);
        }
        ShellResult r = execShell("pm clear " + shellQuote(packageName));
        String out = r.output.trim();
        Log.i(TAG, "pm clear " + packageName + " → exit=" + r.exitCode + " out=" + out);
        if (out.contains("Success") || out.contains("成功")) {
            return OpResult.ok("已清除数据：" + packageName);
        }
        return OpResult.fail("清除数据失败：" + r.firstLine());
    }

    // ------------------------------------------------------------------
    // 操作 3：停用 / 启用
    // ------------------------------------------------------------------

    /**
     * 停用或启用应用。
     *
     * <p>主路径：公开 API {@link PackageManager#setApplicationEnabledSetting}，
     * 需要 CHANGE_COMPONENT_ENABLED_STATE 权限（signature|privileged，platform 签名自动授予）。</p>
     *
     * <p>状态取值：停用用 COMPONENT_ENABLED_STATE_DISABLED_USER（与 {@code pm disable-user} 一致，
     * 用户以后还能在系统设置里手工启用）；启用用 COMPONENT_ENABLED_STATE_ENABLED（与 {@code pm enable} 一致）。
     * flags 传 0，与 pm 命令的行为保持一致。</p>
     */
    public static OpResult setEnabled(Context context, String packageName, boolean enable) {
        // Destructive disable is guarded; restoring an existing disabled package remains possible.
        if (context == null || packageName == null || packageName.isEmpty()) {
            return OpResult.fail("无效应用");
        }
        if (!SafetyPolicy.isPackageInstalled(context, packageName)) {
            return OpResult.fail("该应用已卸载或不存在，请刷新列表");
        }
        if (!enable && (isCriticalSystemPackage(packageName)
                || SafetyPolicy.blocksDestructiveOperation(context, packageName))) {
            Log.w(TAG, "拒绝停用/启用关键系统应用: " + packageName);
            return OpResult.fail(BLOCKED_MESSAGE);
        }
        try {
            PackageManager pm = context.getApplicationContext().getPackageManager();
            int newState = enable
                    ? PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                    : PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER;
            pm.getApplicationInfo(packageName, PackageManager.MATCH_DISABLED_COMPONENTS);
            pm.setApplicationEnabledSetting(packageName, newState, 0);
            if (pm.getApplicationEnabledSetting(packageName) == newState) {
                return OpResult.ok((enable ? "已启用：" : "已停用：") + packageName);
            }
        } catch (Throwable t) {
            // 权限不足 / 包不存在（IllegalArgumentException）等 → 退回 pm 命令再试一次
            Log.w(TAG, "setApplicationEnabledSetting 失败，改用 pm 命令: " + packageName, t);
        }

        String command = enable
                ? "pm enable " + shellQuote(packageName)
                : "pm disable-user --user 0 " + shellQuote(packageName);
        ShellResult r = execShell(command);
        Log.i(TAG, command + " → exit=" + r.exitCode + " out=" + r.output.trim());
        try {
            PackageManager pm = context.getApplicationContext().getPackageManager();
            int expected = enable ? PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                    : PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER;
            if (r.exitCode == 0 && pm.getApplicationEnabledSetting(packageName) == expected) {
                return OpResult.ok((enable ? "已启用：" : "已停用：") + packageName);
            }
        } catch (Throwable unknown) {
            return OpResult.fail("状态读取失败，无法确认操作结果");
        }
        return OpResult.fail((enable ? "启用失败：" : "停用失败：") + r.firstLine());
    }

    // ------------------------------------------------------------------
    // 操作 4：卸载
    // ------------------------------------------------------------------

    /**
     * 卸载结果广播的 action 前缀。
     * 用本 App 包名拼出来，不写死 "com.aion.assistant"：换包名 / 多渠道包也不会串到别的 App。
     */
    private static String uninstallResultAction(Context appContext) {
        return appContext.getPackageName() + ".apps.UNINSTALL_RESULT";
    }

    /**
     * 卸载应用（异步，结果通过 callback 回主线程）。
     *
     * <p>主路径：公开 API {@code PackageInstaller.uninstall(packageName, IntentSender)}。
     * 持 DELETE_PACKAGES 权限时系统直接删、不弹确认框；删除结果由系统通过 statusReceiver
     * 回传，里面带 {@link PackageInstaller#EXTRA_STATUS}（也带 sessionId 等）。这里用一条
     * 包内广播（PendingIntent.getBroadcast）接收。</p>
     *
     * <p>接收器的生命周期全交给 {@link UninstallReceiver}：注册后最多等
     * {@link #UNINSTALL_TIMEOUT_MS} 毫秒 —— 收到广播就注销并回调真实结果；收不到就超时注销并
     * 回调失败，不会把接收器（以及它持有的 callback / Activity）永久留在系统里。</p>
     *
     * <p>兜底：PackageInstaller 调用直接抛异常时，后台线程跑 {@code pm uninstall}。</p>
     *
     * @param callback 可为 null；回调一定在主线程
     */
    public static void uninstall(final Context context, final String packageName,
                                 final OpCallback callback) {
        if (!SafetyPolicy.isPackageInstalled(context, packageName)) {
            deliverResult(callback, OpResult.fail("该应用已卸载或不存在，请刷新列表"));
            return;
        }
        // 安全护栏：关键系统应用一律拒绝
        if (isCriticalSystemPackage(packageName)
                || SafetyPolicy.blocksDestructiveOperation(context, packageName)) {
            Log.w(TAG, "拒绝卸载关键系统应用: " + packageName);
            deliverResult(callback, OpResult.fail(BLOCKED_MESSAGE));
            return;
        }
        final Context appContext = context.getApplicationContext();
        UninstallReceiver receiver = null;
        try {
            // requestCode 用递增计数器，action 里带上同一个序号：每次卸载请求都唯一，
            // 同一个包连点两次「卸载」也不会互相覆盖 PendingIntent / 收到对方的结果
            final int requestCode = UNINSTALL_REQUEST_CODE.incrementAndGet();
            final String action = uninstallResultAction(appContext) + "." + requestCode + "." + java.util.UUID.randomUUID();

            receiver = new UninstallReceiver(appContext, callback, packageName);
            // 注册接收器 + 起 60 秒超时计时（内部都用主线程 Handler）
            receiver.register(action);

            Intent resultIntent = new Intent(action).setPackage(appContext.getPackageName());
            // FLAG_IMMUTABLE：Android 12+ 要求 PendingIntent 必须显式声明可变性，否则 getBroadcast 抛
            // IllegalArgumentException（该常量 API 23 就有，minSdk 24 可直接用）
            PendingIntent pendingIntent = PendingIntent.getBroadcast(
                    appContext, requestCode, resultIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT
                            | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0));

            PackageInstaller installer = appContext.getPackageManager().getPackageInstaller();
            installer.uninstall(packageName, pendingIntent.getIntentSender());
            Log.i(TAG, "PackageInstaller.uninstall 请求已发出: " + packageName + " action=" + action);
            return;
        } catch (Throwable t) {
            Log.w(TAG, "PackageInstaller.uninstall 失败，改用 pm uninstall: " + packageName, t);
            // 请求没发出去：注销接收器 + 取消超时计时，避免泄漏（结果由下面的 pm uninstall 回调给出）
            if (receiver != null && !receiver.cancel()) {
                // Timeout/final callback already won; never issue a second uninstall or callback.
                return;
            }
        }

        // 兜底：pm uninstall
        new Thread(() -> {
            ShellResult r = execShell("pm uninstall " + shellQuote(packageName));
            Log.i(TAG, "pm uninstall " + packageName + " → exit=" + r.exitCode + " out=" + r.output.trim());
            OpResult result;
            if (r.exitCode == 0 && (r.output.contains("Success") || r.output.contains("成功"))) {
                result = verifyUninstalled(appContext, packageName);
            } else {
                result = OpResult.fail("卸载失败：" + r.firstLine());
            }
            deliverResult(callback, result);
        }, "apps-pm-uninstall").start();
    }

    /**
     * 卸载结果接收器：把「注册 → 等广播 / 等超时 → 注销 → 回调」整套生命周期收在一个类里。
     *
     * <p>三条结束路径，用 AtomicBoolean 保证只收尾一次、只回调一次：</p>
     * <ol>
     *   <li>收到系统发回的卸载结果广播 → 注销并回调真实结果；</li>
     *   <li>超过 {@link #UNINSTALL_TIMEOUT_MS} 还没收到 → 注销并回调失败（系统有时不给回执，不兜底就泄漏）；</li>
     *   <li>请求根本没发出去 → {@link #cancel()} 立即注销并取消计时，不回调（结果走 pm 兜底）。</li>
     * </ol>
     */
    private static final class UninstallReceiver extends BroadcastReceiver {
        private final Context appContext;
        private final OpCallback callback;
        private final String packageName;
        /** 主线程 Handler：注册用它 → onReceive 在主线程；同时用它排超时任务 */
        private final Handler mainHandler;
        /** 超时兜底任务，60 秒后执行 */
        private final Runnable timeoutTask;
        /** 是否已经收尾（false → true 只有一次能成功） */
        private final AtomicBoolean finished = new AtomicBoolean(false);
        private final AtomicBoolean confirming = new AtomicBoolean(false);
        private final AtomicBoolean verifying = new AtomicBoolean(false);

        UninstallReceiver(Context appContext, OpCallback callback, String packageName) {
            this.appContext = appContext;
            this.callback = callback;
            this.packageName = packageName;
            this.mainHandler = new Handler(Looper.getMainLooper());
            // 超时兜底：等了 UNINSTALL_TIMEOUT_MS 还没等到广播，就按失败收尾（同时注销接收器）
            this.timeoutTask = () -> finish(OpResult.fail(
                    "卸载超时（" + (UNINSTALL_TIMEOUT_MS / 1000L) + " 秒内系统未返回结果），请重新扫描确认："
                            + packageName));
        }

        /** 注册接收器（主线程 Handler：onReceive 在主线程跑，回调可直接刷新 UI）并启动超时计时。 */
        void register(String action) {
            appContext.registerReceiver(this, new IntentFilter(action), null, mainHandler);
            mainHandler.postDelayed(timeoutTask, UNINSTALL_TIMEOUT_MS);
        }

        /** 请求没发出去时立即撤销注册并取消计时，不回调。 */
        boolean cancel() {
            if (!finished.compareAndSet(false, true)) return false;
            mainHandler.removeCallbacks(timeoutTask);
            safeUnregister();
            return true;
        }

        @Override
        public void onReceive(Context context, Intent intent) {
            if (finished.get()) return;
            int status=intent==null ? PackageInstaller.STATUS_FAILURE
                    : intent.getIntExtra(PackageInstaller.EXTRA_STATUS,PackageInstaller.STATUS_FAILURE);
            if (status==PackageInstaller.STATUS_PENDING_USER_ACTION) {
                if (!confirming.compareAndSet(false,true)) return;
                try {
                    Intent confirmation=intent.getParcelableExtra(Intent.EXTRA_INTENT);
                    if (confirmation==null) throw new IllegalStateException("缺少系统确认 Intent");
                    confirmation.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    appContext.startActivity(confirmation); // User must decide; never auto-confirms.
                } catch (Throwable failure) {
                    finish(OpResult.fail("无法打开系统卸载确认，未确认卸载："+packageName));
                }
                return; // Keep receiver and its original timeout until final system result.
            }
            if (status!=PackageInstaller.STATUS_SUCCESS) { finish(parseResult(intent)); return; }
            if (!verifying.compareAndSet(false,true)) return;
            Thread verifier=new Thread(() -> finish(verifyUninstalled(appContext,packageName)),
                    "apps-uninstall-verify");
            verifier.setDaemon(true);
            try { verifier.start(); }
            catch (Throwable failure) { finish(OpResult.fail("卸载状态 UNKNOWN：核验线程未启动")); }
        }

        /** 把系统回传的 Intent 解析成 OpResult。 */
        private OpResult parseResult(Intent intent) {
            final int status = intent == null
                    ? PackageInstaller.STATUS_FAILURE
                    : intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            final String statusMessage = intent == null
                    ? null
                    : intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
            if (status == PackageInstaller.STATUS_SUCCESS) {
                return OpResult.ok("已卸载：" + packageName);
            }
            return OpResult.fail("卸载失败（status=" + status + "）"
                    + (statusMessage == null || statusMessage.isEmpty() ? "" : "：" + statusMessage));
        }

        /** 唯一的收尾入口：取消计时 + 注销接收器，且只回调一次。 */
        private void finish(OpResult result) {
            if (!finished.compareAndSet(false, true)) {
                // 已经收过尾（超时后才收到广播 / 重复广播 / 已 cancel），直接忽略
                return;
            }
            mainHandler.removeCallbacks(timeoutTask);
            safeUnregister();
            deliverResult(callback, result);
        }

        /** 注销自己；重复注销或没注册过时系统会抛 IllegalArgumentException，忽略即可。 */
        private void safeUnregister() {
            try {
                appContext.unregisterReceiver(this);
            } catch (Throwable ignored) {
                // 已注销过
            }
        }
    }

    /** Current-user package state, not merely status=SUCCESS or shell output. */
    private static OpResult verifyUninstalled(Context context, String packageName) {
        try {
            context.getPackageManager().getPackageInfo(packageName,0);
            return OpResult.fail("卸载状态 UNKNOWN：包仍安装，请重新扫描核实："+packageName);
        } catch (PackageManager.NameNotFoundException absent) {
            return OpResult.ok("已核实当前用户不再安装："+packageName);
        } catch (Throwable unavailable) {
            return OpResult.fail("卸载状态 UNKNOWN：最终包状态不可读："+packageName);
        }
    }

    /** 把结果切回主线程交给回调（回调里要 Toast / 刷新列表）。 */
    private static void deliverResult(final OpCallback callback, final OpResult result) {
        if (callback == null) {
            return;
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            callback.onResult(result);
        } else {
            new Handler(Looper.getMainLooper()).post(() -> callback.onResult(result));
        }
    }

    // ------------------------------------------------------------------
    // shell 执行（pm / am 命令）
    // ------------------------------------------------------------------

    /** shell 执行结果：退出码 + 合并后的输出（stdout 与 stderr 已合并）。 */
    private static final class ShellResult {
        final int exitCode;
        final String output;

        ShellResult(int exitCode, String output) {
            this.exitCode = exitCode;
            this.output = output == null ? "" : output;
        }

        /** 取第一行非空输出，用于拼失败提示。 */
        String firstLine() {
            String[] lines = output.split("\n");
            for (int i = 0; i < lines.length; i++) {
                String line = lines[i].trim();
                if (!line.isEmpty()) {
                    return line;
                }
            }
            return "无输出（exit=" + exitCode + "）";
        }
    }

    /**
     * 用 /system/bin/sh -c 执行一条命令并等它结束。
     *
     * <p>不看 exitCode 判成败时请注意：am/pm 出错时往往把异常打到 stderr 但退出码仍是 0，
     * 所以调用方还要检查输出内容。</p>
     */
    private static ShellResult execShell(String command) {
        Process process = null;
        Thread watchdog = null;
        try {
            ProcessBuilder builder = new ProcessBuilder("/system/bin/sh", "-c", command);
            builder.redirectErrorStream(true);   // stderr 合并进 stdout，统一读
            process = builder.start();
            watchdog = startWatchdog(process);

            StringBuilder sb = new StringBuilder();
            BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()));
            try {
                String line;
                while ((line = reader.readLine()) != null) {
                    sb.append(line).append('\n');
                }
            } finally {
                try {
                    reader.close();
                } catch (Throwable ignored) {
                    // 关闭失败不影响结果
                }
            }
            int exitCode = process.waitFor();
            return new ShellResult(exitCode, sb.toString());
        } catch (Throwable t) {
            Log.w(TAG, "execShell 失败: " + command, t);
            return new ShellResult(-1, "命令执行异常：" + t);
        } finally {
            if (watchdog != null) {
                watchdog.interrupt();   // 命令已结束，叫醒看门狗线程让它退出
            }
            if (process != null) {
                try {
                    process.destroy();
                } catch (Throwable ignored) {
                    // 进程已退出，destroy 是空操作
                }
            }
        }
    }

    /** 看门狗：SHELL_TIMEOUT_MS 后命令还没结束就强杀，防止读输出流永久阻塞。 */
    private static Thread startWatchdog(final Process process) {
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(SHELL_TIMEOUT_MS);
                Log.w(TAG, "shell 命令超时，强制结束进程");
                process.destroy();
            } catch (InterruptedException ignored) {
                // 命令正常结束时会 interrupt 本线程，直接退出
            }
        }, "apps-shell-watchdog");
        t.setDaemon(true);
        t.start();
        return t;
    }

    /**
     * 包名安全化：Android 包名只允许 [A-Za-z0-9_.]，这里过滤掉其他字符再加单引号，
     * 杜绝命令注入（包名本身来自 PackageManager，理论上可信，但双保险）。
     */
    private static String shellQuote(String packageName) {
        if (packageName == null || packageName.isEmpty()) {
            return "''";
        }
        String safe = packageName.replaceAll("[^A-Za-z0-9_.]", "");
        return "'" + safe + "'";
    }
}
