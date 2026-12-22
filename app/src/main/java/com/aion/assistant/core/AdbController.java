package com.aion.assistant.core;

import android.content.Context;
import android.provider.Settings;
import android.util.Log;

/**
 * ADB 开关控制器 —— 本项目核心能力。
 *
 * 原理（2026-12-21 实测研判）：
 * Android 8.1 的系统总开关是 Settings.Global.ADB_ENABLED。以 system uid 运行时，
 * 写该设置项即可开 ADB，无需 root、无需授权文件、无需联网。
 * 对应 shell 命令: settings put global adb_enabled 1
 *
 * 注意：本类只做"机制实现"，不依赖任何第三方私有代码。
 */
public class AdbController {

    private static final String TAG = "AionAdb";

    /** ADB 总开关（AOSP 8.1 定义） */
    private static final String KEY_ADB_ENABLED = Settings.Global.ADB_ENABLED;

    /**
     * 打开 ADB。
     * 需要 WRITE_SECURE_SETTINGS 权限（platform 签名 + sharedUserId=system 自动获得）。
     *
     * @return true 表示写入后读回 adb_enabled=1（B-001：写完必须读回校验，
     *         不一致明确报错返回 false，不假装成功；读回=1 也不等于 adbd 已起来）
     */
    public static boolean enableAdb(Context context) {
        return writeAdbEnabled(context, 1);
    }

    /** 关闭 ADB（同样写后读回校验，读回=0 才算成功） */
    public static boolean disableAdb(Context context) {
        return writeAdbEnabled(context, 0);
    }

    private static boolean writeAdbEnabled(Context context, int target) {
        String op = target == 1 ? "enableAdb" : "disableAdb";
        try {
            boolean wrote = Settings.Global.putInt(
                    context.getContentResolver(), KEY_ADB_ENABLED, target);
            int now = readAdbEnabled(context);
            if (wrote && now == target) {
                Log.i(TAG, op + ": adb_enabled=" + target + " readback ok");
                return true;
            }
            Log.e(TAG, op + " failed: putInt=" + wrote
                    + ", readback adb_enabled=" + now + ", target=" + target);
            return false;
        } catch (Exception e) {
            Log.e(TAG, op + " failed: " + e.getMessage());
            return false;
        }
    }

    /** 读回 ADB 开关当前值（用于 UI 显示真实状态，避免"看着开了其实没开"） */
    public static int readAdbEnabled(Context context) {
        // getInt 带默认值重载，设置项不存在时直接返回默认值，不抛异常
        return Settings.Global.getInt(context.getContentResolver(), KEY_ADB_ENABLED, 0);
    }

    /**
     * TCP ADB 端口设置（待上车实测）。
     *
     * 背景：AOSP 标准读 service.adb.tcp.port（shell_prop，system app 常被 SELinux 拒）；
     * 本车机现状 persist.adb.tcp.port=5555 生效（厂商 init 桥接）。
     * 此处先提供"读回当前值"的能力，写哪个属性留到上车确认后决定。
     */
    public static String readTcpPort(Context context) {
        // 先读厂商属性（本车机实测生效的），再回退 AOSP 标准属性
        String port = readProp("persist.adb.tcp.port");
        if (port == null || port.isEmpty()) {
            port = readProp("service.adb.tcp.port");
        }
        return port == null ? "" : port;
    }

    /** 读取系统属性（Java 层通过 SystemProperties 反射，避免依赖隐藏 API 编译） */
    private static String readProp(String key) {
        try {
            Class<?> clz = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method m = clz.getMethod("get", String.class);
            return (String) m.invoke(null, key);
        } catch (Exception e) {
            Log.w(TAG, "readProp(" + key + ") failed: " + e.getMessage());
            return null;
        }
    }
}
