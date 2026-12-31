package com.aion.assistant.fileshare;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * C1 本地 HTTP 文件管理模块：开关 / 权限 / 根目录 / 访问日志的持久化工具类。
 *
 * 独立性：使用单独的 prefs 文件 "fileshare_prefs"（MODE_PRIVATE + applicationContext），
 * 不跟 backkey_prefs、daynight_prefs 等模块混用，删掉本模块不影响别的开关。
 *
 * 默认值（M5 口径）：总开关 false；浏览 true、下载 true；上传/删除/改名均 false（默认只读）。
 * 所有写操作均用 apply() 异步提交，内存立即生效 —— 配合 FileShareService 里每次请求
 * 都重新读 pref（M7：即时生效），用户在界面改权限后不需要重启服务。
 *
 * M2 安全约定：PIN 绝不写进本类（仅存 Service 进程内存），任何 PIN 相关方法都不要加。
 */
public final class FileSharePrefs {

    private static final String TAG = "FileSharePrefs";

    /** SharedPreferences 文件名（独立文件，其它模块不得复用） */
    private static final String PREFS_NAME = "fileshare_prefs";

    private static final String KEY_ENABLED = "fileshare_enabled";
    private static final String KEY_BROWSE = "fileshare_browse";
    private static final String KEY_DOWNLOAD = "fileshare_download";
    private static final String KEY_UPLOAD = "fileshare_upload";
    private static final String KEY_DELETE = "fileshare_delete";
    private static final String KEY_RENAME = "fileshare_rename";
    private static final String KEY_ROOT_PATH = "fileshare_root_path";
    /** 访问日志：一个 JSON 数组字符串，最多保留最近 20 条 */
    private static final String KEY_LOG = "fileshare_log";

    /** 服务总开关默认关闭 */
    public static final boolean DEFAULT_ENABLED = false;
    /** M5：默认允许浏览 */
    public static final boolean DEFAULT_BROWSE = true;
    /** M5：默认允许下载 */
    public static final boolean DEFAULT_DOWNLOAD = true;
    /** M5：默认禁止上传 */
    public static final boolean DEFAULT_UPLOAD = false;
    /** M5：默认禁止删除 */
    public static final boolean DEFAULT_DELETE = false;
    /** M5：默认禁止重命名 */
    public static final boolean DEFAULT_RENAME = false;
    /** 默认共享根目录 */
    public static final String DEFAULT_ROOT_PATH = "/sdcard/Download/aion_share";
    /** 日志最多保留条数 */
    public static final int MAX_LOG_ENTRIES = 20;

    private FileSharePrefs() {
        // 工具类，禁止实例化
    }

