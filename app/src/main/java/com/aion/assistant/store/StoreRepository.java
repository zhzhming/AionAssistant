package com.aion.assistant.store;

import android.content.Context;

import com.aion.assistant.R;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 本地应用商店的数据仓库（单例）。
 *
 * 设计要点：
 * 1. 应用清单完全内置在 res/raw/apps.json（当前留空，保留入口），不依赖任何服务端接口；
 * 2. 使用 Android 自带的 org.json 解析，不引入 Gson 等第三方依赖；
 * 3. loadApps 只在首次调用时读取资源并解析，之后返回缓存，避免重复 IO；
 * 4. 用 Application Context，防止单例持有 Activity 造成内存泄漏。
 */
public class StoreRepository {

    private static volatile StoreRepository sInstance;

    private final Context mContext;              // 始终保存 applicationContext
    private volatile List<AppInfo> mCachedApps;  // 解析结果缓存

    private StoreRepository(Context context) {
        mContext = context.getApplicationContext();
    }

    /** 获取全局单例。 */
    public static StoreRepository getInstance(Context context) {
        if (sInstance == null) {
            synchronized (StoreRepository.class) {
                if (sInstance == null) {
                    sInstance = new StoreRepository(context);
                }
            }
        }
        return sInstance;
    }

    /**
     * 从内置资源加载应用列表。
     *
     * 流程：getResources().openRawResource(R.raw.apps) → 字节流转 String →
     * JSONObject("apps") → JSONArray → 逐条 AppInfo.fromJson。
     * 出错时返回空列表而不是抛异常，保证 UI 不会因资源损坏而崩溃。
     */
    public List<AppInfo> loadApps(Context context) {
        List<AppInfo> cached = mCachedApps;
        if (cached != null) {
            return cached;
        }
        synchronized (this) {
            if (mCachedApps != null) {
                return mCachedApps;
            }
            List<AppInfo> apps = parseApps(readRawResource());
            mCachedApps = apps;
            return apps;
        }
    }

    /** 读取 res/raw/apps.json 的全部字节并转成 UTF-8 字符串。 */
    private String readRawResource() {
        InputStream is = null;
        try {
            // R.raw.apps 由 AGP 在编译时生成；验证时 android.jar 里没有 R 类，见验证说明。
            is = mContext.getResources().openRawResource(R.raw.apps);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int len;
            while ((len = is.read(buffer)) != -1) {
                bos.write(buffer, 0, len);
            }
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException e) {
            // 资源缺失或读取失败时降级为空列表
            return "";
        } finally {
            if (is != null) {
                try {
                    is.close();
                } catch (IOException ignored) {
                    // 关闭失败无需处理
                }
            }
        }
    }

    /** 解析 JSON 文本；任何格式错误都降级为空列表。 */
    private List<AppInfo> parseApps(String json) {
        List<AppInfo> result = new ArrayList<>();
        if (json == null || json.trim().isEmpty()) {
            return Collections.unmodifiableList(result);
        }
        try {
            JSONObject root = new JSONObject(json);
            JSONArray array = root.optJSONArray("apps");
            if (array != null) {
                for (int i = 0; i < array.length(); i++) {
                    AppInfo info = AppInfo.fromJson(array.optJSONObject(i));
                    if (info != null) {
                        result.add(info);
                    }
                }
            }
        } catch (Exception e) {
            // JSON 解析失败：返回已解析的部分或空列表，不向外抛出
        }
        return Collections.unmodifiableList(result);
    }

    /** 按分类过滤（分类为空的条目归入“未分类”以外的原始展示，由 UI 决定）。 */
    public List<AppInfo> filterByCategory(String category, List<AppInfo> source) {
        List<AppInfo> result = new ArrayList<>();
        if (source == null || category == null) {
            return result;
        }
        for (AppInfo info : source) {
            if (category.equals(info.getCategory())) {
                result.add(info);
            }
        }
        return result;
    }
}
