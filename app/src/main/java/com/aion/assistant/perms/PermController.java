package com.aion.assistant.perms;

import android.app.AppOpsManager;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.PermissionInfo;
import android.os.Process;
import android.os.UserHandle;
import android.util.Log;

import com.aion.assistant.apps.AppManager;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 权限管理核心逻辑（纯静态工具类，不含任何 UI）。
 *
 * <p>运行前提：本 App 是 platform 签名的 {@code sharedUserId=android.uid.system} 系统应用
 * （uid 1000），因此天然持有下列签名/特权权限，不需要运行时申请：</p>
 * <ul>
 *   <li>{@code GRANT_RUNTIME_PERMISSIONS} —— {@link PackageManager#grantRuntimePermission} /
 *       {@link PackageManager#revokeRuntimePermission} 需要；</li>
 *   <li>{@code MANAGE_APP_OPS_MODES} —— {@link AppOpsManager#setMode} 需要；</li>
 *   <li>{@code GET_APP_OPS_STATS}（system uid 自带）—— 读别的包的 AppOps 模式需要。</li>
 * </ul>
 *
 * <p>两类可管理项：</p>
 * <ol>
 *   <li><b>运行时危险权限</b>：{@code PackageInfo.requestedPermissions} 里
 *       {@code protectionLevel} 基础级别为 {@link PermissionInfo#PROTECTION_DANGEROUS} 的那些；
 *       用 grant/revokeRuntimePermission 改，用 {@link PackageManager#checkPermission} 读回校验；</li>
 *   <li><b>AppOps 特殊权限</b>（{@link #OP_SPECS}：悬浮窗 / 修改系统设置 / 安装未知来源）：
 *       它们不是运行时权限（protectionLevel 是 signature / signature|appop 级，普通应用在
 *       安装时就被授予、只能在系统设置里改），所以只能通过
 *       {@link AppOpsManager#setMode} 写、{@link AppOpsManager#unsafeCheckOpNoThrow} 读。</li>
 * </ol>
 *
 * <p><b>安全护栏</b>：{@link AppManager#isCriticalSystemPackage(String)} 名单里的关键系统应用
 * （SystemUI / 系统设置 / 电话 / 桌面 / 输入法 / framework 本体 …）一律禁止改权限 ——
 * UI 层的置灰只是第一道提示，这里每个写入口还会再拦一次。本模块不提供「一键全授权」。</p>
 *
 * <p><b>线程</b>：会做 binder IPC / 读包信息，{@link #loadApps}、{@link #loadAppDetail} 尤其重，
 * 调用方要放到后台线程；{@link Result} 里带着操作后读回校验的真实状态，UI 直接回写开关即可。</p>
 */
public final class PermController {

    private static final String TAG = "AionPerms";

    /** 关键系统应用被拦下时的统一提示（UI 的置灰 / 点整行 Toast 也引用它，保证文案一致） */
    public static final String BLOCKED_MESSAGE = "关键系统应用，已禁止修改权限";

    /** 本模块只管这几类 AppOps 项（都不是运行时权限，只能走 AppOps） */
    private static final String PERM_SYSTEM_ALERT_WINDOW = "android.permission.SYSTEM_ALERT_WINDOW";
    private static final String PERM_WRITE_SETTINGS = "android.permission.WRITE_SETTINGS";
    private static final String PERM_REQUEST_INSTALL_PACKAGES = "android.permission.REQUEST_INSTALL_PACKAGES";

    /**
     * AppOps 开关定义表：清单里声明了 {@code manifestPermission} 的应用才会出现对应开关。
     *
     * <p>三条 op 字符串都是 API 23 起就有的公开常量（编译期内联成字符串）：
     * 悬浮窗 {@code android:system_alert_window} / 修改系统设置 {@code android:write_settings} /
     * 安装未知来源 {@code android:request_install_packages}。</p>
     */
    private static final OpSpec[] OP_SPECS = {
            new OpSpec(PERM_SYSTEM_ALERT_WINDOW,
                    opStr("OPSTR_SYSTEM_ALERT_WINDOW", "android:system_alert_window"),
                    "悬浮窗"),
            new OpSpec(PERM_WRITE_SETTINGS,
                    opStr("OPSTR_WRITE_SETTINGS", "android:write_settings"),
                    "修改系统设置"),
            // OPSTR_REQUEST_INSTALL_PACKAGES 在 SDK stub 里是 @hide（API 31 也没有 public 常量），
            // 运行期先反射拿常量，拿不到用 AOSP 里的字面值兜底
            new OpSpec(PERM_REQUEST_INSTALL_PACKAGES,
                    opStr("OPSTR_REQUEST_INSTALL_PACKAGES", "android:request_install_packages"),
                    "安装未知来源应用"),
    };

    /**
     * 取 AppOps 的 op 字符串常量。
     *
     * <p>优先反射 {@code AppOpsManager.OPSTR_*} 静态字段（AOSP 源码里是 public，只是被 @hide
     * 挡在 SDK 外）；拿不到（改过名的 ROM）就用传入的字面值。只做一次，类加载时算好。</p>
     */
    private static String opStr(String fieldName, String fallback) {
        try {
            java.lang.reflect.Field f = AppOpsManager.class.getField(fieldName);
            Object v = f.get(null);
            if (v instanceof String && !((String) v).isEmpty()) {
                return (String) v;
            }
        } catch (Throwable ignored) {
            // 该字段不在：用字面值
        }
        return fallback;
    }

    /**
     * 常见危险权限的中文可读名（key 是去掉 "android.permission." 前缀后的短名）。
     * 没收录的退回 {@code PermissionInfo.loadLabel(pm)}（系统资源自带中文翻译），再不行用短名。
     */
    private static final Map<String, String> KNOWN_TITLES = new HashMap<>(64);

    static {
        KNOWN_TITLES.put("CAMERA", "相机");
        KNOWN_TITLES.put("RECORD_AUDIO", "麦克风");
        KNOWN_TITLES.put("ACCESS_FINE_LOCATION", "精确位置");
        KNOWN_TITLES.put("ACCESS_COARSE_LOCATION", "大致位置");
        KNOWN_TITLES.put("ACCESS_BACKGROUND_LOCATION", "后台位置");
        KNOWN_TITLES.put("READ_CONTACTS", "读取联系人");
        KNOWN_TITLES.put("WRITE_CONTACTS", "修改联系人");
        KNOWN_TITLES.put("GET_ACCOUNTS", "账户列表");
        KNOWN_TITLES.put("READ_CALENDAR", "读取日历");
        KNOWN_TITLES.put("WRITE_CALENDAR", "修改日历");
        KNOWN_TITLES.put("READ_CALL_LOG", "读取通话记录");
        KNOWN_TITLES.put("WRITE_CALL_LOG", "修改通话记录");
        KNOWN_TITLES.put("PROCESS_OUTGOING_CALLS", "拦截拨出电话");
        KNOWN_TITLES.put("READ_PHONE_STATE", "读取设备状态");
        KNOWN_TITLES.put("READ_PHONE_NUMBERS", "读取本机号码");
        KNOWN_TITLES.put("CALL_PHONE", "拨打电话");
        KNOWN_TITLES.put("ANSWER_PHONE_CALLS", "接听电话");
        KNOWN_TITLES.put("ADD_VOICEMAIL", "添加语音信箱");
        KNOWN_TITLES.put("USE_SIP", "SIP 通话");
        KNOWN_TITLES.put("READ_SMS", "读取短信");
        KNOWN_TITLES.put("RECEIVE_SMS", "接收短信");
        KNOWN_TITLES.put("SEND_SMS", "发送短信");
        KNOWN_TITLES.put("RECEIVE_WAP_PUSH", "接收 WAP 推送");
        KNOWN_TITLES.put("RECEIVE_MMS", "接收彩信");
        KNOWN_TITLES.put("READ_EXTERNAL_STORAGE", "读取存储");
        KNOWN_TITLES.put("WRITE_EXTERNAL_STORAGE", "修改存储");
        KNOWN_TITLES.put("MANAGE_EXTERNAL_STORAGE", "所有文件访问");
        KNOWN_TITLES.put("BODY_SENSORS", "身体传感器");
        KNOWN_TITLES.put("ACTIVITY_RECOGNITION", "活动识别");
        KNOWN_TITLES.put("POST_NOTIFICATIONS", "发送通知");
        KNOWN_TITLES.put("BLUETOOTH_SCAN", "蓝牙扫描");
        KNOWN_TITLES.put("BLUETOOTH_CONNECT", "蓝牙连接");
        KNOWN_TITLES.put("BLUETOOTH_ADVERTISE", "蓝牙广播");
        KNOWN_TITLES.put("BLUETOOTH", "蓝牙");
        KNOWN_TITLES.put("ACCESS_MEDIA_LOCATION", "媒体位置信息");
        KNOWN_TITLES.put("READ_MEDIA_IMAGES", "读取图片");
        KNOWN_TITLES.put("READ_MEDIA_VIDEO", "读取视频");
        KNOWN_TITLES.put("READ_MEDIA_AUDIO", "读取音频");
        KNOWN_TITLES.put("NEARBY_WIFI_DEVICES", "附近 WLAN 设备");
        KNOWN_TITLES.put("UWB_RANGING", "UWB 测距");
        KNOWN_TITLES.put("ACCEPT_HANDOVER", "通话切换");
    }

    /** 纯静态工具类，禁止实例化 */
    private PermController() {
    }

    // ------------------------------------------------------------------
    // 数据结构
    // ------------------------------------------------------------------

    /** AppOps 开关定义：清单权限 + op 字符串 + 中文名（副标题由 op 拼出来） */
    private static final class OpSpec {
        final String manifestPermission;
        final String op;
        final String title;
        final String detail;

        OpSpec(String manifestPermission, String op, String title) {
            this.manifestPermission = manifestPermission;
            this.op = op;
            this.title = title;
            this.detail = "AppOps · " + op;
        }
    }

    /** 权限详情里的一行（运行时权限 或 AppOps 开关）：不可变数据 + 当前状态快照 */
    public static final class PermItem {
        /** 运行时权限名（AppOps 项为 ""） */
        public final String permission;
        /** AppOps op 字符串（运行时权限为 ""） */
        public final String op;
        /** 中文可读名，例如「相机」「悬浮窗」 */
        public final String title;
        /** 副标题：原始权限名 / AppOps 说明 */
        public final String detail;
        /** true = AppOps 开关；false = 运行时危险权限 */
        public final boolean appOp;
        /** 快照：true = 已授予（checkPermission==GRANTED）/ 已允许（AppOps mode==ALLOWED） */
        public final boolean enabled;

        private PermItem(String permission, String op, String title, String detail,
                         boolean appOp, boolean enabled) {
            this.permission = permission == null ? "" : permission;
            this.op = op == null ? "" : op;
            this.title = title == null ? "" : title;
            this.detail = detail == null ? "" : detail;
            this.appOp = appOp;
            this.enabled = enabled;
        }

        static PermItem runtime(String permission, String title, boolean enabled) {
            return new PermItem(permission, null, title, permission, false, enabled);
        }

        static PermItem appOp(OpSpec spec, boolean enabled) {
            return new PermItem(null, spec.op, spec.title, spec.detail, true, enabled);
        }

        @Override
        public String toString() {
            return "PermItem{" + (appOp ? "op=" + op : "perm=" + permission)
                    + ", title=" + title + ", enabled=" + enabled + "}";
        }
    }

    /** 一个应用的权限快照（列表用；详情页用 {@link #loadAppDetail} 重新读一份实时状态） */
    public static final class AppPerms {
        public final String packageName;
        public final String label;
        public final boolean systemApp;
        /** 是否关键系统应用（禁止改权限） */
        public final boolean critical;
        /** 运行时危险权限（按清单声明顺序） */
        public final List<PermItem> runtime;
        /** AppOps 特殊权限开关（按 {@link #OP_SPECS} 顺序） */
        public final List<PermItem> ops;
        /** 运行时权限总数 / 已授予数 */
        public final int runtimeTotal;
        public final int runtimeGranted;
        /** AppOps 项总数 / 已允许数 */
        public final int opTotal;
        public final int opAllowed;

        AppPerms(String packageName, String label, boolean systemApp, boolean critical,
                 List<PermItem> runtime, List<PermItem> ops) {
            this.packageName = packageName == null ? "" : packageName;
            this.label = label == null ? "" : label;
            this.systemApp = systemApp;
            this.critical = critical;
            this.runtime = Collections.unmodifiableList(
                    runtime == null ? new ArrayList<PermItem>() : runtime);
            this.ops = Collections.unmodifiableList(
                    ops == null ? new ArrayList<PermItem>() : ops);

            int rtTotal = 0;
            int rtOn = 0;
            for (int i = 0; i < this.runtime.size(); i++) {
                rtTotal++;
                if (this.runtime.get(i).enabled) {
                    rtOn++;
                }
            }
            int oTotal = 0;
            int oOn = 0;
            for (int i = 0; i < this.ops.size(); i++) {
                oTotal++;
                if (this.ops.get(i).enabled) {
                    oOn++;
                }
            }
            this.runtimeTotal = rtTotal;
            this.runtimeGranted = rtOn;
            this.opTotal = oTotal;
            this.opAllowed = oOn;
        }

        /** 可管理项总数（运行时 + AppOps） */
        public int getTotal() {
            return runtimeTotal + opTotal;
        }

        /** 已授予 / 已允许总数 */
        public int getEnabledTotal() {
            return runtimeGranted + opAllowed;
        }

        /** 是否没有任何可管理项 */
        public boolean isEmpty() {
            return runtimeTotal == 0 && opTotal == 0;
        }

        /** 列表项里显示的一句话摘要 */
        public String summaryText() {
            StringBuilder sb = new StringBuilder();
            sb.append("权限 ").append(runtimeTotal).append(" 项 · 已授予 ").append(runtimeGranted);
            if (opTotal > 0) {
                sb.append("　｜　特殊 ").append(opTotal).append(" 项 · 已允许 ").append(opAllowed);
            }
            return sb.toString();
        }

        @Override
        public String toString() {
            return "AppPerms{" + packageName + ", total=" + getTotal()
                    + ", enabled=" + getEnabledTotal() + ", critical=" + critical + "}";
        }
    }

    /** 一次写操作的结果：成功与否 + 可直接显示的提示 + 操作后读回的真实状态 */
    public static final class Result {
        public final boolean ok;
        public final String message;
        /** 操作后从系统读回的**真实**状态（true = 已授予 / 已允许）；UI 用它回写开关 */
        public final boolean enabled;

        private Result(boolean ok, String message, boolean enabled) {
            this.ok = ok;
            this.message = message == null ? "" : message;
            this.enabled = enabled;
        }

        public static Result ok(String message, boolean enabled) {
            return new Result(true, message, enabled);
        }

        public static Result fail(String message, boolean enabled) {
            return new Result(false, message, enabled);
        }

        @Override
        public String toString() {
            return (ok ? "成功: " : "失败: ") + message + " (enabled=" + enabled + ")";
        }
    }

    // ------------------------------------------------------------------
    // 读取：应用列表 / 单个应用详情
    // ------------------------------------------------------------------

    /** 扫描有权限可管的已安装应用（后台线程调用）：只保留至少有一项运行时危险权限或 AppOps 项的应用 */
    public static List<AppPerms> loadApps(Context context) {
        return loadApps(context, false);
    }

    /**
     * 扫描已安装应用（后台线程调用）。
     *
     * @param includeAll false = 只列出有可管理项（运行时权限 / AppOps 项）的应用，点进去一定有内容；
     *                   true  = 列出全部已安装应用（没有可管理项的也列，详情页显示空提示）
     */
    public static List<AppPerms> loadApps(Context context, boolean includeAll) {
        final Context app = safeAppContext(context);
        final PackageManager pm = app.getPackageManager();
        List<PackageInfo> packages;
        try {
            // GET_PERMISSIONS：顺带把 requestedPermissions 一起读出来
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

        // 权限名 → protectionLevel 基础级别：一次扫描上百个包会反复问同一个权限，缓存住只查一次
        final Map<String, Integer> levelCache = new HashMap<>(128);
        final List<AppPerms> out = new ArrayList<>(packages.size());
        for (int i = 0; i < packages.size(); i++) {
            final PackageInfo info = packages.get(i);
            if (info == null || info.applicationInfo == null || info.packageName == null) {
                continue;
            }
            try {
                AppPerms item = toAppPerms(app, pm, info, levelCache, includeAll);
                if (item != null) {
                    out.add(item);
                }
            } catch (Throwable t) {
                // 单个应用解析失败不影响整张列表
                Log.w(TAG, "解析应用权限失败: " + info.packageName, t);
            }
        }
        sortApps(out);
        return out;
    }

    /**
     * 读单个应用的实时权限快照（后台线程调用）。
     *
     * <p>列表里的快照是扫描那一刻的；进详情 / 改完一项之后用它重新读一遍，
     * 保证开关显示的是系统当前真实状态，而不是我们以为的状态。</p>
     *
     * @return 应用已不存在（刚被卸载）时返回 null
     */
    public static AppPerms loadAppDetail(Context context, String packageName) {
        if (packageName == null || packageName.isEmpty()) {
            return null;
        }
        final Context app = safeAppContext(context);
        final PackageManager pm = app.getPackageManager();
        try {
            PackageInfo info = pm.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS);
            if (info == null || info.applicationInfo == null) {
                return null;
            }
            return toAppPerms(app, pm, info, new HashMap<String, Integer>(32), true);
        } catch (Throwable t) {
            Log.w(TAG, "读应用权限详情失败: " + packageName, t);
            return null;
        }
    }

    /**
     * 把 PackageInfo 映射成 AppPerms。
     *
     * @return includeAll=false 且没有任何可管理项时返回 null（调用方跳过该应用）
     */
    private static AppPerms toAppPerms(Context app, PackageManager pm, PackageInfo info,
                                       Map<String, Integer> levelCache, boolean includeAll) {
        final String pkg = info.packageName;
        final String[] requested = info.requestedPermissions;

        final List<PermItem> runtime = new ArrayList<>();
        final List<PermItem> ops = new ArrayList<>();
        final Set<String> declared = new HashSet<>();

        if (requested != null) {
            for (int i = 0; i < requested.length; i++) {
                final String perm = requested[i];
                if (perm == null || perm.isEmpty()) {
                    continue;
                }
                declared.add(perm);
                // 1) 运行时危险权限：protectionLevel 基础级别 == PROTECTION_DANGEROUS(1)
                if (protectionLevel(pm, perm, levelCache) == PermissionInfo.PROTECTION_DANGEROUS) {
                    final boolean granted = isRuntimeGranted(pm, pkg, perm);
                    runtime.add(PermItem.runtime(perm, permissionTitle(pm, perm), granted));
                }
            }
        }

        // 2) AppOps 项：清单里声明了对应权限才展示开关；状态用 unsafeCheckOpNoThrow 读
        if (!declared.isEmpty()) {
            final int uid = info.applicationInfo.uid;
            for (int k = 0; k < OP_SPECS.length; k++) {
                final OpSpec spec = OP_SPECS[k];
                if (!declared.contains(spec.manifestPermission)) {
                    continue;
                }
                final int mode = readOpMode(app, uid, pkg, spec.op);
                ops.add(PermItem.appOp(spec, mode == AppOpsManager.MODE_ALLOWED));
            }
        }

        if (!includeAll && runtime.isEmpty() && ops.isEmpty()) {
            return null;
        }

        final int flags = info.applicationInfo.flags;
        final boolean systemApp =
                (flags & ApplicationInfo.FLAG_SYSTEM) != 0
                        || (flags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0;

        String label = pkg;
        try {
            CharSequence cs = pm.getApplicationLabel(info.applicationInfo);
            if (cs != null && cs.length() > 0) {
                label = cs.toString();
            }
        } catch (Throwable ignored) {
            // 取不到应用名就用包名兜底
        }

        return new AppPerms(pkg, label, systemApp, AppManager.isCriticalSystemPackage(pkg),
                runtime, ops);
    }

    /**
     * 权限名 → protectionLevel 基础级别（NORMAL=0 / DANGEROUS=1 / SIGNATURE=2 …）。
     * 查不到的权限（声明它的包没装）返回 -1，一律不当危险权限处理。结果进缓存。
     */
    private static int protectionLevel(PackageManager pm, String permission, Map<String, Integer> cache) {
        Integer cached = cache.get(permission);
        if (cached != null) {
            return cached.intValue();
        }
        int level = -1;
        try {
            PermissionInfo pi = pm.getPermissionInfo(permission, 0);
            // 只取基础级别（PROTECTION_MASK_BASE = 0xf），忽略 privileged / appop 等附加标志位
            level = pi.protectionLevel & PermissionInfo.PROTECTION_MASK_BASE;
        } catch (Throwable ignored) {
            // NameNotFoundException：声明该权限的应用没装
        }
        cache.put(permission, Integer.valueOf(level));
        return level;
    }

    /** 权限的中文可读名：先查内置表，再问 PermissionInfo.loadLabel（系统资源带中文），最后兜底短名 */
    private static String permissionTitle(PackageManager pm, String permission) {
        final String prefix = "android.permission.";
        final String shortName = permission.startsWith(prefix)
                ? permission.substring(prefix.length()) : permission;
        String known = KNOWN_TITLES.get(shortName);
        if (known != null) {
            return known;
        }
        try {
            PermissionInfo pi = pm.getPermissionInfo(permission, 0);
            CharSequence cs = pi.loadLabel(pm);
            if (cs != null && cs.length() > 0) {
                return cs.toString();
            }
        } catch (Throwable ignored) {
            // 拿不到 label 就用短名
        }
        return shortName;
    }

    /** 排序：按应用名排（Collator 让中文按拼音排），同名再按包名兜底，保证顺序稳定 */
    private static void sortApps(List<AppPerms> list) {
        final Collator collator = Collator.getInstance(Locale.CHINA);
        Collections.sort(list, (a, b) -> {
            int byName = collator.compare(a.label, b.label);
            if (byName != 0) {
                return byName;
            }
            return a.packageName.compareTo(b.packageName);
        });
    }

    /** 统一拿 applicationContext（避免后台线程持有 Activity 引用泄漏） */
    private static Context safeAppContext(Context context) {
        if (context == null) {
            throw new IllegalArgumentException("context == null");
        }
        Context app = context.getApplicationContext();
        return app == null ? context : app;
    }

    // ------------------------------------------------------------------
    // 读状态：运行时权限 / AppOps
    // ------------------------------------------------------------------

    /** 运行时权限是否已授予（读回校验：PackageManager.checkPermission == GRANTED） */
    public static boolean isRuntimeGranted(Context context, String packageName, String permission) {
        return isRuntimeGranted(safeAppContext(context).getPackageManager(), packageName, permission);
    }

    private static boolean isRuntimeGranted(PackageManager pm, String packageName, String permission) {
        try {
            return pm.checkPermission(permission, packageName) == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            Log.w(TAG, "checkPermission 失败: " + packageName + " / " + permission, t);
            return false;
        }
    }

    /** 某应用的某个 AppOps 开关是否「已允许」（mode == MODE_ALLOWED） */
    public static boolean isOpAllowed(Context context, String packageName, String op) {
        final Context app = safeAppContext(context);
        try {
            final int uid = app.getPackageManager().getApplicationInfo(packageName, 0).uid;
            return readOpMode(app, uid, packageName, op) == AppOpsManager.MODE_ALLOWED;
        } catch (Throwable t) {
            Log.w(TAG, "isOpAllowed 失败: " + packageName + " / " + op, t);
            return false;
        }
    }

    /**
     * 读某个应用某条 AppOps 的当前模式。
     *
     * @return AppOpsManager.MODE_* 之一；读失败返回 MODE_DEFAULT(3)（视为「未显式设置」→ 开关显示关）
     */
    public static int getOpMode(Context context, String packageName, String op) {
        final Context app = safeAppContext(context);
        try {
            final int uid = app.getPackageManager().getApplicationInfo(packageName, 0).uid;
            return readOpMode(app, uid, packageName, op);
        } catch (Throwable t) {
            Log.w(TAG, "getOpMode 失败: " + packageName + " / " + op, t);
            return AppOpsManager.MODE_DEFAULT;
        }
    }

    /**
     * AppOps 读：先试 {@code unsafeCheckOpNoThrow(String, int, String)}（AOSP 里 API 19 起就有，
     * 但 SDK 到 Q 才公开 → 走反射；任何模式都原样返回 0/1/2/3，不像 checkOp 会在 MODE_ERRORED 时抛异常），
     * 反射失败再退回公开的 {@link AppOpsManager#checkOpNoThrow(String, int, String)}。
     *
     * @return AppOpsManager.MODE_* 之一；读失败返回 MODE_DEFAULT(3)
     */
    private static int readOpMode(Context app, int uid, String packageName, String op) {
        AppOpsManager aom;
        try {
            aom = (AppOpsManager) app.getSystemService(Context.APP_OPS_SERVICE);
        } catch (Throwable t) {
            aom = null;
        }
        if (aom == null) {
            return AppOpsManager.MODE_DEFAULT;
        }
        // 1) 反射 unsafeCheckOpNoThrow（最忠实的读法：不抛异常、不把 ERRORED 变异常）
        try {
            Method m = AppOpsManager.class.getMethod(
                    "unsafeCheckOpNoThrow", String.class, int.class, String.class);
            Object r = m.invoke(aom, op, uid, packageName);
            if (r instanceof Integer) {
                return ((Integer) r).intValue();
            }
        } catch (Throwable t) {
            Log.w(TAG, "unsafeCheckOpNoThrow 反射不可用，退回 checkOpNoThrow: " + op, t);
        }
        // 2) 公开 API 兜底
        try {
            return aom.checkOpNoThrow(op, uid, packageName);
        } catch (Throwable t) {
            // 权限不足 / 厂商 ROM 改了实现：读不到就当「未设置」，不要崩
            Log.w(TAG, "读 AppOps 失败: " + op + " / " + packageName, t);
            return AppOpsManager.MODE_DEFAULT;
        }
    }

    // ------------------------------------------------------------------
    // 写 1：运行时危险权限（授予 / 撤销）
    // ------------------------------------------------------------------

    /**
     * 授予或撤销一个运行时危险权限。
     *
     * <p>路径：{@link PackageManager#grantRuntimePermission} /
     * {@link PackageManager#revokeRuntimePermission}（公开 API，API 23+；需要
     * GRANT_RUNTIME_PERMISSIONS 签名权限 —— platform 签名 + uid 1000 自动持有）。
     * 调用完**一律用 checkPermission 读回校验**：系统可能静默拒绝（固定权限 / 老 targetSdk /
     * 清单没声明等），返回的是读回的真实状态，UI 直接按它回写开关、按 ok 弹 Toast。</p>
     *
     * @param grant true = 授予，false = 撤销
     */
    public static Result setRuntimePermission(Context context, String packageName,
                                              String permission, boolean grant) {
        final Context app = safeAppContext(context);
        // 安全护栏：关键系统应用一律拒绝（UI 已置灰，这里再拦一次防绕过）
        if (AppManager.isCriticalSystemPackage(packageName)) {
            Log.w(TAG, "拒绝修改关键系统应用权限: " + packageName);
            return Result.fail(BLOCKED_MESSAGE, isRuntimeGranted(app, packageName, permission));
        }
        final PackageManager pm = app.getPackageManager();
        final String title = permissionTitle(pm, permission);
        final UserHandle user = currentUser();
        String err = null;
        try {
            if (grant) {
                invokeGrantOrRevoke(pm, "grantRuntimePermission", packageName, permission, user);
            } else {
                invokeGrantOrRevoke(pm, "revokeRuntimePermission", packageName, permission, user);
            }
            Log.i(TAG, (grant ? "grantRuntimePermission " : "revokeRuntimePermission ")
                    + "已调用: " + packageName + " / " + permission);
        } catch (Throwable t) {
            // SecurityException（权限不够 / 清单没声明 / 固定权限）、IllegalArgumentException 等
            err = describe(t);
            Log.w(TAG, (grant ? "授予" : "撤销") + "运行时权限异常: "
                    + packageName + " / " + permission, t);
        }

        // 读回校验：不管 API 有没有抛异常，都问系统现在的真实状态
        final boolean after = isRuntimeGranted(pm, packageName, permission);
        if (after == grant) {
            return Result.ok((grant ? "已授予：" : "已撤销：") + title + "（" + packageName + "）", after);
        }
        final String reason = err != null ? err : "读回校验未生效";
        return Result.fail((grant ? "授予失败：" : "撤销失败：") + title + "（" + reason + "）", after);
    }

    // ------------------------------------------------------------------
    // 写 2：AppOps 特殊权限（悬浮窗 / 修改系统设置 / 安装未知来源）
    // ------------------------------------------------------------------

    /**
     * 设置一个 AppOps 开关（允许 / 忽略）。
     *
     * <p>{@link AppOpsManager#setMode} 需要 MANAGE_APP_OPS_MODES 签名权限（system uid 自带）。
     * 写完全部用 {@link #getOpMode} 读回校验。</p>
     *
     * @param op    op 字符串（如 {@code android:system_alert_window}）
     * @param title 中文名，仅用于提示文案
     */
    public static Result setOpMode(Context context, String packageName, String op,
                                   String title, boolean allow) {
        final Context app = safeAppContext(context);
        if (AppManager.isCriticalSystemPackage(packageName)) {
            Log.w(TAG, "拒绝修改关键系统应用 AppOps: " + packageName);
            return Result.fail(BLOCKED_MESSAGE, false);
        }
        final String name = title == null || title.isEmpty() ? op : title;
        int uid;
        try {
            uid = app.getPackageManager().getApplicationInfo(packageName, 0).uid;
        } catch (Throwable t) {
            return Result.fail("取不到应用 uid：" + describe(t), false);
        }

        String err = null;
        try {
            AppOpsManager aom = (AppOpsManager) app.getSystemService(Context.APP_OPS_SERVICE);
            if (aom == null) {
                return Result.fail("系统没有 AppOpsManager，无法修改：" + name, false);
            }
            // AppOpsManager.setMode(String,int,String,int) 在 SDK stub 里是 @hide → 反射调用
            Method setMode = AppOpsManager.class.getMethod("setMode",
                    String.class, int.class, String.class, int.class);
            setMode.invoke(aom, op, Integer.valueOf(uid), packageName,
                    Integer.valueOf(allow ? AppOpsManager.MODE_ALLOWED : AppOpsManager.MODE_IGNORED));
            Log.i(TAG, "setMode " + op + " → " + (allow ? "ALLOWED" : "IGNORED")
                    + " : " + packageName);
        } catch (Throwable t) {
            // SecurityException（缺 MANAGE_APP_OPS_MODES）/ IllegalArgumentException（op 不认识）
            err = describe(t);
            Log.w(TAG, "setMode 异常: " + op + " / " + packageName, t);
        }

        // 读回校验
        final int mode = readOpMode(app, uid, packageName, op);
        final boolean now = mode == AppOpsManager.MODE_ALLOWED;
        if (now == allow) {
            return Result.ok((allow ? "已允许：" : "已禁止：") + name + "（" + packageName + "）", now);
        }
        final String reason = err != null ? err : ("读回 mode=" + modeText(mode));
        return Result.fail((allow ? "允许失败：" : "禁止失败：") + name + "（" + reason + "）", now);
    }

    /**
     * 统一入口：按 PermItem 类型分派到运行时权限或 AppOps 写操作（UI 只调这一个）。
     *
     * @param enable true = 授予 / 允许，false = 撤销 / 禁止
     */
    public static Result setEnabled(Context context, String packageName, PermItem item, boolean enable) {
        if (item == null) {
            return Result.fail("权限项为空", false);
        }
        if (item.appOp) {
            return setOpMode(context, packageName, item.op, item.title, enable);
        }
        return setRuntimePermission(context, packageName, item.permission, enable);
    }

    // ------------------------------------------------------------------
    // 小工具
    // ------------------------------------------------------------------

    /**
     * 反射调用 {@code PackageManager.grantRuntimePermission / revokeRuntimePermission}
     * （两者都是 @hide 的公开抽象方法：AOSP 里是 public，只是没进 SDK stub，compileSdk 31 编不过，
     * 所以只能反射；实际实现在 ApplicationPackageManager 里）。
     *
     * <p>失败的异常（InvocationTargetException 包着的 SecurityException 等）由调用方
     * {@link #describe(Throwable)} 拆包后显示。</p>
     */
    private static void invokeGrantOrRevoke(PackageManager pm, String methodName,
                                            String packageName, String permission,
                                            UserHandle user) throws Exception {
        Method m = PackageManager.class.getMethod(methodName,
                String.class, String.class, UserHandle.class);
        m.invoke(pm, packageName, permission, user);
    }

    /** 当前用户（本 App 以 uid 1000 运行 → user 0）；拿不到就用 Process.myUid() 换算 */
    private static UserHandle currentUser() {
        try {
            return UserHandle.getUserHandleForUid(Process.myUid());
        } catch (Throwable t) {
            // 理论上不会失败；退回 system 用户（uid 0）
            return UserHandle.getUserHandleForUid(0);
        }
    }

    /** AppOps mode 的可读文本（提示文案用） */
    private static String modeText(int mode) {
        switch (mode) {
            case AppOpsManager.MODE_ALLOWED:
                return "允许";
            case AppOpsManager.MODE_IGNORED:
                return "忽略";
            case AppOpsManager.MODE_ERRORED:
                return "报错";
            case AppOpsManager.MODE_DEFAULT:
                return "默认";
            default:
                return "未知(" + mode + ")";
        }
    }

    /** 把异常压成一行短提示（过长截断，Toast 放不下）；反射的 InvocationTargetException 先拆包 */
    private static String describe(Throwable t) {
        if (t == null) {
            return "未知错误";
        }
        // Method.invoke 会把真实异常包成 InvocationTargetException，拆到根因再显示
        while (t instanceof InvocationTargetException && t.getCause() != null) {
            t = t.getCause();
        }
        String msg = t.getMessage();
        String text = t.getClass().getSimpleName() + (msg == null || msg.isEmpty() ? "" : "：" + msg);
        if (text.length() > 120) {
            text = text.substring(0, 120) + "…";
        }
        return text;
    }
}
