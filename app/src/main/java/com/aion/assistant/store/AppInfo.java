package com.aion.assistant.store;

import org.json.JSONObject;

/**
 * 应用商店条目的数据模型。
 *
 * 数据全部来自应用内置的 res/raw/apps.json（离线清单），
 * 每条记录对应一个可下载安装的 APK，字段可能为空字符串。
 */
public class AppInfo {

    private final String name;        // 应用名称
    private final String version;     // 版本号（仅展示用）
    private final String category;    // 分类，内置数据里可能为空
    private final String description; // 描述，内置数据里可能为空
    private final String url;         // APK 下载地址（1.0 要求 HTTPS）
    private final String icon;        // 图标地址，内置数据里可能为空
    private final String sha256;      // APK 文件 SHA-256 校验值（64 位十六进制）

    public AppInfo(String name, String version, String category,
                   String description, String url, String icon) {
        this(name, version, category, description, url, icon, "");
    }

    public AppInfo(String name, String version, String category,
                   String description, String url, String icon, String sha256) {
        this.name = name;
        this.version = version;
        this.category = category;
        this.description = description;
        this.url = url;
        this.icon = icon;
        this.sha256 = sha256 == null ? "" : sha256.trim();
    }

    /**
     * 从 org.json 的 JSONObject 解析出一条应用信息。
     * org.json 是 Android 系统内置实现（android.jar 中自带），无需 Gson 等第三方库。
     * 缺失字段统一转为空字符串，避免 UI 出现 null。
     */
    public static AppInfo fromJson(JSONObject json) {
        if (json == null) {
            return null;
        }
        return new AppInfo(
                optString(json, "name"),
                optString(json, "version"),
                optString(json, "category"),
                optString(json, "description"),
                optString(json, "url"),
                optString(json, "icon"),
                optString(json, "sha256")
        );
    }

    /** 安全读取字符串字段：JSON 里是 null 或非字符串时也返回空串。 */
    private static String optString(JSONObject json, String key) {
        String value = json.optString(key, "");
        return value == null ? "" : value;
    }

    public String getName() {
        return name;
    }

    public String getVersion() {
        return version;
    }

    public String getCategory() {
        return category;
    }

    public String getDescription() {
        return description;
    }

    public String getUrl() {
        return url;
    }

    public String getIcon() {
        return icon;
    }

    public String getSha256() {
        return sha256;
    }

    /** 便于日志与调试的展示形式。 */
    @Override
    public String toString() {
        return "AppInfo{name='" + name + "', version='" + version + "', url='" + url + "'}";
    }
}
