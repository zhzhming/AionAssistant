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
 * 调用方要放到后台线程；{@link Result} 里带着读回状态，未知时不可回写布尔开关。</p>
 */
public final class PermController {

    private static final String TAG = "AionPerms";

    /** 关键系统应用被拦下时的统一提示（UI 的置灰 / 点整行 Toast 也引用它，保证文案一致） */
    public static final String BLOCKED_MESSAGE = "关键系统应用已锁定，不能改它的权限";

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
                    "悬浮窗",
                    "能在别的 App 或桌面上面浮一个窗口（小窗、悬浮球、悬浮按钮）。"
                            + "禁止后，该 App 的悬浮窗不会显示。"),
            new OpSpec(PERM_WRITE_SETTINGS,
                    opStr("OPSTR_WRITE_SETTINGS", "android:write_settings"),
                    "修改系统设置",
                    "能自己改系统设置（比如亮度、铃声、自动旋转、屏幕超时）。"
                            + "禁止后，它改系统设置的请求会被系统忽略。"),
            // OPSTR_REQUEST_INSTALL_PACKAGES 在 SDK stub 里是 @hide（API 31 也没有 public 常量），
            // 运行期先反射拿常量，拿不到用 AOSP 里的字面值兜底
            new OpSpec(PERM_REQUEST_INSTALL_PACKAGES,
                    opStr("OPSTR_REQUEST_INSTALL_PACKAGES", "android:request_install_packages"),
                    "安装未知来源应用",
                    "能安装不是从应用商店下载的 APK（比如别人发来的安装包）。"
                            + "禁止后，点安装包会装不上。"),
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

    /**
     * 常见危险权限的「白话解释」（key 同 KNOWN_TITLES 的短名）：这项权限能干嘛 + 禁止后会怎样。
     *
     * <p>给看不懂权限名的用户看：详情页每一行都会显示。没收录的权限走
     * {@link #permissionExplain} 里的通用解释。</p>
     */
    private static final Map<String, String> KNOWN_EXPLAINS = new HashMap<>(64);

    static {
        KNOWN_EXPLAINS.put("CAMERA",
                "能用来拍照、录像、扫一扫。禁止后，App 里的拍照 / 扫一扫会打不开或识别不了。");
        KNOWN_EXPLAINS.put("RECORD_AUDIO",
                "能用麦克风录音、语音识别。禁止后，语音输入、语音唤醒、录音这类功能会失效。");
        KNOWN_EXPLAINS.put("ACCESS_FINE_LOCATION",
                "能拿到你的精确位置（GPS）。禁止后，导航、附近推荐、打卡定位会不准或不能用。");
        KNOWN_EXPLAINS.put("ACCESS_COARSE_LOCATION",
                "能拿到大致位置（按网络/基站估算）。禁止后，只靠粗略位置的天气、本地服务会失效。");
        KNOWN_EXPLAINS.put("ACCESS_BACKGROUND_LOCATION",
                "退到后台、没开着界面时也能定位。禁止后，后台行程记录、到点提醒这类功能会停。");
        KNOWN_EXPLAINS.put("READ_CONTACTS",
                "能读取通讯录里的姓名和电话。禁止后，导入联系人、按联系人显示名称会看不到。");
        KNOWN_EXPLAINS.put("WRITE_CONTACTS",
                "能修改或删除通讯录联系人。禁止后，保存联系人、通讯录同步会失败。");
        KNOWN_EXPLAINS.put("GET_ACCOUNTS",
                "能读取手机上登录过的账号列表。禁止后，账号自动登录、账号同步可能用不了。");
        KNOWN_EXPLAINS.put("READ_CALENDAR",
                "能读取日历里的日程。禁止后，日历提醒、行程查看会看不到内容。");
        KNOWN_EXPLAINS.put("WRITE_CALENDAR",
                "能在日历里新建或修改日程。禁止后，添加日程、行程提醒会失败。");
        KNOWN_EXPLAINS.put("READ_CALL_LOG",
                "能读取通话记录。禁止后，查看或识别历史通话的功能会失败。");
        KNOWN_EXPLAINS.put("WRITE_CALL_LOG",
                "能修改或删除通话记录。禁止后，给号码加备注之类的功能会失败。");
        KNOWN_EXPLAINS.put("PROCESS_OUTGOING_CALLS",
                "能知道你要拨的号码并改写/拦下。禁止后，拨号辅助、号码纠正类功能失效。");
        KNOWN_EXPLAINS.put("READ_PHONE_STATE",
                "能读取手机状态（网络、信号、设备编号等）。禁止后，可能影响通话和联网状态判断。");
        KNOWN_EXPLAINS.put("READ_PHONE_NUMBERS",
                "能读取本机手机号。禁止后，自动填写本机号码会失败。");
        KNOWN_EXPLAINS.put("CALL_PHONE",
                "能直接拨出电话（不经你手动点确认）。禁止后，点一下号码拨号会变成跳转到拨号盘。");
        KNOWN_EXPLAINS.put("ANSWER_PHONE_CALLS",
                "能接听或挂断来电。禁止后，自动接听类功能用不了。");
        KNOWN_EXPLAINS.put("ADD_VOICEMAIL",
                "能往语音信箱里添加留言。禁止后，语音信箱相关功能不能用。");
        KNOWN_EXPLAINS.put("USE_SIP",
                "能用网络电话（SIP）通话。禁止后，SIP 网络通话不能用。");
        KNOWN_EXPLAINS.put("READ_SMS",
                "能读取短信内容。禁止后，验证码自动填写、短信读取类功能会失败。");
        KNOWN_EXPLAINS.put("RECEIVE_SMS",
                "能收到短信。禁止后，短信提醒、验证码识别用不了。");
        KNOWN_EXPLAINS.put("SEND_SMS",
                "能发送短信。禁止后，自动发短信的功能会失败。");
        KNOWN_EXPLAINS.put("RECEIVE_WAP_PUSH",
                "能收到 WAP 推送消息。禁止后，运营商推送类消息收不到。");
        KNOWN_EXPLAINS.put("RECEIVE_MMS",
                "能收到彩信。禁止后，彩信收不到。");
        KNOWN_EXPLAINS.put("READ_EXTERNAL_STORAGE",
                "能读取手机存储里的文件（照片、下载、音乐）。禁止后，选图片、读文件会失败。");
        KNOWN_EXPLAINS.put("WRITE_EXTERNAL_STORAGE",
                "能把文件存进手机存储或修改它。禁止后，下载、保存图片、缓存会失败。");
        KNOWN_EXPLAINS.put("MANAGE_EXTERNAL_STORAGE",
                "能访问存储里的全部文件。禁止后，文件管理类功能会看不到文件。");
        KNOWN_EXPLAINS.put("BODY_SENSORS",
                "能读取心率这类身体传感器数据。禁止后，健康检测类功能用不了。");
        KNOWN_EXPLAINS.put("ACTIVITY_RECOGNITION",
                "能识别走路、跑步等运动状态。禁止后，计步、运动记录会失效。");
        KNOWN_EXPLAINS.put("POST_NOTIFICATIONS",
                "能弹出通知消息。禁止后，这个 App 的消息提醒不会显示。");
        KNOWN_EXPLAINS.put("BLUETOOTH_SCAN",
                "能搜索附近的蓝牙设备。禁止后，搜不到蓝牙设备。");
        KNOWN_EXPLAINS.put("BLUETOOTH_CONNECT",
                "能连接蓝牙设备。禁止后，蓝牙连接会失败。");
        KNOWN_EXPLAINS.put("BLUETOOTH_ADVERTISE",
                "能让附近设备发现本机。禁止后，对外广播类蓝牙功能不可用。");
        KNOWN_EXPLAINS.put("BLUETOOTH",
                "能使用蓝牙。禁止后，蓝牙相关功能不可用。");
        KNOWN_EXPLAINS.put("ACCESS_MEDIA_LOCATION",
                "能读取照片里记录的拍摄地点。禁止后，照片位置信息看不到。");
        KNOWN_EXPLAINS.put("READ_MEDIA_IMAGES",
                "能读取相册里的图片。禁止后，选图片时会看不到相册内容。");
        KNOWN_EXPLAINS.put("READ_MEDIA_VIDEO",
                "能读取相册里的视频。禁止后，选视频时会看不到相册内容。");
        KNOWN_EXPLAINS.put("READ_MEDIA_AUDIO",
                "能读取手机里的音频文件。禁止后，本地音乐扫描会失败。");
        KNOWN_EXPLAINS.put("NEARBY_WIFI_DEVICES",
                "能发现附近的 Wi-Fi 设备。禁止后，Wi-Fi 扫描类功能不可用。");
        KNOWN_EXPLAINS.put("UWB_RANGING",
                "能用超宽带（UWB）测距。禁止后，UWB 相关功能不可用。");
        KNOWN_EXPLAINS.put("ACCEPT_HANDOVER",
                "能把正在进行的通话切到另一台设备继续。禁止后，通话接力不可用。");
    }

    /** 没收录的危险权限用通用解释（前面拼上中文名） */
    private static final String GENERIC_EXPLAIN_SUFFIX =
            " 这是系统标为「危险」的权限：允许后该 App 才能用这项能力；禁止后，它里面用到这项能力的功能会打不开或直接失败。";

    /**
     * 常见 App 的「中文名 + 一句话说明」字典（按包名）。
     *
     * <p>解决「列表里只看到 Clock，不知道它是干什么的」：列表行显示成
     * {@code Clock（时钟）· 车机自带闹钟 / 时钟}。value = [0] 中文名，[1] 是干嘛的。
     * 字典查不到的走 {@link #appExplain} 的前缀兜底 / 系统-用户通用说明。</p>
     */
    private static final Map<String, String[]> KNOWN_APPS = new HashMap<>(256);

    private static void putApp(String packageName, String chineseName, String explain) {
        KNOWN_APPS.put(packageName, new String[]{chineseName, explain});
    }

    static {
        // ---- 安卓系统本体 ----
        putApp("android", "Android 系统", "安卓系统本体（所有 App 的运行基础）");
        putApp("com.android.systemui", "系统界面", "状态栏、导航栏、通知栏和锁屏");
        putApp("com.android.settings", "设置", "车机的系统设置入口");
        putApp("com.android.settings.intelligence", "设置建议", "给设置页提供搜索建议的后台组件");
        putApp("com.android.providers.settings", "系统设置存储", "后台存系统设置项，没有界面");
        putApp("com.android.keyguard", "锁屏", "锁屏界面");
        putApp("com.android.shell", "Shell 工具", "调试用的命令行工具");
        putApp("com.android.webview", "系统 WebView", "给其他 App 显示网页的组件");
        putApp("com.android.defcontainer", "安装服务", "装 App 时解包的后台服务");
        putApp("com.android.certinstaller", "证书安装", "安装安全证书的界面");
        putApp("com.android.networkstack", "网络服务", "管网络连接的后台组件");
        putApp("com.android.location.fused", "融合定位服务", "把 GPS / 网络定位合起来的后台服务");
        putApp("com.android.phone", "电话", "打电话 / 接电话的核心组件");
        putApp("com.android.server.telecom", "通话服务", "通话后台服务");
        putApp("com.android.dialer", "拨号", "拨号盘和通话记录界面");
        putApp("com.android.ons", "网络切换服务", "多 SIM 卡之间的网络切换");
        putApp("com.android.stk", "SIM 卡工具", "运营商 SIM 卡自带的小应用");
        putApp("com.android.emergency", "紧急信息", "紧急呼叫 / 紧急联系人信息");
        putApp("com.android.cellbroadcastreceiver", "小区广播", "接收运营商发的紧急广播 / 提醒");
        putApp("com.android.cellbroadcastservice", "小区广播服务", "小区广播的后台服务");
        putApp("com.android.bluetooth", "蓝牙", "蓝牙连接与传输");
        putApp("com.android.nfc", "NFC", "近场通信（刷卡 / 贴一贴）");
        putApp("com.android.se", "安全元件", "NFC 用的加密芯片服务");
        putApp("com.android.inputmethod.latin", "安卓键盘", "系统自带输入法（打字的键盘）");
        putApp("com.android.inputdevices", "输入设备管理", "管键盘、遥控器这类输入设备");
        // ---- 时钟 / 日历 / 相机 / 联系人 / 存储 ----
        putApp("com.android.deskclock", "时钟", "车机自带闹钟 / 时钟");
        putApp("com.android.calendar", "日历", "看日期、记日程");
        putApp("com.android.providers.calendar", "日历存储", "后台存日历数据，没有界面");
        putApp("com.android.camera2", "相机", "车机自带相机");
        putApp("com.android.camera", "相机", "车机自带相机（旧版）");
        putApp("com.android.gallery3d", "图库", "看照片 / 视频");
        putApp("com.android.gallery", "图库", "看照片 / 视频");
        putApp("com.android.contacts", "联系人", "通讯录（存姓名、电话）");
        putApp("com.android.providers.contacts", "联系人存储", "后台存通讯录数据，没有界面");
        putApp("com.android.providers.telephony", "短信/通话存储", "后台存短信和通话记录，没有界面");
        putApp("com.android.providers.media", "媒体数据存储", "后台存照片 / 音乐索引，没有界面");
        putApp("com.android.providers.userdictionary", "用户词典存储", "输入法记的自造词存这里");
        putApp("com.android.providers.blockednumber", "拦截号码存储", "存黑名单号码");
        putApp("com.android.providers.partnerbookmarks", "书签存储", "浏览器预置书签数据");
        putApp("com.android.providers.applications", "应用索引存储", "给搜索用的应用索引");
        putApp("com.android.providers.downloads", "下载管理", "系统下载服务的后台部分");
        putApp("com.android.providers.downloads.ui", "下载内容", "查看已下载的文件");
        putApp("com.android.documentsui", "文件管理", "选文件 / 看文件的系统界面");
        putApp("com.android.externalstorage", "外部存储", "管理 U 盘 / SD 卡这类外部存储");
        putApp("com.android.mtp", "MTP 传输", "连电脑传文件的协议支持");
        putApp("com.android.storagemanager", "存储管理", "看存储空间都用在哪了");
        putApp("com.android.documentsui.roots", "存储入口", "文件管理里的存储入口");
        // ---- 短信 / 邮件 / 音乐 / 其他自带 ----
        putApp("com.android.mms", "短信", "发短信 / 看短信");
        putApp("com.android.messaging", "短信", "发短信 / 看短信");
        putApp("com.android.mms.service", "彩信服务", "收发彩信的组件");
        putApp("com.android.email", "邮件", "系统自带邮件客户端");
        putApp("com.android.music", "音乐", "系统自带音乐播放器");
        putApp("com.android.musicfx", "音效", "系统音效调节");
        putApp("com.android.musicvis", "音乐可视化", "放音乐时的动态效果");
        putApp("com.android.soundrecorder", "录音机", "录声音");
        putApp("com.android.calculator2", "计算器", "算数用的计算器");
        putApp("com.android.browser", "浏览器", "网页浏览器");
        putApp("com.android.chrome", "Chrome 浏览器", "网页浏览器");
        putApp("com.android.htmlviewer", "HTML 查看器", "查看本地网页文件");
        putApp("com.android.printspooler", "打印服务", "系统打印的后台组件");
        putApp("com.android.wallpaper", "壁纸", "系统壁纸服务");
        putApp("com.android.wallpaperpicker", "壁纸选择", "换壁纸的界面");
        putApp("com.android.wallpapercropper", "壁纸裁剪", "设置壁纸时裁剪图片");
        putApp("com.android.wallpaper.livepicker", "动态壁纸", "选动态壁纸");
        putApp("com.android.dreams.basic", "屏保", "闲置时显示的屏保");
        putApp("com.android.bookmarkprovider", "书签存储", "浏览器书签数据");
        putApp("com.android.vpndialogs", "VPN 确认框", "连 VPN 时弹确认的界面");
        putApp("com.android.captiveportallogin", "公共 Wi-Fi 登录", "连商场 / 酒店 Wi-Fi 时的登录页");
        putApp("com.android.localtransport", "本地备份", "系统备份的本地传输");
        putApp("com.android.sharedstoragebackup", "共享存储备份", "备份共享存储里的数据");
        putApp("com.android.backupconfirm", "备份确认", "恢复备份时弹确认");
        putApp("com.android.managedprovisioning", "设备管理配置", "企业 / 单位统一管理设备时用");
        putApp("com.android.traceur", "系统跟踪", "抓系统运行轨迹的调试工具");
        putApp("com.android.dynsystem", "动态系统更新", "系统分区的在线更新");
        putApp("com.android.development", "开发者工具", "开发调试用的小工具");
        putApp("com.android.egg", "安卓彩蛋", "系统里藏着的彩蛋小游戏");
        putApp("com.android.terminal", "终端", "命令行终端");
        putApp("com.android.vending", "Google Play 商店", "谷歌应用商店");
        putApp("com.android.cts.priv.ctsshim", "CTS 测试组件", "谷歌兼容性测试用的组件");
        putApp("com.android.smoketest", "冒烟测试", "出厂测试用的组件");
        putApp("com.android.launcher3", "桌面", "车机主屏幕（桌面）");
        putApp("com.android.launcher2", "桌面", "车机主屏幕（桌面）");
        putApp("com.android.launcher", "桌面", "车机主屏幕（桌面）");
        // ---- 车机常见第三方 / 原厂应用 ----
        putApp("com.autonavi.amapauto", "高德地图", "车机版高德导航地图");
        putApp("com.baidu.naviauto", "百度地图", "车机版百度导航地图");
        putApp("com.baidu.carlife", "百度 CarLife", "把手机画面投到车机上");
        putApp("com.tencent.qqmusic", "QQ 音乐", "在线音乐播放");
        putApp("com.tencent.qqmusiccar", "QQ 音乐车机版", "车机版在线音乐");
        putApp("com.kugou.android", "酷狗音乐", "在线音乐播放");
        putApp("com.kugou.android.auto", "酷狗音乐车机版", "车机版在线音乐");
        putApp("cn.kuwo.player", "酷我音乐", "在线音乐播放");
        putApp("com.netease.cloudmusic", "网易云音乐", "在线音乐播放");
        putApp("com.ximalaya.ting.android", "喜马拉雅", "听书 / 听电台");
        putApp("com.ximalaya.ting.android.car", "喜马拉雅车机版", "车机版听书 / 电台");
        putApp("com.tencent.mm", "微信", "微信聊天");
        putApp("com.tencent.mobileqq", "QQ", "QQ 聊天");
        putApp("com.ss.android.ugc.aweme", "抖音", "短视频");
        putApp("com.sina.weibo", "微博", "刷微博");
        putApp("com.eg.android.AlipayGphone", "支付宝", "支付宝扫码 / 付款");
        putApp("com.taobao.taobao", "淘宝", "网购");
        putApp("com.jingdong.app.mall", "京东", "网购");
        putApp("com.bilibili.app.in", "哔哩哔哩", "看视频");
        putApp("com.zhihu.android", "知乎", "看问答");
        putApp("com.xiaomi.smarthome", "米家", "控制小米智能家居");
        putApp("com.spotify.music", "Spotify", "在线音乐播放");
        putApp("com.google.android.youtube", "YouTube", "看视频");
        putApp("com.google.android.apps.youtube.music", "YouTube Music", "在线音乐播放");
        putApp("com.google.android.gms", "Google 服务框架", "谷歌账号 / 定位等基础服务");
        putApp("com.google.android.gm", "Gmail", "谷歌邮件");
        putApp("com.google.android.apps.maps", "谷歌地图", "谷歌导航地图");
        putApp("com.google.android.googlequicksearchbox", "Google", "谷歌搜索 / 语音助手");
        putApp("com.iflytek.xiri", "讯飞语音", "语音助手");
        putApp("com.iflytek.autofly", "讯飞车机语音", "车机语音助手");
        putApp("com.rightware.kanzi.androiddatafeeder", "原车桌面", "车机原厂桌面界面（Kanzi）");
        putApp("com.aion.assistant", "AionAssistant 车机助手", "本 App（你现在正在用的这个）");
    }

    /** 字典查不到时按包名前缀给一句大致说明：偶数位 = 前缀，奇数位 = 说明 */
    private static final String[] APP_PREFIXES = {
            "com.android.providers.", "系统数据存储服务（后台存数据，没有界面）",
            "com.android.", "安卓系统自带组件",
            "com.google.", "谷歌系应用 / 服务",
            "com.autonavi.", "高德系车机应用",
            "com.baidu.", "百度系应用",
            "com.tencent.", "腾讯系应用",
            "com.aion.", "埃安车机相关应用",
            "com.hsae.", "车机厂商（华阳）组件",
            "com.desay", "车机厂商（德赛西威）组件",
            "com.iflytek.", "科大讯飞（语音）相关应用",
    };

    /** 应用的中文名（字典里没有就返回 ""，调用方决定怎么显示） */
    public static String appChineseName(String packageName) {
        if (packageName == null) {
            return "";
        }
        String[] v = KNOWN_APPS.get(packageName);
        return v == null ? "" : v[0];
    }

    /**
     * 应用的白话说明：这个 App 是干嘛的。
     * 顺序：内置字典 → 包名前缀兜底 → 系统应用「车机自带应用」/ 用户应用「你自己装的 App」。
     */
    public static String appExplain(String packageName, boolean systemApp) {
        if (packageName != null && !packageName.isEmpty()) {
            String[] v = KNOWN_APPS.get(packageName);
            if (v != null) {
                return v[1];
            }
            for (int i = 0; i + 1 < APP_PREFIXES.length; i += 2) {
                if (packageName.startsWith(APP_PREFIXES[i])) {
                    return APP_PREFIXES[i + 1];
                }
            }
        }
        return systemApp ? "车机自带应用" : "你自己装的 App";
    }

    /** 纯静态工具类，禁止实例化 */
    private PermController() {
    }

    // ------------------------------------------------------------------
    // 数据结构
    // ------------------------------------------------------------------

    /** AppOps 开关定义：清单权限 + op 字符串 + 中文名 + 白话解释（副标题由 op 拼出来） */
    private static final class OpSpec {
        final String manifestPermission;
        final String op;
        final String title;
        /** 白话解释：这项权限能干嘛 + 禁止后会怎样（给看不懂权限名的用户看） */
        final String explain;
        final String detail;

        OpSpec(String manifestPermission, String op, String title, String explain) {
            this.manifestPermission = manifestPermission;
            this.op = op;
            this.title = title;
            this.explain = explain;
            this.detail = "AppOps · " + op;
        }
    }

    /** 仅 ON 表示显式允许；合法的默认模式不是读失败，也不证明已禁止。 */
    public enum State {
        ON(""), OFF(""), DEFAULT("默认"), ERRORED("报错"), FOREGROUND("仅前台"), UNKNOWN("状态未知");

        public final String label;

        State(String label) {
            this.label = label;
        }

        static State runtime(int value) {
            if (value == PackageManager.PERMISSION_GRANTED) return ON;
            if (value == PackageManager.PERMISSION_DENIED) return OFF;
            return UNKNOWN;
        }

        static State op(int mode) {
            switch (mode) {
                case AppOpsManager.MODE_ALLOWED: return ON;
                case AppOpsManager.MODE_IGNORED: return OFF;
                case AppOpsManager.MODE_DEFAULT: return DEFAULT;
                case AppOpsManager.MODE_ERRORED: return ERRORED;
                case AppOpsManager.MODE_FOREGROUND: return FOREGROUND;
                default: return UNKNOWN;
            }
        }

        Boolean allowed() {
            return this == UNKNOWN ? null : Boolean.valueOf(this == ON);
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
        /** 白话解释：这项权限能干嘛 + 禁止后会怎样（详情页每行都显示，给看不懂权限名的用户看） */
        public final String explain;
        /** true = AppOps 开关；false = 运行时危险权限 */
        public final boolean appOp;
        public final State state;

        private PermItem(String permission, String op, String title, String detail,
                         String explain, boolean appOp, State state) {
            this.permission = permission == null ? "" : permission;
            this.op = op == null ? "" : op;
            this.title = title == null ? "" : title;
            this.detail = detail == null ? "" : detail;
            this.explain = explain == null ? "" : explain;
            this.appOp = appOp;
            this.state = state;
        }

        static PermItem runtime(String permission, String title, String explain, State state) {
            return new PermItem(permission, null, title, permission, explain, false, state);
        }

        static PermItem appOp(OpSpec spec, State state) {
            return new PermItem(null, spec.op, spec.title, spec.detail, spec.explain, true, state);
        }

        @Override
        public String toString() {
            return "PermItem{" + (appOp ? "op=" + op : "perm=" + permission)
                    + ", title=" + title + ", state=" + state + "}";
        }
    }

    /** 一个应用的权限快照（列表用；详情页用 {@link #loadAppDetail} 重新读一份实时状态） */
    public static final class AppPerms {
        public final String packageName;
        public final String label;
        public final boolean systemApp;
        /** 是否关键系统应用（禁止改权限） */
        public final boolean critical;
        /** 这个 App 是干嘛的（字典查不到时按 系统 / 用户 给通用说明） */
        public final String explain;
        /** 字典里的中文名；查不到是 "" */
        public final String chineseName;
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
        public final int runtimeUnknown;
        public final int opUnknown;

        AppPerms(String packageName, String label, boolean systemApp, boolean critical,
                 List<PermItem> runtime, List<PermItem> ops) {
            this.packageName = packageName == null ? "" : packageName;
            this.label = label == null ? "" : label;
            this.systemApp = systemApp;
            this.critical = critical;
            this.chineseName = appChineseName(this.packageName);
            this.explain = appExplain(this.packageName, systemApp);
            this.runtime = Collections.unmodifiableList(
                    runtime == null ? new ArrayList<PermItem>() : runtime);
            this.ops = Collections.unmodifiableList(
                    ops == null ? new ArrayList<PermItem>() : ops);

            runtimeTotal = this.runtime.size();
            opTotal = this.ops.size();
            runtimeGranted = count(this.runtime, State.ON);
            opAllowed = count(this.ops, State.ON);
            runtimeUnknown = count(this.runtime, State.UNKNOWN);
            opUnknown = count(this.ops, State.UNKNOWN);
        }

        private static int count(List<PermItem> items, State state) {
            int total = 0;
            for (PermItem item : items) {
                if (item.state == state) total++;
            }
            return total;
        }

        /** 列表 / 标题里用的名字：有中文名就拼成「Clock（时钟）」，没有就用原来的 label */
        public String getDisplayName() {
            return chineseName.isEmpty() ? label : label + "（" + chineseName + "）";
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

        public String runtimeSummary() {
            return "危险权限 " + summary(runtimeTotal, runtimeGranted, runtimeUnknown);
        }

        public String opSummary() {
            return "特殊权限 " + summary(opTotal, opAllowed, opUnknown);
        }

        private static String summary(int total, int allowed, int unknown) {
            return (unknown == 0 ? "" : "未知 " + unknown + " · ") + total + " 项 · 已允许 " + allowed;
        }

        public String summaryText() {
            return runtimeSummary() + (opTotal > 0 ? "　｜　" + opSummary() : "");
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
        /** 写调用未抛错，不表示已生效；ok 还要求读回严格匹配目标。 */
        public final boolean writeSucceeded;
        public final State state;

        private Result(boolean ok, boolean writeSucceeded, String message, State state) {
            this.ok = ok;
            this.writeSucceeded = writeSucceeded;
            this.message = message == null ? "" : message;
            this.state = state;
        }

        public static Result ok(String message, State state) {
            return new Result(true, true, message, state);
        }

        public static Result fail(String message, State state, boolean writeSucceeded) {
            return new Result(false, writeSucceeded, message, state);
        }

        @Override
        public String toString() {
            return (ok ? "成功: " : "失败: ") + message + " (state=" + state + ")";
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
                    final State granted = readRuntimeState(pm, pkg, perm);
                    runtime.add(PermItem.runtime(perm, permissionTitle(pm, perm),
                            permissionExplain(pm, perm), granted));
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
                ops.add(PermItem.appOp(spec, State.op(mode)));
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

    /**
     * 权限的白话解释：这项权限能干嘛 + 禁止后会怎样（详情页每行显示）。
     * 内置表没有的权限给通用解释（用中文名拼一句，保证任何权限都不会「看不懂」）。
     */
    private static String permissionExplain(PackageManager pm, String permission) {
        final String shortName = shortPermissionName(permission);
        String known = KNOWN_EXPLAINS.get(shortName);
        if (known != null) {
            return known;
        }
        return "「" + permissionTitle(pm, permission) + "」" + GENERIC_EXPLAIN_SUFFIX;
    }

    /** 去掉 "android.permission." 前缀后的短名（内置表 key 用这种形式） */
    private static String shortPermissionName(String permission) {
        final String prefix = "android.permission.";
        return permission.startsWith(prefix) ? permission.substring(prefix.length()) : permission;
    }

    /** 权限的中文可读名：先查内置表，再问 PermissionInfo.loadLabel（系统资源带中文），最后兜底短名 */
    private static String permissionTitle(PackageManager pm, String permission) {
        final String shortName = shortPermissionName(permission);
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

    /** 是否已授予；读取失败返回 null。 */
    public static Boolean isRuntimeGranted(Context context, String packageName, String permission) {
        return readRuntimeState(safeAppContext(context).getPackageManager(), packageName, permission).allowed();
    }

    private static State readRuntimeState(PackageManager pm, String packageName, String permission) {
        try {
            return State.runtime(pm.checkPermission(permission, packageName));
        } catch (Throwable t) {
            Log.w(TAG, "checkPermission 失败: " + packageName + " / " + permission, t);
            return State.UNKNOWN;
        }
    }

    /** 是否显式允许；读取失败返回 null。 */
    public static Boolean isOpAllowed(Context context, String packageName, String op) {
        return State.op(getOpMode(context, packageName, op)).allowed();
    }

    /**
     * 读某个应用某条 AppOps 的当前模式。
     *
     * @return AppOpsManager.MODE_* 之一；读失败返回 -1（未知）
     */
    public static int getOpMode(Context context, String packageName, String op) {
        final Context app = safeAppContext(context);
        try {
            final int uid = app.getPackageManager().getApplicationInfo(packageName, 0).uid;
            return readOpMode(app, uid, packageName, op);
        } catch (Throwable t) {
            Log.w(TAG, "getOpMode 失败: " + packageName + " / " + op, t);
            return -1;
        }
    }

    /**
     * AppOps 读：先试 {@code unsafeCheckOpNoThrow(String, int, String)}（AOSP 里 API 19 起就有，
     * 但 SDK 到 Q 才公开 → 走反射；任何模式都原样返回 0/1/2/3，不像 checkOp 会在 MODE_ERRORED 时抛异常），
     * 反射失败再退回公开的 {@link AppOpsManager#checkOpNoThrow(String, int, String)}。
     *
     * @return AppOpsManager.MODE_* 之一；读失败返回 -1（未知）
     */
    /** unsafeCheckOpNoThrow 的方法句柄：只查一次（API 28+ 才有），查不到返回 null，不再重复抛异常 */
    private static volatile boolean sUnsafeOpChecked = false;
    private static volatile Method sUnsafeOpMethod = null;

    private static Method unsafeOpMethod() {
        if (!sUnsafeOpChecked) {
            synchronized (PermController.class) {
                if (!sUnsafeOpChecked) {
                    Method m = null;
                    if (android.os.Build.VERSION.SDK_INT >= 28) {
                        try {
                            m = AppOpsManager.class.getMethod(
                                    "unsafeCheckOpNoThrow", String.class, int.class, String.class);
                        } catch (Throwable ignored) {
                            m = null;
                        }
                    }
                    sUnsafeOpMethod = m;
                    sUnsafeOpChecked = true;
                }
            }
        }
        return sUnsafeOpMethod;
    }

    private static int readOpMode(Context app, int uid, String packageName, String op) {
        AppOpsManager aom;
        try {
            aom = (AppOpsManager) app.getSystemService(Context.APP_OPS_SERVICE);
        } catch (Throwable t) {
            aom = null;
        }
        if (aom == null) {
            return -1; // UNKNOWN, cannot prove a permission was disabled
        }
        // 1) 反射 unsafeCheckOpNoThrow（最忠实的读法：不抛异常、不把 ERRORED 变异常）
        //    API 28 起才有；低版本直接走公开 API，避免每个应用每个权限都抛一次 NoSuchMethodException 刷日志
        try {
            Method m = unsafeOpMethod();
            if (m != null) {
                Object r = m.invoke(aom, op, uid, packageName);
                if (r instanceof Integer) {
                    return ((Integer) r).intValue();
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "unsafeCheckOpNoThrow 反射失败: " + op, t);
        }
        // 2) 公开 API 兜底
        try {
            return aom.checkOpNoThrow(op, uid, packageName);
        } catch (Throwable t) {
            // 权限不足 / 厂商 ROM 改了实现：读不到不等于「未设置」，不要崩
            Log.w(TAG, "读 AppOps 失败: " + op + " / " + packageName, t);
            return -1; // UNKNOWN, cannot prove a permission was disabled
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
        if (AppManager.isCriticalSystemPackage(packageName)
                || com.aion.assistant.core.SafetyPolicy.blocksDestructiveOperation(app, packageName)) {
            Log.w(TAG, "拒绝修改关键系统应用权限: " + packageName);
            return Result.fail(BLOCKED_MESSAGE, readRuntimeState(app.getPackageManager(), packageName, permission), false);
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
        final State after;
        try {
            after = State.runtime(pm.checkPermission(permission, packageName));
        } catch (Throwable t) {
            return Result.fail((err == null ? "" : "写入失败：" + err + "；")
                    + "权限状态读取失败，未确认修改结果：" + describe(t), State.UNKNOWN, err == null);
        }
        if (err == null && after == (grant ? State.ON : State.OFF)) {
            return Result.ok((grant ? "已允许：" : "已禁止：") + title + "（" + packageName + "）", after);
        }
        final String reason = err != null ? err : (after == State.UNKNOWN ? "状态未知" : "读回校验未生效");
        return Result.fail((grant ? "没能允许：" : "没能禁止：") + title + "（" + reason + "）", after, err == null);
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
        if (AppManager.isCriticalSystemPackage(packageName)
                || com.aion.assistant.core.SafetyPolicy.blocksDestructiveOperation(app, packageName)) {
            Log.w(TAG, "拒绝修改关键系统应用 AppOps: " + packageName);
            return Result.fail(BLOCKED_MESSAGE, State.UNKNOWN, false);
        }
        final String name = title == null || title.isEmpty() ? op : title;
        int uid;
        try {
            uid = app.getPackageManager().getApplicationInfo(packageName, 0).uid;
        } catch (Throwable t) {
            return Result.fail("取不到应用 uid：" + describe(t), State.UNKNOWN, false);
        }

        String err = null;
        try {
            AppOpsManager aom = (AppOpsManager) app.getSystemService(Context.APP_OPS_SERVICE);
            if (aom == null) {
                return Result.fail("系统没有 AppOpsManager，无法修改：" + name, State.UNKNOWN, false);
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
        final State now = State.op(mode);
        if (err == null && mode == (allow ? AppOpsManager.MODE_ALLOWED : AppOpsManager.MODE_IGNORED)) {
            return Result.ok((allow ? "已允许：" : "已禁止：") + name + "（" + packageName + "）", now);
        }
        final String reason = err != null ? err : ("读回 mode=" + modeText(mode));
        return Result.fail((allow ? "没能允许：" : "没能禁止：") + name + "（" + reason + "）", now, err == null);
    }

    /**
     * 统一入口：按 PermItem 类型分派到运行时权限或 AppOps 写操作（UI 只调这一个）。
     *
     * @param enable true = 授予 / 允许，false = 撤销 / 禁止
     */
    public static Result setEnabled(Context context, String packageName, PermItem item, boolean enable) {
        if (item == null) {
            return Result.fail("权限项为空", State.UNKNOWN, false);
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
            case AppOpsManager.MODE_FOREGROUND:
                return "仅前台";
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
