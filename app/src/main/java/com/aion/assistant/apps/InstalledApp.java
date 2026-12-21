package com.aion.assistant.apps;

import android.content.pm.PackageManager;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 已安装应用的数据模型（不可变，纯数据 + 展示格式化）。
 *
 * <p>字段全部由 {@link AppManager#loadInstalledApps(android.content.Context)} 在后台线程
 * 用 PackageManager 一次性读好，UI 线程只做取字符串展示，不再触碰 PackageManager，
 * 避免列表滑动时卡顿。</p>
 */
public class InstalledApp {

    /** 包名，例如 com.android.settings */
    private final String packageName;
    /** 应用显示名（PackageManager.getApplicationLabel 的结果） */
    private final String label;
    /** 版本名，例如 1.2.3；个别应用为空 */
    private final String versionName;
    /** 版本号（API 28 起是 long，低版本取 int 的 versionCode） */
    private final long versionCode;
    /** 是否系统应用（预装在 /system /vendor 等分区） */
    private final boolean systemApp;
    /** APK 文件大小（字节），即 File(sourceDir).length() */
    private final long apkSize;
    /** 首次安装时间（毫秒时间戳，PackageInfo.firstInstallTime） */
    private final long firstInstallTime;
    /** 最近更新时间（毫秒时间戳，PackageInfo.lastUpdateTime） */
    private final long lastUpdateTime;
    /** 启用状态，取值 PackageManager.COMPONENT_ENABLED_STATE_* */
    private final int enabledSetting;
    /** APK 所在路径（ApplicationInfo.sourceDir），例如 /data/app/xxx/base.apk */
    private final String sourceDir;
    /** 清单里声明的权限（PackageInfo.requestedPermissions），可能为空数组 */
    private final String[] permissions;

    /**
     * 构造一条已安装应用记录。
     *
     * <p>参数顺序与字段声明顺序一致：包名、应用名、版本名、版本号、是否系统应用、
     * APK 大小、安装时间、更新时间、启用状态、APK 路径、权限列表。</p>
     */
    public InstalledApp(String packageName, String label, String versionName, long versionCode,
                        boolean systemApp, long apkSize, long firstInstallTime, long lastUpdateTime,
                        int enabledSetting, String sourceDir, String[] permissions) {
        this.packageName = packageName == null ? "" : packageName;
        this.label = label == null ? "" : label;
        this.versionName = versionName == null ? "" : versionName;
        this.versionCode = versionCode;
        this.systemApp = systemApp;
        this.apkSize = apkSize;
        this.firstInstallTime = firstInstallTime;
        this.lastUpdateTime = lastUpdateTime;
        this.enabledSetting = enabledSetting;
        this.sourceDir = sourceDir == null ? "" : sourceDir;
        // 统一成非 null 数组，UI 层不用再判空
        this.permissions = permissions == null ? new String[0] : permissions;
    }

    public String getPackageName() {
        return packageName;
    }

    public String getLabel() {
        return label;
    }

    public String getVersionName() {
        return versionName;
    }

    public long getVersionCode() {
        return versionCode;
    }

    public boolean isSystemApp() {
        return systemApp;
    }

    public long getApkSize() {
        return apkSize;
    }

    public long getFirstInstallTime() {
        return firstInstallTime;
    }

    public long getLastUpdateTime() {
        return lastUpdateTime;
    }

    public int getEnabledSetting() {
        return enabledSetting;
    }

    public String getSourceDir() {
        return sourceDir;
    }

    /** 只读使用，调用方不要修改返回的数组内容。 */
    public String[] getPermissions() {
        return permissions;
    }

    /** 权限条数。 */
    public int getPermissionCount() {
        return permissions.length;
    }

    /**
     * 是否已被停用。
     * 取值含义见 PackageManager.COMPONENT_ENABLED_STATE_*：
     * DEFAULT/ENABLED 视为启用；DISABLED / DISABLED_USER / DISABLED_UNTIL_USED 视为停用。
     */
    public boolean isDisabled() {
        return enabledSetting == PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                || enabledSetting == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
                || enabledSetting == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED;
    }

    /** 列表里显示的版本文本：有版本名就带上版本号，没有就只显示版本号。 */
    public String getVersionText() {
        if (versionName.isEmpty()) {
            return "版本号 " + versionCode;
        }
        return versionName + "（" + versionCode + "）";
    }

    /** 应用类型文本，详情对话框用。 */
    public String getTypeText() {
        return systemApp ? "系统应用" : "用户应用";
    }

    /** APK 大小的可读文本，例如 "12.3 MB"；读不到时给"大小未知"。 */
    public String getSizeText() {
        return formatSize(apkSize);
    }

    /** 安装时间的可读文本。 */
    public String getInstallTimeText() {
        return formatTime(firstInstallTime);
    }

    /** 更新时间的可读文本。 */
    public String getUpdateTimeText() {
        return formatTime(lastUpdateTime);
    }

    /**
     * 字节数转可读文本。
     * 用 Locale.US 保证小数点永远是 "."，不受系统语言影响。
     */
    public static String formatSize(long bytes) {
        if (bytes <= 0L) {
            // 部分应用（或权限受限的进程，例如非 system uid 的测试环境）读不到文件长度
            return "大小未知";
        }
        if (bytes < 1024L) {
            return bytes + " B";
        }
        double kb = bytes / 1024.0;
        if (kb < 1024.0) {
            return String.format(Locale.US, "%.1f KB", kb);
        }
        double mb = kb / 1024.0;
        if (mb < 1024.0) {
            return String.format(Locale.US, "%.1f MB", mb);
        }
        return String.format(Locale.US, "%.2f GB", mb / 1024.0);
    }

    /**
     * 毫秒时间戳格式化成 "yyyy-MM-dd HH:mm"。
     * SimpleDateFormat 不是线程安全的，所以每次新建（调用频率很低，无所谓开销）。
     */
    public static String formatTime(long timeMillis) {
        if (timeMillis <= 0L) {
            return "未知";
        }
        return new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
                .format(new Date(timeMillis));
    }

    /** 便于日志排查的 toString。 */
    @Override
    public String toString() {
        return "InstalledApp{pkg='" + packageName + "', label='" + label
                + "', version='" + getVersionText() + "', system=" + systemApp
                + ", size=" + apkSize + ", disabled=" + isDisabled() + "}";
    }
}