    private static SharedPreferences getPrefs(Context context) {
        return context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    // ---- 总开关（M7：写 pref 即生效，服务启停由 FileShareService 负责） ----

    public static boolean isEnabled(Context context) {
        if (context == null) {
            return DEFAULT_ENABLED;
        }
        return getPrefs(context).getBoolean(KEY_ENABLED, DEFAULT_ENABLED);
    }

    public static void setEnabled(Context context, boolean enabled) {
        if (context == null) {
            return;
        }
        getPrefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply();
        Log.i(TAG, "setEnabled: " + enabled);
    }

    // ---- 五项权限开关（M5 口径：默认只读） ----

    public static boolean isBrowse(Context context) {
        return context == null || getPrefs(context).getBoolean(KEY_BROWSE, DEFAULT_BROWSE);
    }

    public static void setBrowse(Context context, boolean value) {
        if (context != null) {
            getPrefs(context).edit().putBoolean(KEY_BROWSE, value).apply();
        }
    }

    public static boolean isDownload(Context context) {
        return context == null || getPrefs(context).getBoolean(KEY_DOWNLOAD, DEFAULT_DOWNLOAD);
    }

    public static void setDownload(Context context, boolean value) {
        if (context != null) {
            getPrefs(context).edit().putBoolean(KEY_DOWNLOAD, value).apply();
        }
    }

    public static boolean isUpload(Context context) {
        if (context != null) {
            return getPrefs(context).getBoolean(KEY_UPLOAD, DEFAULT_UPLOAD);
        }
        return DEFAULT_UPLOAD;
    }

    public static void setUpload(Context context, boolean value) {
        if (context != null) {
            getPrefs(context).edit().putBoolean(KEY_UPLOAD, value).apply();
        }
    }

    public static boolean isDelete(Context context) {
        if (context != null) {
            return getPrefs(context).getBoolean(KEY_DELETE, DEFAULT_DELETE);
        }
        return DEFAULT_DELETE;
    }

    public static void setDelete(Context context, boolean value) {
        if (context != null) {
            getPrefs(context).edit().putBoolean(KEY_DELETE, value).apply();
        }
    }

    public static boolean isRename(Context context) {
        if (context != null) {
            return getPrefs(context).getBoolean(KEY_RENAME, DEFAULT_RENAME);
        }
        return DEFAULT_RENAME;
    }

    public static void setRename(Context context, boolean value) {
        if (context != null) {
            getPrefs(context).edit().putBoolean(KEY_RENAME, value).apply();
        }
    }

    // ---- 共享根目录 ----

    public static String getRootPath(Context context) {
        if (context == null) {
            return DEFAULT_ROOT_PATH;
        }
        String path = getPrefs(context).getString(KEY_ROOT_PATH, DEFAULT_ROOT_PATH);
        return (path == null || path.length() == 0) ? DEFAULT_ROOT_PATH : path;
    }

    public static void setRootPath(Context context, String path) {
        if (context != null && path != null) {
            getPrefs(context).edit().putString(KEY_ROOT_PATH, path).apply();
        }
    }

    private static final String KEY_LAN_NOTICE_ACK = "lan_notice_ack_v1";
    private static final Object LOG_LOCK = new Object();

    public static boolean isLanNoticeAcked(Context context) {
        return context != null && getPrefs(context).getBoolean(KEY_LAN_NOTICE_ACK, false);
    }

    public static void setLanNoticeAcked(Context context) {
        if (context != null) {
            getPrefs(context).edit().putBoolean(KEY_LAN_NOTICE_ACK, true).apply();
        }
    }

    // ---- 访问日志：JSON 数组字符串，最近 20 条（新的排在最后面） ----

    /** 读取当前日志，无日志时返回空数组 */
    public static JSONArray getLog(Context context) {
        if (context == null) {
            return new JSONArray();
        }
        synchronized (LOG_LOCK) {
            String raw = getPrefs(context).getString(KEY_LOG, null);
            if (raw == null || raw.length() == 0) {
                return new JSONArray();
            }
            try {
                JSONArray array = new JSONArray(raw);
                return trim(array);
            } catch (JSONException e) {
                Log.w(TAG, "corrupted log, reset: " + e);
                return new JSONArray();
            }
        }
    }

    /**
     * 追加一条带 HH:mm:ss 时间戳的访问日志，保留最近 {@link #MAX_LOG_ENTRIES} 条。
     */
    public static void appendLog(Context context, String line) {
        if (context == null || line == null) {
            return;
        }
        synchronized (LOG_LOCK) {
            String stamp = new SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(new Date());
            JSONArray array = getLog(context);
            array.put(stamp + " " + line);
            SharedPreferences.Editor editor = getPrefs(context).edit();
            editor.putString(KEY_LOG, trim(array).toString()).apply();
        }
    }

    /** 清空访问日志 */
    public static void clearLog(Context context) {
        if (context != null) {
            synchronized (LOG_LOCK) {
                getPrefs(context).edit().remove(KEY_LOG).apply();
            }
        }
    }

    /** 只保留最后 MAX_LOG_ENTRIES 条（新的追加在数组尾，取尾部即最新）；JSONArray 没有 remove，重建一个数组。修6 */
    private static JSONArray trim(JSONArray src) {
        JSONArray result = new JSONArray();
        int count = src.length();
        int start = Math.max(0, count - MAX_LOG_ENTRIES);
        for (int i = start; i < count; i++) {
            try {
                result.put(src.get(i));
            } catch (JSONException ignored) {
                // JSONArray.put(Object) 不会抛，这里只是满足受检异常签名
            }
        }
        return result;
    }
}
