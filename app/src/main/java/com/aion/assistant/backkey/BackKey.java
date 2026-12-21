package com.aion.assistant.backkey;

import android.content.Context;
import android.util.Log;
import android.view.InputEvent;
import android.view.KeyEvent;

import java.io.InputStream;
import java.lang.reflect.Method;

/**
 * 系统返回键注入工具类（悬浮返回键功能的「动作」部分）。
 *
 * 【为什么要反射】
 * InputManager.getInstance() 与 InputManager.injectInputEvent(InputEvent, int) 在 AOSP 里是
 * @hide 方法，SDK 的 android.jar 中不存在（compileSdk 31 的 stub 里没有这两个方法），
 * 因此编译期只能用反射调用，运行时才真正解析。
 *
 * 【为什么能成功】
 * injectInputEvent 需要 android.permission.INJECT_EVENTS（signature 级权限）。
 * 本 App 是 platform 签名的 system app（sharedUserId=android.uid.system，uid 1000），
 * 既持有该签名权限，也不受 Android 9+ 的 hidden API 限制（平台签名/系统应用免限），
 * 所以反射路径在车机上可以直通。
 *
 * 【兜底】
 * 反射路径任何一步失败（ROM 改了 InputManager 签名、权限被收走等），退化为执行
 * /system/bin/sh -c "input keyevent 4"，由系统的 input 命令注入 BACK 键。
 *
 * 本类不依赖任何第三方库，只使用 Android Framework API。
 */
public final class BackKey {

    private static final String TAG = "BackKey";

    /** InputManager.INJECT_INPUT_EVENT_MODE_ASYNC：异步注入，不等注入结果，避免阻塞调用线程 */
    private static final int INJECT_MODE_ASYNC = 0;

    /** 兜底命令：系统自带的 input 命令，4 = KEYCODE_BACK */
    private static final String SHELL_FALLBACK_CMD = "input keyevent 4";

    /** InputManager 的全限定类名（隐藏类，反射用字符串，避免编译期依赖） */
    private static final String CLASS_INPUT_MANAGER = "android.hardware.input.InputManager";

    private BackKey() {
        // 工具类，禁止实例化
    }

    /**
     * 发送一次系统 BACK 键（等价于用户按了一下返回键）。
     *
     * 执行顺序：
     *  1. 主路径：反射 InputManager → injectInputEvent(ACTION_DOWN, KEYCODE_BACK) + (ACTION_UP, KEYCODE_BACK)；
     *  2. 兜底：Runtime.exec("/system/bin/sh -c \"input keyevent 4\"")。
     *
     * @param context 任意 Context（用于 getSystemService 兜底获取 InputManager 实例），可为 null
     * @return true 表示至少有一条路径发出成功；全部失败返回 false
     */
    public static boolean performBack(Context context) {
        if (injectByInputManager(context)) {
            Log.i(TAG, "performBack: injected via InputManager");
            return true;
        }
        if (injectByShell()) {
            Log.i(TAG, "performBack: injected via shell (input keyevent 4)");
            return true;
        }
        Log.e(TAG, "performBack: all injection paths failed");
        return false;
    }

    /**
     * 主路径：反射 InputManager.injectInputEvent 注入 DOWN + UP 两个按键事件。
     */
    private static boolean injectByInputManager(Context context) {
        try {
            Object inputManager = getInputManagerInstance(context);
            if (inputManager == null) {
                Log.w(TAG, "InputManager instance is null");
                return false;
            }

            // 公开 API 拿不到 injectInputEvent（@hide），只能按名字 + 参数类型反射
            Method inject = inputManager.getClass().getMethod(
                    "injectInputEvent", InputEvent.class, int.class);

            // 注意：必须是「DOWN 然后 UP」一对事件，只发 DOWN 会被系统当成按住不放
            KeyEvent down = new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK);
            KeyEvent up = new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK);

            boolean downOk = Boolean.TRUE.equals(
                    inject.invoke(inputManager, down, INJECT_MODE_ASYNC));
            boolean upOk = Boolean.TRUE.equals(
                    inject.invoke(inputManager, up, INJECT_MODE_ASYNC));
            Log.i(TAG, "injectInputEvent: down=" + downOk + " up=" + upOk);
            return downOk && upOk;
        } catch (Throwable t) {
            // NoSuchMethodException / InvocationTargetException(权限不足) / 隐藏 API 限制 都走这里
            Log.w(TAG, "injectByInputManager failed: " + t);
            return false;
        }
    }

    /**
     * 获取 InputManager 单例（两种方式都走反射/隐藏 API，全部用 Throwable 兜住）：
     *  1) InputManager.getInstance() —— AOSP 标准的隐藏静态方法；
     *  2) Context.getSystemService(Context.INPUT_SERVICE) —— ContextImpl 里对 INPUT_SERVICE
     *     返回的其实就是 InputManager 实例，作为 getInstance 不存在时的备选。
     */
    private static Object getInputManagerInstance(Context context) {
        try {
            Class<?> clazz = Class.forName(CLASS_INPUT_MANAGER);
            Method getInstance = clazz.getMethod("getInstance");
            Object instance = getInstance.invoke(null);
            if (instance != null) {
                return instance;
            }
        } catch (Throwable t) {
            Log.w(TAG, "InputManager.getInstance() not available: " + t);
        }
        if (context != null) {
            try {
                // getSystemService(String) 是公开 API，返回 Object（运行时是 InputManager）
                return context.getSystemService(Context.INPUT_SERVICE);
            } catch (Throwable t) {
                Log.w(TAG, "getSystemService(INPUT_SERVICE) failed: " + t);
            }
        }
        return null;
    }

    /**
     * 兜底路径：执行系统 input 命令注入返回键。
     * 不等待子进程结束（performBack 可能在主线程被点击回调触发），
     * 另起一个短命线程把子进程输出读干并回收，避免 fd 泄漏。
     */
    private static boolean injectByShell() {
        try {
            final Process process = Runtime.getRuntime().exec(
                    new String[]{"/system/bin/sh", "-c", SHELL_FALLBACK_CMD});
            // 不向子进程写数据，直接关掉它的 stdin
            try {
                process.getOutputStream().close();
            } catch (Throwable ignored) {
                // 忽略：关闭失败不影响注入
            }
            Thread drain = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        InputStream in = process.getInputStream();
                        byte[] buf = new byte[256];
                        while (in.read(buf) != -1) {
                            // 丢弃输出，只为把管道读干，防止子进程阻塞
                        }
                        int code = process.waitFor();
                        if (code != 0) {
                            Log.w(TAG, "input keyevent 4 exit=" + code);
                        }
                    } catch (Throwable ignored) {
                        // 后台回收线程，异常无需处理
                    }
                }
            }, "backkey-shell-drain");
            drain.setDaemon(true);
            drain.start();
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "injectByShell failed: " + t);
            return false;
        }
    }
}
