package com.aion.assistant.autostart;

import android.app.ActivityManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.util.Log;

import com.aion.assistant.apps.AppManager;

import org.json.JSONObject;

import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 「开机自启管理 + 桌面图标隐藏」核心逻辑（纯静态工具类，不含任何 UI）。
 *
 * <p>两块能力的实现原理完全一样，只是「枚举哪些组件」不同：</p>
 * <ul>
 *   <li><b>开机自启（{@link #KIND_BOOT}）</b>：用
 *       {@code PackageManager.queryBroadcastReceivers(Intent(action), MATCH_DISABLED_COMPONENTS)}
 *       逐个开机类广播 action 问系统，拿到所有带 {@code <intent-filter>} 的 receiver 组件，
 *       按包名分组 → 每个分组一个开关；关闭 = 把该包名下这些 receiver 全部
 *       {@link PackageManager#COMPONENT_ENABLED_STATE_DISABLED}，开机时系统就不会再找它们；</li>
 *   <li><b>桌面图标（{@link #KIND_LAUNCHER}）</b>：用
 *       {@code queryIntentActivities(ACTION_MAIN + CATEGORY_LAUNCHER, MATCH_DISABLED_COMPONENTS)}
 *       枚举桌面入口，按包名分组；隐藏 = 把这些 LAUNCHER activity 置 DISABLED →
 *       桌面（Launcher）查询时会过滤掉，图标就没了；再打开 = 恢复原始 setting（通常是 DEFAULT）。</li>
 * </ul>
 *
 * <p><b>为什么查询要带 MATCH_DISABLED_COMPONENTS（0x200）</b>：默认查询会把「被禁用」的组件过滤掉。
 * 那样一旦我们把某组件禁用，它就从列表里消失了，用户再也点不回来。带上这个 flag 才能
 * 「禁用后仍在列表里，只是开关变成关」。minSdk 24 已提供公开常量，
 * 使用 PackageManager 的符号值以保留 SDK 的查询标志类型信息。</p>
 *
 * <p><b>权限</b>：本 App 是 {@code sharedUserId=android.uid.system} 的 platform 签名系统应用（uid 1000），
 * 持有 manifest 里声明的 {@code CHANGE_COMPONENT_ENABLED_STATE}，可以直接调
 * {@link PackageManager#setComponentEnabledSetting}。万一 API 调用没生效（厂商 ROM 上偶发），
 * 会退回同 uid 执行 {@code pm disable/user} 命令兜底，最后一律「读回校验」确认结果。</p>
 *
 * <p><b>快照 + 一键恢复</b>：每次改动某个组件之前，先把它的「原始 setting」
 * （{@link PackageManager#getComponentEnabledSetting} 的返回值，0=DEFAULT / 1=ENABLED / 2=DISABLED…）
 * 记到 SharedPreferences（JSON，key = ComponentName.flattenToString()）。之后不管开关拨了多少次，
 * 快照里始终保存最初的原始值 →「一键恢复」永远能把这个组件还原到本 App 第一次碰它之前的状态。
 * 恢复成功后对应快照条目会被删除，所以「一键恢复」只影响本 App 改过的组件，不碰别的。</p>
 *
 * <p><b>安全护栏</b>：{@link #isProtectedPackage(Context, String)} 覆盖本 App 自己、
 * {@code android} / {@code com.android.systemui} 以及
 * {@link AppManager#isCriticalSystemPackage(String)}（桌面、设置、电话、输入法…），
 * 这些包在「枚举时」直接不入列表、在「操作时」再拦一道，两道防线避免把车机搞崩。</p>
 *
 * <p>注意：{@link #loadBootGroups} / {@link #loadLauncherGroups} 是耗时操作（要遍历上百个包），
 * 以及所有 {@code setGroupEnabled} / {@link #restoreAll} 也都必须<b>在后台线程调用</b>，
 * 本类不做任何线程切换或 Handler 回调，全部是同步返回结果，由调用方（UI）负责切线程。</p>
 */
public final class AutoStartManager {

    private static final String TAG = "AionAutoStart";

    /** 分组类型：开机自启（BOOT_COMPLETED 等广播接收器） */
    public static final int KIND_BOOT = 0;

    /** 分组类型：桌面图标（ACTION_MAIN + CATEGORY_LAUNCHER 入口） */
    public static final int KIND_LAUNCHER = 1;

    /** 快照 / 配置存放的 SharedPreferences 文件名 */
    private static final String PREFS_NAME = "aion_autostart";

    /** 快照 key：开机接收器组件 */
    private static final String KEY_SNAPSHOT_BOOT = "snapshot_boot";

    /** 快照 key：桌面入口组件 */
    private static final String KEY_SNAPSHOT_LAUNCHER = "snapshot_launcher";

    /**
     * {@code PackageManager.MATCH_DISABLED_COMPONENTS} 的公开 SDK 别名。
     *
     * <p>含义：查询时「不要过滤掉被禁用的组件」。API 24+ 公开常量，数值仍为 0x200。</p>
     */
    private static final int MATCH_DISABLED_COMPONENTS = PackageManager.MATCH_DISABLED_COMPONENTS;

    /**
     * shell 兜底命令（pm disable / pm enable）最长等待毫秒数。
     * 超时就 destroy 进程，避免后台线程被卡死（pm 起 java 进程冷启动偶尔很慢）。
     */
    private static final long SHELL_TIMEOUT_MS = 6000L;

    /** 快照里「没有记录」用 -1 表示（getComponentEnabledSetting 的合法返回值是 0~4） */
    public static final int ORIGINAL_UNKNOWN = -1;

    /**
     * 开机广播类 action 清单：只要 receiver 的 intent-filter 里有其中任意一个，
     * 就认为它是「开机自启」的候选组件。
     *
     * <ul>
     *   <li>{@code ACTION_BOOT_COMPLETED}：标准开机广播（最主要的一个）</li>
     *   <li>{@code ACTION_LOCKED_BOOT_COMPLETED}：直接启动（FBE 设备）阶段的开机广播（API 24+）</li>
     *   <li>{@code ACTION_USER_UNLOCKED}：用户解锁后广播（API 24+，很多国产 ROM 用它代替开机广播）</li>
     *   <li>{@code QUICKBOOT_POWERON}：高通/部分国产 ROM 的「快速开机」广播（两个写法都收录）</li>
     *   <li>{@code ACTION_USER_PRESENT} / {@code ACTION_TIME_CHANGED} /
     *       {@code ACTION_TIMEZONE_CHANGED}：休眠唤醒、解锁、校时后常用的「伪开机」触发，
     *       很多 App 拿它们当自启时机（只禁 BOOT 类会漏）</li>
     *   <li>{@code ACTION_MY_PACKAGE_REPLACED}：自身升级后被拉起的触发</li>
     * </ul>
     */
    private static final String[] BOOT_ACTIONS = {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_USER_UNLOCKED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON",
            Intent.ACTION_USER_PRESENT,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            Intent.ACTION_MY_PACKAGE_REPLACED
    };

    /** 操作被保护策略拦下时的统一提示（UI 侧的置灰提示也引用它，保证文案一致） */
    public static final String BLOCKED_MESSAGE = AppManager.BLOCKED_MESSAGE;

    /** 本 App 自己的包名：无论如何都不允许对自己做组件启停（否则把自己弄残就回不来了） */
    private static final String SELF_PACKAGE = "com.aion.assistant";

    /**
     * 额外保护的包名（{@link AppManager#isCriticalSystemPackage} 之外的补充）。
     * <ul>
     *   <li>{@code android}：framework-res，禁了直接起不来；</li>
     *   <li>{@code com.android.systemui}：状态栏 / 导航栏 / 通知栏，禁了车机变砖（AppManager 名单里也有，这里再写一遍双保险）；</li>
     *   <li>{@code com.aion.assistant}：本 App 自己。</li>
     * </ul>
     */
    private static final Set<String> EXTRA_PROTECTED_PACKAGES = Collections.unmodifiableSet(
            new HashSet<>(java.util.Arrays.asList(
                    "android",
                    "com.android.systemui",
                    SELF_PACKAGE,
                    // v0.5.3：自启禁用会强停整个包（forceStopPackage），车机核心服务必须一并保护，
                    // 否则禁用一次就会把导航/语音/桌面/投屏杀掉，且下次开机也起不来。
                    // 与后台管理 TaskManager 的白名单保持一致。
                    "com.autonavi.amapauto", "com.autonavi.amapautp",
                    "com.desaysv_automotive.svmedia", "com.desay.hicar", "com.desaysv.hicar",
                    "carlifeapp", "carplayapp", "com.baidu.carlife", "com.baidu.carlifevehicle",
                    "com.iflytek.autofly.voicecoreservice", "com.iflytek.autofly", "com.iflytek.xiri",
                    "com.yunpan.appmanage", "com.gj.openfile")));

    /** 车机核心服务的包名前缀：这些包禁止在本模块禁用自启/强停（同上，与后台管理一致）。 */
    private static final String[] PROTECTED_PREFIXES = {
            "com.rightware.kanzi",
            "com.desay",
            "com.autonavi",
            "com.iflytek.autofly",
            "com.yunpan",
            "com.gj.openfile",
            "com.baidu.carlife"
    };

    /** 纯静态工具类，禁止实例化 */
    private AutoStartManager() {
    }

    // ------------------------------------------------------------------
    // 结果 / 数据模型
    // ------------------------------------------------------------------

    /** 一次操作的结果：成功与否 + 可直接丢给 Toast 的提示文本。 */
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

    /**
     * 一个可启停的组件（receiver 或 launcher activity）以及它的状态。
     *
     * <p>全部字段只读，UI 直接拿去显示，不用再回查 PackageManager。</p>
     */
    public static final class Entry {
        /** 组件名（包名 + 类名） */
        public final ComponentName component;
        /** 当前 setting：{@link PackageManager#getComponentEnabledSetting} 的返回值（0 DEFAULT / 1 ENABLED / 2 DISABLED …） */
        public final int setting;
        /** 快照里的「原始 setting」；{@link #ORIGINAL_UNKNOWN} = 本 App 还没碰过这个组件 */
        public final int original;
        /** 综合判定当前是否「真的生效」（组件 setting + manifest 默认值 + 应用本身是否被停用） */
        public final Boolean enabled; // null：无法确认生效状态
        /** manifest 里的 {@code android:enabled} 默认值（DEFAULT 状态时的实际可用性） */
        public final boolean manifestEnabled;

        private Entry(ComponentName component, int setting, int original,
                      Boolean enabled, boolean manifestEnabled) {
            this.component = component;
            this.setting = setting;
            this.original = original;
            this.enabled = enabled;
            this.manifestEnabled = manifestEnabled;
        }

        /** 组件短类名（详情对话框里显示用，去掉包名前缀只留最后一段） */
        public String shortClassName() {
            String full = component.getClassName();
            if (full == null || full.isEmpty()) {
                return "";
            }
            int idx = full.lastIndexOf('.');
            return idx >= 0 && idx < full.length() - 1 ? full.substring(idx + 1) : full;
        }
    }

    /**
     * 一个应用（包）对应的分组：包名 + 应用名 + 它名下所有相关组件。
     *
     * <p>开机自启分组里 {@link #entries} 是该包的 BOOT 类 receiver；桌面图标分组里是它的 LAUNCHER activity。</p>
     */
    public static final class Group {
        /** {@link #KIND_BOOT} 或 {@link #KIND_LAUNCHER} */
        public final int kind;
        /** 包名 */
        public final String packageName;
        /** 应用名（拿不到就退回包名） */
        public final String label;
        /** 是否系统应用（FLAG_SYSTEM / FLAG_UPDATED_SYSTEM_APP） */
        public final boolean systemApp;
        /** 应用本身是否处于启用状态（应用被停用时，组件开着也不会生效） */
        public final Boolean appEnabled; // null：应用状态读取失败
        /** 该包名下的组件列表（已去重） */
        public final List<Entry> entries;

        private Group(int kind, String packageName, String label, boolean systemApp,
                      Boolean appEnabled, List<Entry> entries) {
            this.kind = kind;
            this.packageName = packageName;
            this.label = label;
            this.systemApp = systemApp;
            this.appEnabled = appEnabled;
            this.entries = entries;
        }

        /** 组件总数 */
        public int totalCount() {
            return entries.size();
        }

        /** 分组的应用状态也必须读到，才能确认组件的有效状态。 */
        public int unknownCount() {
            if (appEnabled == null) return totalCount();
            int n = 0;
            for (Entry entry : entries) {
                if (entry.enabled == null) n++;
            }
            return n;
        }

        /** 处于「不生效」状态的组件数 */
        public int disabledCount() {
            if (appEnabled == null) return 0;
            int n = 0;
            for (int i = 0; i < entries.size(); i++) {
                if (Boolean.FALSE.equals(entries.get(i).enabled)) {
                    n++;
                }
            }
            return n;
        }

        /** 处于「生效」状态的组件数 */
        public int enabledCount() {
            return totalCount() - disabledCount() - unknownCount();
        }

        /** 是否全部组件都生效（开关显示为「开」） */
        public boolean allEnabled() {
            return !entries.isEmpty() && unknownCount() == 0 && disabledCount() == 0;
        }

        /** 是否「部分禁用」（既有开着的也有被关掉的） */
        public boolean partialDisabled() {
            int disabled = disabledCount();
            return disabled > 0 && enabledCount() > 0;
        }

        /** 是否被本 App 改动过（有组件的当前 setting 和快照里的原始值不一样） */
        public boolean modified() {
            for (int i = 0; i < entries.size(); i++) {
                Entry e = entries.get(i);
                if (e.original != ORIGINAL_UNKNOWN && e.original != e.setting) {
                    return true;
                }
            }
            return false;
        }
    }

    // ------------------------------------------------------------------
    // 安全护栏
    // ------------------------------------------------------------------

    /**
     * 是否属于「禁止操作」的包：本 App 自己 + framework + SystemUI + {@link AppManager} 的关键系统应用名单。
     *
     * @param packageName 待判断的包名
     * @return true = 保护对象，不允许在本模块里做组件启停
     */
    public static boolean isProtectedPackage(Context context, String packageName) {
        if (packageName == null || packageName.isEmpty()) {
            return true;
        }
        if (EXTRA_PROTECTED_PACKAGES.contains(packageName)) {
            return true;
        }
        for (String prefix : PROTECTED_PREFIXES) {
            if (packageName.startsWith(prefix)) {
                return true;
            }
        }
        // 当前进程的包名（万一以后改了 applicationId 也不会漏掉自己）
        if (context != null && packageName.equals(context.getPackageName())) {
            return true;
        }
        // 系统关键包（桌面 / 设置 / 电话 / 输入法 / 通信provider…）
        return AppManager.isCriticalSystemPackage(packageName)
                || com.aion.assistant.core.SafetyPolicy.blocksDestructiveOperation(context, packageName);
    }

    // ------------------------------------------------------------------
    // 「这个 App 是干什么的」词典
    //
    // 用户反馈（v0.4.0）：「不进去的时候不知道哪一项是干什么的，比如 Clock，他是干什么的」
    // —— 列表里只有英文应用名 + 「开机启动项 ×1」，看不懂。所以这里按包名手写一份
    // 中文名 + 一句白话说明的词典，列表行直接显示；查不到的再用「车机自带应用 / 你自己装的 App」兜底。
    // 纯静态数据，不联网、不依赖任何库、不读系统资源（拿不到应用名时也能解释清楚）。
    // ------------------------------------------------------------------

    /** 词典条目：中文名 + 一句白话说明。 */
    public static final class AppNote {
        /** 中文名，例如 Clock → 「时钟」 */
        public final String zhName;
        /** 一句白话：这个 App 是干什么的 / 为什么要开机自启 */
        public final String note;

        private AppNote(String zhName, String note) {
            this.zhName = zhName;
            this.note = note;
        }
    }

    /** 包名 → 说明（LinkedHashMap 只是为了以后要按顺序展示时方便，查表本身与顺序无关）。 */
    private static final Map<String, AppNote> APP_NOTES = buildAppNotes();

    /**
     * 词典内容：常见 AOSP / 谷歌 / 国产 App（重点覆盖车机上真会出现的那些）。
     * 说明文字尽量一句话讲清「是什么 + 为什么会有开机启动项」。
     */
    private static Map<String, AppNote> buildAppNotes() {
        final Map<String, AppNote> m = new LinkedHashMap<>();

        // ---------- AOSP / 车机自带的常见系统 App ----------
        put(m, "com.android.deskclock", "时钟", "车机自带闹钟/时钟，开机启动是为了让设的闹钟能按时响");
        put(m, "com.android.calendar", "日历", "车机自带日历，开机启动用于日程和到点提醒");
        put(m, "com.android.providers.calendar", "日历存储", "存日历数据的后台服务（没有界面），日历 App 靠它读写日程");
        put(m, "com.android.camera2", "相机", "车机自带相机（倒车/行车记录之类可能也用它）");
        put(m, "com.android.contacts", "联系人", "电话本：存联系人、来电能显示名字都靠它");
        put(m, "com.android.providers.contacts", "联系人存储", "存联系人数据的后台服务（没有界面）");
        put(m, "com.android.providers.telephony", "短信/通话数据库", "存短信和通话记录的后台服务（没有界面）");
        put(m, "com.android.providers.settings", "系统设置存储", "存车机全部系统设置项的后台服务（没有界面）");
        put(m, "com.android.providers.media", "媒体存储", "管理本地图片/音乐/视频索引的后台服务（没有界面）");
        put(m, "com.android.providers.downloads", "下载管理", "系统下载服务，应用商店下载安装包都走它");
        put(m, "com.android.providers.downloads.ui", "下载内容", "系统「下载」列表界面");
        put(m, "com.android.providers.userdictionary", "用户词典", "输入法记住的自定义词");
        put(m, "com.android.providers.blockednumber", "拦截号码", "存黑名单/骚扰拦截号码");
        put(m, "com.android.cellbroadcastreceiver", "小区广播", "接收运营商/政府的应急广播消息（地震、天气预警之类）");
        put(m, "com.android.email", "邮件", "系统自带邮件客户端");
        put(m, "com.android.documentsui", "文件", "系统自带「文件/文档」管理界面");
        put(m, "com.android.bluetooth", "蓝牙", "蓝牙服务，连手机、耳机、车载蓝牙都靠它");
        put(m, "com.android.systemui", "系统界面", "状态栏、导航栏、通知栏（核心组件，本页已禁止修改）");
        put(m, "com.android.settings", "设置", "系统设置（核心组件，本页已禁止修改）");
        put(m, "com.android.phone", "电话", "打电话与来电界面");
        put(m, "com.android.server.telecom", "通话服务", "系统通话服务，打电话的底层支持");
        put(m, "com.android.dialer", "拨号", "电话拨号盘");
        put(m, "com.android.mms", "短信", "系统自带短信");
        put(m, "com.android.messaging", "短信", "系统自带短信");
        put(m, "com.android.music", "音乐", "系统自带音乐播放器");
        put(m, "com.android.gallery3d", "图库", "系统自带相册");
        put(m, "com.android.soundrecorder", "录音机", "系统自带录音");
        put(m, "com.android.calculator2", "计算器", "系统自带计算器");
        put(m, "com.android.quicksearchbox", "搜索", "系统全局搜索");
        put(m, "com.android.fmradio", "收音机", "车机自带 FM 收音机");
        put(m, "com.android.htmlviewer", "HTML 查看器", "查看本地或网页的 HTML 文件");
        put(m, "com.android.webview", "系统 WebView", "网页内核，很多 App 里的内嵌网页靠它显示");
        put(m, "com.google.android.webview", "系统 WebView", "网页内核（Google 版），很多 App 的内嵌网页靠它显示");
        put(m, "com.android.keychain", "证书管理", "管理 Wi-Fi / VPN 等证书");
        put(m, "com.android.certinstaller", "证书安装", "安装证书用");
        put(m, "com.android.sharedstoragebackup", "共享存储备份", "系统备份用（一般不会自己弹出来）");
        put(m, "com.android.stk", "SIM 卡工具", "SIM 卡自带的应用菜单");
        put(m, "com.android.captiveportallogin", "公共 WiFi 登录", "连商场/酒店 WiFi 时弹的登录认证页");
        put(m, "com.android.onetimeinitializer", "一次性初始化", "新系统第一次开机跑一次的初始化，跑完就没事了");
        put(m, "com.android.defcontainer", "安装容器", "安装 App 时用来解包、优化的系统服务");
        put(m, "com.android.externalstorage", "外部存储", "U 盘 / SD 卡的挂载服务");
        put(m, "com.android.mtp", "MTP 传输", "连电脑时当 U 盘拷文件用");
        put(m, "com.android.printspooler", "打印服务", "系统打印");
        put(m, "com.android.wallpapercropper", "壁纸裁剪", "设置壁纸时裁剪图片");
        put(m, "com.android.wallpaperpicker", "壁纸选择", "挑选系统壁纸");
        put(m, "com.android.wallpaper.livepicker", "动态壁纸", "挑选动态壁纸");
        put(m, "com.android.launcher3", "桌面", "车机桌面主界面（核心组件，本页已禁止修改）");
        put(m, "com.android.inputmethod.latin", "输入法", "系统英文输入法（核心组件，本页已禁止修改）");
        put(m, "com.android.shell", "Shell", "系统 adb 调试用的命令行");
        put(m, "com.android.development", "开发工具", "开发者选项里的调试工具");
        put(m, "com.android.managedprovisioning", "企业设备管理", "单位统一管理设备时用");
        put(m, "com.android.dreams.basic", "屏保", "闲置时的屏保");
        put(m, "com.android.pacprocessor", "代理配置", "解析代理自动配置脚本");
        put(m, "com.android.proxyhandler", "代理处理", "系统网络代理");
        put(m, "com.android.vending", "Google Play 商店", "谷歌应用商店");
        put(m, "com.android.chrome", "Chrome", "谷歌浏览器");

        // ---------- 谷歌系 ----------
        put(m, "com.google.android.gms", "Google Play 服务", "谷歌服务框架，很多谷歌系 App 依赖它");
        put(m, "com.google.android.gsf", "Google 服务框架", "谷歌账号、推送的基础服务");
        put(m, "com.google.android.googlequicksearchbox", "Google", "谷歌搜索/语音助手");
        put(m, "com.google.android.gm", "Gmail", "谷歌邮箱");
        put(m, "com.google.android.youtube", "YouTube", "谷歌视频");
        put(m, "com.google.android.apps.maps", "谷歌地图", "谷歌地图导航");
        put(m, "com.google.android.apps.photos", "Google 相册", "谷歌相册");
        put(m, "com.google.android.calendar", "谷歌日历", "谷歌日历");
        put(m, "com.google.android.deskclock", "谷歌时钟", "谷歌时钟/闹钟");
        put(m, "com.google.android.inputmethod.latin", "Gboard", "谷歌输入法");

        // ---------- 国产 / 车机上常见的第三方 App ----------
        put(m, "com.autonavi.amapauto", "高德地图车机版", "车机导航，开机自启是为了随时能直接导航");
        put(m, "com.autonavi.minimap", "高德地图", "高德地图手机版");
        put(m, "com.baidu.BaiduMap", "百度地图", "百度地图导航");
        put(m, "com.baidu.navi", "百度导航", "百度导航");
        put(m, "com.baidu.carlife", "百度 CarLife", "手机连车机（投屏互联）");
        put(m, "com.tencent.map", "腾讯地图", "腾讯地图导航");
        put(m, "com.tencent.mm", "微信", "手机微信，开机自启是为了能及时收到消息");
        put(m, "com.tencent.mobileqq", "QQ", "手机 QQ");
        put(m, "com.tencent.qqmusic", "QQ 音乐", "在线音乐播放");
        put(m, "com.netease.cloudmusic", "网易云音乐", "在线音乐播放");
        put(m, "com.kugou.android", "酷狗音乐", "在线音乐播放");
        put(m, "com.ximalaya.ting.android", "喜马拉雅", "听书 / 播客");
        put(m, "com.ss.android.ugc.aweme", "抖音", "短视频");
        put(m, "com.sina.weibo", "微博", "微博");
        put(m, "com.eg.android.AlipayGphone", "支付宝", "支付宝");
        put(m, "com.taobao.taobao", "淘宝", "淘宝");
        put(m, "com.jingdong.app.mall", "京东", "京东");
        put(m, "com.sdu.didi.psnger", "滴滴出行", "打车");
        put(m, "com.MobileTicket", "铁路 12306", "火车票");
        put(m, "com.tencent.wework", "企业微信", "企业微信");
        put(m, "com.spotify.music", "Spotify", "在线音乐");
        put(m, "com.iflytek.speechcloud", "讯飞语音", "语音识别 / 语音助手");
        put(m, "com.iflytek.inputmethod", "讯飞输入法", "输入法");
        put(m, "com.sohu.inputmethod.sogou", "搜狗输入法", "输入法");
        put(m, "com.baidu.input", "百度输入法", "输入法");
        put(m, "com.estrongs.android.pop", "ES 文件浏览器", "文件管理");
        put(m, "com.baidu.netdisk", "百度网盘", "网盘");

        // ---------- 车机原厂组件（这个项目里实测遇到过的） ----------
        put(m, "com.rightware.kanzi.androiddatafeeder", "原车桌面",
                "车机自带的原厂桌面（Kanzi 界面），开机自启是为了让车机一启动就进桌面");

        return Collections.unmodifiableMap(m);
    }

    /** 往词典里放一条（小工具，省得每行都写 new AppNote(...)）。 */
    private static void put(Map<String, AppNote> map, String pkg, String zhName, String note) {
        map.put(pkg, new AppNote(zhName, note));
    }

    /**
     * 查词典。
     *
     * @return 命中的条目；没命中返回 null（调用方用 {@link #noteFor} 的兜底文案）
     */
    public static AppNote lookupAppNote(String packageName) {
        if (packageName == null || packageName.isEmpty()) {
            return null;
        }
        return APP_NOTES.get(packageName);
    }

    /**
     * 列表行标题：命中词典且原应用名里没有这个中文名时，追加「（中文名）」。
     *
     * <p>例：label=Clock → {@code Clock（时钟）}；label 本来就是「时钟」/「高德地图」→ 不重复追加。</p>
     */
    public static String titleWithZhName(String label, String packageName) {
        final String safeLabel = label == null ? "" : label;
        final AppNote note = lookupAppNote(packageName);
        if (note == null || safeLabel.isEmpty() || safeLabel.contains(note.zhName)) {
            return safeLabel;
        }
        return safeLabel + "（" + note.zhName + "）";
    }

    /**
     * 列表行「这是什么」文案：命中词典 → 词典里的白话说明；
     * 没命中 → 系统应用给「车机自带应用…」，用户应用给「你自己装的 App」。
     */
    public static String noteFor(String packageName, boolean systemApp) {
        final AppNote note = lookupAppNote(packageName);
        if (note != null) {
            return note.note;
        }
        return systemApp
                ? "车机自带应用（系统 App）"
                : "你自己装的 App（第三方应用）";
    }

    // ------------------------------------------------------------------
    // 枚举：开机自启接收器
    // ------------------------------------------------------------------

    /**
     * 扫描全部带「开机类广播」intent-filter 的 receiver，按包名分组。
     *
     * <p>实现：对 {@link #BOOT_ACTIONS} 里每个 action 调
     * {@code queryBroadcastReceivers(Intent(action), MATCH_DISABLED_COMPONENTS)}，
     * 用 {@code ComponentName.flattenToString()} 全局去重（同一个 receiver 常常在
     * 多个 action / 多条 intent-filter 里出现），再按包名聚成 {@link Group}。</p>
     *
     * <p><b>耗时操作，必须在后台线程调用。</b></p>
     */
    public static List<Group> loadBootGroups(Context context) {
        final Context appContext = context.getApplicationContext();
        final PackageManager pm = appContext.getPackageManager();
        final Map<String, Integer> snapshot = readSnapshot(appContext, KIND_BOOT);
        final Map<String, List<Entry>> byPackage = new LinkedHashMap<>();
        final Set<String> seen = new HashSet<>();

        for (int i = 0; i < BOOT_ACTIONS.length; i++) {
            final String action = BOOT_ACTIONS[i];
            List<ResolveInfo> resolved;
            try {
                resolved = pm.queryBroadcastReceivers(new Intent(action), MATCH_DISABLED_COMPONENTS);
            } catch (Throwable t) {
                // 单个 action 查失败不影响其它 action
                Log.w(TAG, "查询 " + action + " 的接收器失败", t);
                continue;
            }
            if (resolved == null) {
                continue;
            }
            for (int j = 0; j < resolved.size(); j++) {
                final ResolveInfo ri = resolved.get(j);
                final ActivityInfo ai = ri == null ? null : ri.activityInfo;
                if (ai == null || ai.packageName == null || ai.name == null) {
                    continue;
                }
                final String pkg = ai.packageName;
                // 护栏 1：本 App 自己 / 关键系统包直接不入列表
                if (isProtectedPackage(appContext, pkg)) {
                    continue;
                }
                final ComponentName cn = new ComponentName(pkg, ai.name);
                final String flat = cn.flattenToString();
                if (!seen.add(flat)) {
                    // 同一个 receiver 匹配了多个 action 或多条 intent-filter → 去重
                    continue;
                }
                List<Entry> bucket = byPackage.get(pkg);
                if (bucket == null) {
                    bucket = new ArrayList<>();
                    byPackage.put(pkg, bucket);
                }
                bucket.add(buildEntry(pm, cn, ai, snapshot));
            }
        }
        return toGroups(appContext, KIND_BOOT, byPackage);
    }

    // ------------------------------------------------------------------
    // 枚举：桌面图标（LAUNCHER 入口）
    // ------------------------------------------------------------------

    /**
     * 扫描带 LAUNCHER 入口的应用，按包名分组。
     *
     * <p>只列<b>第三方应用</b>（系统应用不动，避免把车机桌面 / 系统应用图标藏没了）；
     * 例外：如果某个系统应用的图标<b>已经被本 App 隐藏过</b>（快照里有记录），
     * 也会列出来，否则用户没法把它打开。</p>
     *
     * <p><b>耗时操作，必须在后台线程调用。</b></p>
     */
    public static List<Group> loadLauncherGroups(Context context) {
        final Context appContext = context.getApplicationContext();
        final PackageManager pm = appContext.getPackageManager();
        final Map<String, Integer> snapshot = readSnapshot(appContext, KIND_LAUNCHER);
        final Map<String, List<Entry>> byPackage = new LinkedHashMap<>();
        final Set<String> seen = new HashSet<>();

        final Intent launcherIntent = new Intent(Intent.ACTION_MAIN);
        launcherIntent.addCategory(Intent.CATEGORY_LAUNCHER);

        List<ResolveInfo> resolved = null;
        try {
            // 带 MATCH_DISABLED_COMPONENTS：被隐藏（DISABLED）的入口也要查出来，否则没法恢复
            resolved = pm.queryIntentActivities(launcherIntent, MATCH_DISABLED_COMPONENTS);
        } catch (Throwable t) {
            Log.w(TAG, "查询桌面入口失败", t);
        }
        if (resolved == null) {
            return new ArrayList<>();
        }

        for (int i = 0; i < resolved.size(); i++) {
            final ResolveInfo ri = resolved.get(i);
            final ActivityInfo ai = ri == null ? null : ri.activityInfo;
            if (ai == null || ai.packageName == null || ai.name == null) {
                continue;
            }
            final String pkg = ai.packageName;
            // 护栏 1：本 App 自己 / 关键系统包（含桌面 launcher）一律不入列表
            if (isProtectedPackage(appContext, pkg)) {
                continue;
            }
            final ComponentName cn = new ComponentName(pkg, ai.name);
            final String flat = cn.flattenToString();
            if (!seen.add(flat)) {
                continue;
            }
            // 只处理第三方应用；系统应用除非「已被本 App 隐藏过」，否则不列入（避免误藏系统图标）
            if (isSystemPackage(pm, pkg) && !snapshotContainsPackage(snapshot, pkg)) {
                continue;
            }
            List<Entry> bucket = byPackage.get(pkg);
            if (bucket == null) {
                bucket = new ArrayList<>();
                byPackage.put(pkg, bucket);
            }
            bucket.add(buildEntry(pm, cn, ai, snapshot));
        }
        return toGroups(appContext, KIND_LAUNCHER, byPackage);
    }

    // ------------------------------------------------------------------
    // 组件状态读取
    // ------------------------------------------------------------------

    /** 读组件当前 setting；组件不存在 / 异常时返回 -2（未知），不让异常冒到上层。 */
    private static int readSetting(PackageManager pm, ComponentName cn) {
        try {
            return pm.getComponentEnabledSetting(cn);
        } catch (Throwable t) {
            Log.w(TAG, "读取组件状态失败：" + cn.flattenToString(), t);
            return -2; // UNKNOWN, never a valid target setting
        }
    }

    /**
     * 把一个组件（+ 它的 manifest 默认值 + 所属应用状态）打包成 {@link Entry}。
     *
     * @param ai 该组件的 ActivityInfo（来自 ResolveInfo），拿不到时传 null
     */
    private static Entry buildEntry(PackageManager pm, ComponentName cn, ActivityInfo ai,
                                    Map<String, Integer> snapshot) {
        final int setting = readSetting(pm, cn);
        final Integer original = snapshot.get(cn.flattenToString());
        final boolean manifestEnabled = ai == null || ai.enabled;
        final Boolean appEnabled = readAppEnabledForDisplay(pm, cn.getPackageName());
        final boolean known = appEnabled != null && validSetting(setting)
                && (setting != PackageManager.COMPONENT_ENABLED_STATE_DEFAULT || ai != null);
        // 综合判定：显式 ENABLED 一定生效；DEFAULT 时看 manifest；DISABLED / DISABLED_USER / UNTIL_USED 都不生效。
        // 另外应用本身被停用时，组件开着也不会跑，这里一并算作「不生效」。
        final boolean componentOn = (setting == PackageManager.COMPONENT_ENABLED_STATE_ENABLED)
                || (setting == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT && manifestEnabled);
        return new Entry(cn, setting, original == null ? ORIGINAL_UNKNOWN : original.intValue(),
                known ? Boolean.valueOf(componentOn && appEnabled) : null, manifestEnabled);
    }

    private static boolean validSetting(int setting) {
        return setting >= PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                && setting <= PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED;
    }

    /** 仅供展示；不能沿用写入口 isAppEnabled 的异常兜底策略。 */
    private static Boolean readAppEnabledForDisplay(PackageManager pm, String pkg) {
        try {
            int setting = pm.getApplicationEnabledSetting(pkg);
            if (!validSetting(setting)) return null;
            return setting == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                    || setting == PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 应用本身是否启用（{@code pm disable-user <pkg>} 会把整个应用停用）。 */
    private static boolean isAppEnabled(PackageManager pm, String pkg) {
        try {
            final int setting = pm.getApplicationEnabledSetting(pkg);
            return setting != PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                    && setting != PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
                    && setting != PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED;
        } catch (Throwable t) {
            return true;
        }
    }

    /** 包是否属于系统应用（含系统应用的更新版本）。 */
    private static boolean isSystemPackage(PackageManager pm, String pkg) {
        try {
            final ApplicationInfo ai = pm.getApplicationInfo(pkg, MATCH_DISABLED_COMPONENTS);
            return (ai.flags & (ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 快照里是否有以该包名开头的组件 key（"包名/类名"）。 */
    private static boolean snapshotContainsPackage(Map<String, Integer> snapshot, String pkg) {
        if (snapshot.isEmpty()) {
            return false;
        }
        final String prefix = pkg + "/";
        for (String key : snapshot.keySet()) {
            if (key != null && key.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /** 把「包名 → 组件列表」的表整理成排好序的 Group 列表（带应用名 / 系统应用标记）。 */
    private static List<Group> toGroups(Context context, int kind, Map<String, List<Entry>> byPackage) {
        final PackageManager pm = context.getPackageManager();
        final List<Group> groups = new ArrayList<>(byPackage.size());
        for (Map.Entry<String, List<Entry>> item : byPackage.entrySet()) {
            final String pkg = item.getKey();
            final List<Entry> entries = item.getValue();
            if (pkg == null || entries == null || entries.isEmpty()) {
                continue;
            }
            String label = pkg;
            boolean systemApp = false;
            try {
                final ApplicationInfo ai = pm.getApplicationInfo(pkg, MATCH_DISABLED_COMPONENTS);
                final CharSequence cs = pm.getApplicationLabel(ai);
                if (cs != null && cs.length() > 0) {
                    label = cs.toString();
                }
                systemApp = (ai.flags & (ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0;
            } catch (Throwable t) {
                Log.w(TAG, "读取应用信息失败：" + pkg, t);
            }
            groups.add(new Group(kind, pkg, label, systemApp, readAppEnabledForDisplay(pm, pkg), entries));
        }
        sortGroups(groups);
        return groups;
    }

    /** 排序：用户应用在前、系统应用在后；同组内按应用名（中文按拼音），再按包名兜底。 */
    private static void sortGroups(List<Group> groups) {
        final Collator collator = Collator.getInstance(Locale.CHINA);
        Collections.sort(groups, new Comparator<Group>() {
            @Override
            public int compare(Group a, Group b) {
                if (a.systemApp != b.systemApp) {
                    return a.systemApp ? 1 : -1;
                }
                int r;
                try {
                    r = collator.compare(a.label, b.label);
                } catch (Throwable t) {
                    // Collator 异常时退化成直接比字符串，保证排序不会抛到调用方
                    r = a.label.compareToIgnoreCase(b.label);
                }
                return r != 0 ? r : a.packageName.compareTo(b.packageName);
            }
        });
    }

    // ------------------------------------------------------------------
    // 开 / 关（带快照 + 读回校验）
    // ------------------------------------------------------------------

    /**
     * 打开或关闭一整个分组（该包名下的全部相关组件一起改）。
     *
     * <p>流程：</p>
     * <ol>
     *   <li>护栏：保护包直接拒绝；</li>
     *   <li>快照：本次要改的组件如果还没记录过，就把「改动前」的 setting 记进 SharedPreferences
     *       （已经记录过的保持最初的原始值不动，保证「一键恢复」永远能回到最初）；</li>
     *   <li>逐个 {@code setComponentEnabledSetting(component, target, DONT_KILL_APP)}，
     *       每个都「读回校验」，没生效就退回 {@code pm disable/enable} 再校验一次；</li>
     *   <li>返回 {@link OpResult}（带成功 / 失败数量，可直接 Toast）。</li>
     * </ol>
     *
     * <p><b>耗时操作，必须在后台线程调用。</b></p>
     *
     * @param group   要操作的分组（必须是 {@link #loadBootGroups} / {@link #loadLauncherGroups} 返回的对象）
     * @param enabled true = 开启（解除屏蔽 / 图标恢复显示），false = 关闭（禁止自启 / 隐藏图标）
     */
    public static synchronized OpResult setGroupEnabled(Context context, Group group, boolean enabled) {
        if (group == null) {
            return OpResult.fail("无效的列表项");
        }
        final Context appContext = context.getApplicationContext();
        // 护栏 2：即使 UI 被绕过，这里也再拦一道
        if (isProtectedPackage(appContext, group.packageName)) {
            return OpResult.fail(BLOCKED_MESSAGE + "：" + group.label);
        }
        if (enabled && !isAppEnabled(appContext.getPackageManager(), group.packageName)) {
            return OpResult.fail("应用整体已停用或状态未知，请先在应用管理中启用");
        }
        if (group.entries.isEmpty()) {
            return OpResult.fail("「" + group.label + "」没有可操作的组件");
        }

        final PackageManager pm = appContext.getPackageManager();

        // ---- 1) 记录原始状态快照（只记第一次，之后不变） ----
        final Map<String, Integer> snapshot = readSnapshot(appContext, group.kind);
        boolean snapshotChanged = false;
        for (int i = 0; i < group.entries.size(); i++) {
            final Entry e = group.entries.get(i);
            final String key = e.component.flattenToString();
            if (!snapshot.containsKey(key)) {
                int before = readSetting(pm, e.component);
                if (before < 0) return OpResult.fail("无法读取原始组件状态，未修改");
                snapshot.put(key, Integer.valueOf(before));
                snapshotChanged = true;
            }
        }
        if (snapshotChanged) {
            if (!writeSnapshot(appContext, group.kind, snapshot)) {
                return OpResult.fail("恢复快照保存失败，未修改任何组件");
            }
        }

        // ---- 2) 逐个改 + 读回校验 ----
        int okCount = 0;
        int failCount = 0;
        for (int i = 0; i < group.entries.size(); i++) {
            final Entry e = group.entries.get(i);
            final Integer original = snapshot.get(e.component.flattenToString());
            final int originalSetting = original == null ? ORIGINAL_UNKNOWN : original.intValue();
            final int target = enabled && !e.manifestEnabled
                    ? PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                    : targetSetting(enabled, originalSetting);
            if (applySetting(pm, e.component, target)) {
                okCount++;
            } else {
                failCount++;
                Log.w(TAG, "组件启停未生效：" + e.component.flattenToString()
                        + " target=" + describeSetting(target));
            }
        }

        // ---- 3) 禁止自启时强停该包 ----
        // 只禁接收器拦不住已经在跑的进程（动态注册的接收器/常驻服务照样触发），
        // 车机休眠唤醒又不算真重启；强停后禁用立刻生效，下次开机也不会被拉起。
        boolean forceStopped = false;
        if (group.kind == KIND_BOOT && !enabled && okCount > 0) {
            forceStopped = forceStopPackage(appContext, group.packageName);
        }
        // 重新允许自启时解除强停留下的 stopped 状态，否则开关开了开机也不会被拉起，
        // 用户还得手动打开一次；清不掉时在提示里明说（见下方 extra）。
        boolean stoppedCleared = false;
        if (group.kind == KIND_BOOT && enabled && okCount > 0) {
            stoppedCleared = clearStoppedState(group.packageName);
        }

        // ---- 4) 汇总提示 ----
        final String action = (group.kind == KIND_BOOT)
                ? (enabled ? "已允许开机自启：" : "已禁止开机自启：")
                : (enabled ? "已恢复桌面图标：" : "已隐藏桌面图标：");
        if (failCount == 0) {
            String extra = "";
            if (group.kind == KIND_BOOT) {
                // 文案说人话：不叫「接收器」，叫「开机启动项」（和页面导语保持一致）
                extra = "（" + okCount + " 个自启触发项"
                        + (forceStopped ? "，已强停该应用" : "")
                        + (enabled ? (stoppedCleared
                                ? "，已解除强停状态，下次开机可自动启动"
                                : "，请手动打开一次该应用，下次开机才能自动启动") : "")
                        + "）";
            } else if (okCount > 1) {
                extra = "（" + okCount + " 个桌面图标）";
            }
            return OpResult.ok(action + group.label + extra);
        }
        if (okCount == 0) {
            return OpResult.fail("操作未生效：" + group.label + "（" + failCount + " 个组件全部失败）");
        }
        return OpResult.fail("部分生效：" + group.label + " 成功 " + okCount + " / 失败 " + failCount);
    }

    /**
     * 算出某个组件该写什么 setting 值。
     *
     * <ul>
     *   <li>关闭：一律写 {@link PackageManager#COMPONENT_ENABLED_STATE_DISABLED}；</li>
     *   <li>开启：如果快照里的原始值本来就是 DEFAULT（绝大多数应用的常态：manifest 里 enabled=true），
     *       就写 DEFAULT（「恢复默认」最干净，不留下人为痕迹）；原始值是 DISABLED 之类的才显式写 ENABLED。</li>
     * </ul>
     */
    private static int targetSetting(boolean enabled, int originalSetting) {
        if (!enabled) {
            return PackageManager.COMPONENT_ENABLED_STATE_DISABLED;
        }
        if (originalSetting == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT) {
            return PackageManager.COMPONENT_ENABLED_STATE_DEFAULT;
        }
        return PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
    }

    /**
     * 真正写组件状态 + 读回校验（校验失败时退回 pm 命令兜底）。
     *
     * @return true = 读回的值和目标值一致（写入生效）
     */
    private static boolean applySetting(PackageManager pm, ComponentName cn, int target) {
        // 首选公开 API：本 App 持 CHANGE_COMPONENT_ENABLED_STATE（platform 签名 / uid 1000）
        // DONT_KILL_APP：只改组件状态，不杀进程（杀进程会导致正在用的应用闪退）
        try {
            pm.setComponentEnabledSetting(cn, target, PackageManager.DONT_KILL_APP);
        } catch (Throwable t) {
            Log.w(TAG, "setComponentEnabledSetting 调用失败：" + cn.flattenToString(), t);
        }
        if (readSetting(pm, cn) == target) {
            return true;
        }
        // 兜底：偶尔厂商 ROM 上 API 没落地，用同 uid 的 pm 命令再试一次
        shellSetComponentEnabled(cn, target);
        return readSetting(pm, cn) == target;
    }

    /**
     * 强停一个包（反射隐藏 API {@code ActivityManager.forceStopPackage}，platform 签名 uid1000 可用，
     * 写法同后台管理）。任何异常都吞掉返回 false，不让禁用操作整体失败。
     */
    private static boolean forceStopPackage(Context context, String pkg) {
        try {
            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) {
                return false;
            }
            java.lang.reflect.Method method = am.getClass().getMethod("forceStopPackage", String.class);
            method.setAccessible(true);
            method.invoke(am, pkg);
            Log.i(TAG, "forceStopPackage ok: " + pkg);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "forceStopPackage failed for " + pkg + ": " + t);
            return false;
        }
    }

    /**
     * 解除强停留下的 stopped 状态（反射 IPackageManager.setPackageStoppedState，
     * platform 签名 uid1000 可用）。stopped 的包收不到开机广播，开关恢复了也不会自启，
     * 必须清掉或由用户手动打开一次。失败返回 false，由调用方在文案里明示手动打开。
     */
    private static boolean clearStoppedState(String pkg) {
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            Object binder = sm.getMethod("getService", String.class).invoke(null, "package");
            Class<?> stub = Class.forName("android.content.pm.IPackageManager$Stub");
            Object pm = stub.getMethod("asInterface", android.os.IBinder.class).invoke(null, binder);
            pm.getClass().getMethod("setPackageStoppedState", String.class, boolean.class, int.class)
                    .invoke(pm, pkg, false, 0);
            Log.i(TAG, "clearStoppedState ok: " + pkg);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "clearStoppedState failed for " + pkg + ": " + t);
            return false;
        }
    }

    /**
     * shell 兜底：{@code pm disable <pkg/cls>} / {@code pm enable <pkg/cls>}。
     *
     * <p>用 exitValue 轮询 + 超时强杀的方式等待，避免没有任何超时保护的 waitFor 把后台线程挂死。</p>
     */
    private static void shellSetComponentEnabled(ComponentName cn, int target) {
        final String action;
        switch (target) {
            case PackageManager.COMPONENT_ENABLED_STATE_DEFAULT: action = "default-state"; break;
            case PackageManager.COMPONENT_ENABLED_STATE_ENABLED: action = "enable"; break;
            case PackageManager.COMPONENT_ENABLED_STATE_DISABLED: action = "disable"; break;
            case PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER: action = "disable-user"; break;
            case PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED: action = "disable-until-used"; break;
            default: return; // Never approximate an unknown restore value with ENABLED.
        }
        final String component = cn.flattenToString().replace("'", "'\"'\"'");
        final String cmd = "pm " + action + " --user 0 '" + component + "'";
        Process process = null;
        try {
            process = new ProcessBuilder("/system/bin/sh", "-c", cmd)
                    .redirectErrorStream(true)
                    .start();
            try { process.getOutputStream().close(); } catch (Throwable ignored) { }
            final java.io.InputStream out = process.getInputStream();
            Thread drain = new Thread(() -> {
                byte[] buf = new byte[512];
                try {
                    while (out.read(buf) != -1) { }
                } catch (Throwable ignored) { }
            }, "aion-pm-drain");
            drain.setDaemon(true);
            drain.start();
            final long deadline = System.currentTimeMillis() + SHELL_TIMEOUT_MS;
            boolean finished = false;
            while (System.currentTimeMillis() < deadline) {
                try {
                    process.exitValue();
                    finished = true;
                    break;
                } catch (IllegalThreadStateException stillRunning) {
                    try {
                        Thread.sleep(80L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
            if (!finished) {
                Log.w(TAG, "pm 命令超时：" + cmd);
            }
        } catch (Throwable t) {
            Log.w(TAG, "pm 命令执行失败：" + cmd, t);
        } finally {
            if (process != null) {
                try {
                    process.destroy();
                } catch (Throwable ignored) {
                    // 忽略
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // 一键恢复
    // ------------------------------------------------------------------

    /**
     * 一键恢复：把本 App 改动过的所有组件还原成本 App 第一次碰它们之前的原始 setting。
     *
     * <p>只恢复快照里有的组件（= 只恢复本 App 改过的），不会碰别的。
     * 恢复成功的条目会从快照里删除；失败的保留下来，方便用户再点一次重试；
     * 组件已经不存在的（应用被卸载了）直接丢弃并计入「跳过」。</p>
     *
     * <p><b>耗时操作，必须在后台线程调用。</b></p>
     */
    public static synchronized OpResult restoreAll(Context context) {
        final Context appContext = context.getApplicationContext();
        final PackageManager pm = appContext.getPackageManager();
        int restored = 0;
        int failed = 0;
        int dropped = 0;
        final Set<String> restoredBootPkgs = new HashSet<>();

        for (int kind = KIND_BOOT; kind <= KIND_LAUNCHER; kind++) {
            final Map<String, Integer> snapshot = readSnapshot(appContext, kind);
            if (snapshot.isEmpty()) {
                continue;
            }
            final List<String> handled = new ArrayList<>();
            for (Map.Entry<String, Integer> item : snapshot.entrySet()) {
                final String key = item.getKey();
                final Integer original = item.getValue();
                final ComponentName cn = key == null ? null : ComponentName.unflattenFromString(key);
                if (cn == null || original == null) {
                    handled.add(key);           // 坏的 key，直接丢掉
                    dropped++;
                    continue;
                }
                int presence = componentPresence(pm, cn);
                if (presence < 0) { failed++; continue; } // Query failure preserves recovery evidence.
                if (presence == 0) {
                    handled.add(key); dropped++; continue;
                }
                if (applySetting(pm, cn, original.intValue())) {
                    handled.add(key);
                    restored++;
                    if (kind == KIND_BOOT) {
                        restoredBootPkgs.add(cn.getPackageName());
                    }
                } else {
                    failed++;                   // 保留条目，下次还能重试
                    Log.w(TAG, "恢复失败：" + key + " -> " + describeSetting(original.intValue()));
                }
            }
            if (!handled.isEmpty()) {
                for (int i = 0; i < handled.size(); i++) {
                    snapshot.remove(handled.get(i));
                }
                if (!writeSnapshot(appContext, kind, snapshot)) {
                    return OpResult.fail("原状态已尝试恢复，但快照更新未落盘，请保留记录并重试");
                }
            }
        }

        if (restored == 0 && failed == 0) {
            return OpResult.fail("没有需要恢复的组件（本页尚未做过改动）");
        }
        // 恢复自启的包解除强停 stopped 状态，清不掉的点名提示手动打开一次
        final List<String> needManualOpen = new ArrayList<>();
        for (String pkg : restoredBootPkgs) {
            if (!clearStoppedState(pkg)) {
                needManualOpen.add(pkg);
            }
        }
        final StringBuilder sb = new StringBuilder();
        sb.append("已恢复 ").append(restored).append(" 个组件的原始状态");
        if (!needManualOpen.isEmpty()) {
            sb.append("；以下应用请手动打开一次，下次开机才能自动启动：")
                    .append(android.text.TextUtils.join("、", needManualOpen));
        }
        if (failed > 0) {
            sb.append("，失败 ").append(failed).append(" 个");
        }
        if (dropped > 0) {
            sb.append("（跳过 ").append(dropped).append(" 个已不存在的组件）");
        }
        return failed > 0 || restored == 0 ? OpResult.fail(sb.toString()) : OpResult.ok(sb.toString());
    }

    /** 组件是否还存在（先按 activity 找，再按 receiver 找；带 MATCH_DISABLED_COMPONENTS 才查得到已禁用的）。 */
    private static boolean componentExists(PackageManager pm, ComponentName cn) {
        return componentPresence(pm, cn) != 0;
    }

    /** 1 exists, 0 confirmed missing, -1 unknown. Only confirmed missing may drop a snapshot. */
    private static int componentPresence(PackageManager pm, ComponentName cn) {
        boolean unknown = false;
        try { pm.getActivityInfo(cn, MATCH_DISABLED_COMPONENTS); return 1; }
        catch (PackageManager.NameNotFoundException missing) { }
        catch (Throwable failure) { unknown = true; }
        try { pm.getReceiverInfo(cn, MATCH_DISABLED_COMPONENTS); return 1; }
        catch (PackageManager.NameNotFoundException missing) { }
        catch (Throwable failure) { unknown = true; }
        return unknown ? -1 : 0;
    }

    // ------------------------------------------------------------------
    // 状态统计（给 UI 顶部显示用）
    // ------------------------------------------------------------------

    /** 快照里记录了多少个组件（= 本 App 碰过的组件总数；0 表示「一键恢复」没什么可恢复的）。 */
    public static int getSnapshotCount(Context context) {
        final Context appContext = context.getApplicationContext();
        return readSnapshot(appContext, KIND_BOOT).size()
                + readSnapshot(appContext, KIND_LAUNCHER).size();
    }

    /** 当前「真的被改动」的组件数（快照有记录 且 当前 setting 与原始值不同）。 */
    public static int getModifiedComponentCount(Context context) {
        final Context appContext = context.getApplicationContext();
        final PackageManager pm = appContext.getPackageManager();
        int count = 0;
        for (int kind = KIND_BOOT; kind <= KIND_LAUNCHER; kind++) {
            final Map<String, Integer> snapshot = readSnapshot(appContext, kind);
            for (Map.Entry<String, Integer> item : snapshot.entrySet()) {
                final String key = item.getKey();
                final Integer original = item.getValue();
                if (key == null || original == null) {
                    continue;
                }
                final ComponentName cn = ComponentName.unflattenFromString(key);
                if (cn == null) {
                    continue;
                }
                if (readSetting(pm, cn) != original.intValue()) {
                    count++;
                }
            }
        }
        return count;
    }

    /** 把 setting 数值翻译成中文（详情对话框里显示；括号里顺手解释一下，别说术语）。 */
    public static String describeSetting(int setting) {
        switch (setting) {
            case PackageManager.COMPONENT_ENABLED_STATE_ENABLED:
                return "已启用";
            case PackageManager.COMPONENT_ENABLED_STATE_DISABLED:
                return "已禁用";
            case PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER:
                return "被用户禁用";
            case PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED:
                return "禁用（首次使用前）";
            case PackageManager.COMPONENT_ENABLED_STATE_DEFAULT:
                return "默认（跟 App 自带设置一样）";
            case ORIGINAL_UNKNOWN:
                return "未记录";
            default:
                return "未知(" + setting + ")";
        }
    }

    // ------------------------------------------------------------------
    // 快照读写（SharedPreferences + JSON）
    // ------------------------------------------------------------------

    /** 取 SharedPreferences（统一用 applicationContext，避免持有 Activity 引用）。 */
    private static SharedPreferences prefs(Context appContext) {
        return appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    private static String snapshotKey(int kind) {
        return kind == KIND_BOOT ? KEY_SNAPSHOT_BOOT : KEY_SNAPSHOT_LAUNCHER;
    }

    private static java.io.File snapshotFile(Context appContext, int kind) {
        java.io.File dir = appContext == null ? null : appContext.getFilesDir();
        if (dir == null) return null;
        return new java.io.File(dir, kind == KIND_BOOT
                ? "autostart_snapshot_boot_v1.json"
                : "autostart_snapshot_launcher_v1.json");
    }

    /**
     * 读某个 kind 的原始状态快照：{ "包名/类名" : 原始 setting }。
     * 优先从 AtomicFile 独立 JSON 文件读取；若尚未迁移则自动回读旧 SharedPreferences。
     */
    private static Map<String, Integer> readSnapshot(Context appContext, int kind) {
        final Map<String, Integer> result = new LinkedHashMap<>();
        String raw = null;
        java.io.File file = snapshotFile(appContext, kind);
        if (file != null) {
            android.util.AtomicFile af = new android.util.AtomicFile(file);
            if (af.getBaseFile().exists() || new java.io.File(file.getPath() + ".bak").exists()) {
                try {
                    byte[] data = af.readFully();
                    raw = new String(data, java.nio.charset.StandardCharsets.UTF_8);
                } catch (Throwable t) {
                    Log.w(TAG, "AtomicFile 读取快照失败，尝试回读旧存储", t);
                }
            }
        }
        if (raw == null) {
            raw = prefs(appContext).getString(snapshotKey(kind), "");
        }
        if (raw == null || raw.isEmpty()) {
            return result;
        }
        try {
            final JSONObject json = new JSONObject(raw);
            final Iterator<String> keys = json.keys();
            while (keys.hasNext()) {
                final String key = keys.next();
                result.put(key, Integer.valueOf(json.optInt(key, PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)));
            }
        } catch (Throwable t) {
            Log.w(TAG, "快照解析失败，按空快照处理", t);
            result.clear();
        }
        return result;
    }

    /**
     * 写回快照：优先走 AtomicFile 原子落盘（临时文件 + fsync + rename），断电不半写损坏；
     * 写成功后同步清理旧 SharedPreferences 冗余键；filesDir 不可用时退回 SharedPreferences.commit()。
     */
    private static boolean writeSnapshot(Context appContext, int kind, Map<String, Integer> snapshot) {
        final JSONObject json = new JSONObject();
        try {
            for (Map.Entry<String, Integer> item : snapshot.entrySet()) {
                if (item.getKey() != null && item.getValue() != null) {
                    json.put(item.getKey(), item.getValue().intValue());
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "快照序列化失败", t);
            return false;
        }
        final String payload = json.toString();
        java.io.File file = snapshotFile(appContext, kind);
        if (file != null) {
            android.util.AtomicFile af = new android.util.AtomicFile(file);
            java.io.FileOutputStream fos = null;
            try {
                fos = af.startWrite();
                fos.write(payload.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                fos.flush();
                af.finishWrite(fos);
                fos = null;
                try {
                    prefs(appContext).edit().remove(snapshotKey(kind)).apply();
                } catch (Throwable ignored) { }
                return true;
            } catch (Throwable t) {
                if (fos != null) {
                    af.failWrite(fos);
                }
                Log.w(TAG, "AtomicFile 写入快照失败，退回 SharedPreferences", t);
            }
        }
        return prefs(appContext).edit().putString(snapshotKey(kind), payload).commit();
    }
}
