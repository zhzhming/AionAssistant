package com.aion.assistant.backkey;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyEvent;

import java.lang.reflect.Method;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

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
 * /system/bin/sh -c "input keyevent 4"，并等待退出码：退出码 0 才算成功。
 *
 * 【线程约定 —— 重要】
 * performBack() 会阻塞（兜底路径要等子进程退出，最长 SHELL_TIMEOUT_MS），**禁止在主线程调用**；
 * UI 场景（如悬浮球点击）请用 {@link #performBackAsync(Context, Callback)}：
 * 注入在单线程后台执行器里跑，结果 post 回主线程再 Toast / 记日志。
 *
 * 本类不依赖任何第三方库，只使用 Android Framework API。
 */
public final class BackKey {

    private static final String TAG = "BackKey";

    /** InputManager.INJECT_INPUT_EVENT_MODE_ASYNC：异步注入，不等注入结果，避免阻塞调用线程 */
    private static final int INJECT_MODE_ASYNC = 0;

    /** 兜底命令：系统自带的 input 命令，4 = KEYCODE_BACK */
    private static final String SHELL_FALLBACK_CMD = "input keyevent 4";

    /** v0.5.0：HOME 键兜底命令，3 = KEYCODE_HOME */
    private static final String SHELL_FALLBACK_HOME_CMD = "input keyevent 3";

    /** 等待 shell 兜底命令结束的超时：2 秒（input 命令正常 100~300ms 就退出） */
    private static final long SHELL_TIMEOUT_MS = 2000L;

    /** 轮询子进程退出码的间隔（ms） */
    private static final long SHELL_POLL_INTERVAL_MS = 20L;

    /** InputManager 的全限定类名（隐藏类，反射用字符串，避免编译期依赖） */
    private static final String CLASS_INPUT_MANAGER = "android.hardware.input.InputManager";

    /** 注入结果回调（主线程） */
    public interface Callback {
        /**
         * @param success true = 确实注入成功（InputManager 路径返回 true，或 shell 兜底退出码为 0）；
         *                false = 两条路径都失败，调用方应给出失败提示
         */
        void onResult(boolean success);
    }

    /** 单线程执行器：串行跑注入，避免连点时多个 shell 子进程并发 */
    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "backkey-inject");
            t.setDaemon(true);
            return t;
        }
    });

    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());

    private BackKey() {
        // 工具类，禁止实例化
    }

    // ------------------------------------------------------------------
    // 对外入口
    // ------------------------------------------------------------------

    /**
     * 发送一次系统 BACK 键（等价于用户按了一下返回键）——同步阻塞版。
     *
     * 执行顺序：
     *  1. 主路径：反射 InputManager → injectInputEvent(ACTION_DOWN, KEYCODE_BACK) + (ACTION_UP, KEYCODE_BACK)；
     *  2. 兜底：Runtime.exec("/system/bin/sh -c \"input keyevent 4\"") 并取退出码，退出码 0 才算成功。
     *
     * ⚠️ 本方法会阻塞（兜底时最多等 SHELL_TIMEOUT_MS），不要在主线程调用；
     * UI 场景请改用 {@link #performBackAsync(Context, Callback)}。
     *
     * @param context 任意 Context（用于 getSystemService 兜底获取 InputManager 实例），可为 null
     * @return true = 至少有一条路径确实成功；false = 两条路径都失败
     */
    public static boolean performBack(Context context) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            // 主线程调用会卡 UI：只是告警（保持 API 可用），调用方应改用 performBackAsync
            Log.w(TAG, "performBack called on main thread, may block UI; use performBackAsync instead");
        }

        if (injectByInputManager(context, KeyEvent.KEYCODE_BACK)) {
            Log.i(TAG, "performBack: injected via InputManager");
            return true;
        }
        if (injectByShell(SHELL_FALLBACK_CMD, "4")) {
            Log.i(TAG, "performBack: injected via shell (input keyevent 4)");
            return true;
        }
        Log.e(TAG, "performBack: all injection paths failed");
        return false;
    }

    /**
     * 发送一次系统 BACK 键——异步版（推荐给 UI / 服务用）。
     *
     * 注入过程（反射 + 可能的 shell 兜底 + 等退出码）全部放到单线程后台执行器里跑，
     * 绝不占用调用线程（主线程）；无论成功失败都会通过 callback 在主线程回调一次。
     *
     * @param context  任意 Context（内部转 ApplicationContext 避免持有 Activity 泄漏），可为 null
     * @param callback 结果回调，可为 null
     */
    public static void performBackAsync(Context context, final Callback callback) {
        final Context appContext = toAppContext(context);
        try {
            EXECUTOR.execute(new Runnable() {
                @Override
                public void run() {
                    final boolean success = performBack(appContext);
                    if (callback != null) {
                        MAIN_HANDLER.post(new Runnable() {
                            @Override
                            public void run() {
                                callback.onResult(success);
                            }
                        });
                    }
                }
            });
        } catch (Throwable t) {
            // 执行器已关闭 / 任务被拒绝：如实报失败，不让调用方以为注入成功了
            Log.e(TAG, "performBackAsync rejected: " + t);
            if (callback != null) {
                MAIN_HANDLER.post(new Runnable() {
                    @Override
                    public void run() {
                        callback.onResult(false);
                    }
                });
            }
        }
    }

    // ------------------------------------------------------------------
    // v0.5.0：回主页（HOME）注入 —— 与 BACK 共用同一套反射/shell 通道
    // ------------------------------------------------------------------

    /** 发送一次系统 HOME 键（异步版，语义同 performBackAsync） */
    public static void performHomeAsync(Context context, final Callback callback) {
        final Context appContext = toAppContext(context);
        try {
            EXECUTOR.execute(new Runnable() {
                @Override
                public void run() {
                    final boolean success = performHome(appContext);
                    if (callback != null) {
                        MAIN_HANDLER.post(new Runnable() {
                            @Override
                            public void run() {
                                callback.onResult(success);
                            }
                        });
                    }
                }
            });
        } catch (Throwable t) {
            Log.e(TAG, "performHomeAsync rejected: " + t);
            if (callback != null) {
                MAIN_HANDLER.post(new Runnable() {
                    @Override
                    public void run() {
                        callback.onResult(false);
                    }
                });
            }
        }
    }

    /** 发送一次系统 HOME 键（同步阻塞版，勿在主线程调用） */
    public static boolean performHome(Context context) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            Log.w(TAG, "performHome called on main thread, may block UI; use performHomeAsync instead");
        }
        if (injectByInputManager(context, KeyEvent.KEYCODE_HOME)) {
            Log.i(TAG, "performHome: injected via InputManager");
            return true;
        }
        if (injectByShell(SHELL_FALLBACK_HOME_CMD, "3")) {
            Log.i(TAG, "performHome: injected via shell (input keyevent 3)");
            return true;
        }
        Log.e(TAG, "performHome: all injection paths failed");
        return false;
    }

    private static Context toAppContext(Context context) {
        if (context == null) {
            return null;
        }
        Context app = context.getApplicationContext();
        return (app != null) ? app : context;
    }

    // ------------------------------------------------------------------
    // 主路径：反射 InputManager
    // ------------------------------------------------------------------

    /**
     * 主路径：反射 InputManager.injectInputEvent 注入 DOWN + UP 两个按键事件。
     *
     * @param keyCode 要注入的按键码（KEYCODE_BACK / KEYCODE_HOME）
     */
    private static boolean injectByInputManager(Context context, int keyCode) {
        try {
            Object inputManager = getInputManagerInstance(context);
            if (inputManager == null) {
                Log.w(TAG, "InputManager instance is null");
                return false;
            }

            // 公开 API 拿不到 injectInputEvent（@hide），只能按名字 + 参数类型反射
            Method inject = inputManager.getClass().getMethod(
                    "injectInputEvent", InputEvent.class, int.class);

            // 必须是「DOWN 然后 UP」一对事件，只发 DOWN 会被系统当成按住不放。
            //
            // AOSP InputManager.injectInputEvent 的 javadoc 要求事件本身是完整的：
            //  - eventTime / downTime 用当前 uptimeMillis（不能用 0，否则会被当失效事件）；
            //  - source 必须是真实输入源（未设置时是 SOURCE_UNKNOWN=0，部分 ROM 直接丢弃）；
            //  - UP 的 eventTime 必须 >= DOWN 的 eventTime。
            long downTime = SystemClock.uptimeMillis();
            long upTime = Math.max(downTime, SystemClock.uptimeMillis());

            KeyEvent down = new KeyEvent(downTime, downTime,
                    KeyEvent.ACTION_DOWN, keyCode, 0 /* repeat */);
            down.setSource(InputDevice.SOURCE_KEYBOARD);

            KeyEvent up = new KeyEvent(downTime, upTime,
                    KeyEvent.ACTION_UP, keyCode, 0 /* repeat */);
            up.setSource(InputDevice.SOURCE_KEYBOARD);

            boolean downOk = Boolean.TRUE.equals(
                    inject.invoke(inputManager, down, INJECT_MODE_ASYNC));
            boolean upOk = Boolean.TRUE.equals(
                    inject.invoke(inputManager, up, INJECT_MODE_ASYNC));
            Log.i(TAG, "injectInputEvent: down=" + downOk + " up=" + upOk
                    + " downTime=" + downTime + " upTime=" + upTime
                    + " source=SOURCE_KEYBOARD");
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

    // ------------------------------------------------------------------
    // 兜底路径：shell input keyevent 4
    // ------------------------------------------------------------------

    /**
     * 兜底路径：执行系统 input 命令注入返回键，并**如实取退出码**：
     * 退出码 0 → 成功；非 0 / 超时 / 抛异常 → 失败。
     *
     * 注意：会阻塞等待子进程（最长 SHELL_TIMEOUT_MS），只能从后台线程调用
     * （performBackAsync 的执行器线程，或调用方自己的后台线程）。
     */
    private static boolean injectByShell(String command, String keyCodeName) {
        Process process = null;
        try {
            process = new ProcessBuilder("/system/bin/sh", "-c", command)
                    .redirectErrorStream(true)
                    .start();
            // 不向子进程写数据，直接关掉它的 stdin
            try {
                process.getOutputStream().close();
            } catch (Throwable ignored) {
                // 忽略：关闭失败不影响注入
            }
            final java.io.InputStream in = process.getInputStream();
            Thread drainer = new Thread(() -> {
                byte[] buf = new byte[512];
                try {
                    while (in.read(buf) != -1) { }
                } catch (Throwable ignored) { }
            }, "aion-input-drain");
            drainer.setDaemon(true);
            drainer.start();

            int exitCode = waitForExit(process, SHELL_TIMEOUT_MS);
            if (exitCode == 0) {
                Log.i(TAG, "input keyevent " + keyCodeName + " exit=0");
                return true;
            }
            if (exitCode < 0) {
                Log.e(TAG, "input keyevent " + keyCodeName + " timeout after " + SHELL_TIMEOUT_MS + "ms");
            } else {
                Log.e(TAG, "input keyevent " + keyCodeName + " failed, exit=" + exitCode);
            }
            return false;
        } catch (Throwable t) {
            Log.e(TAG, "injectByShell failed: " + t);
            return false;
        } finally {
            if (process != null) {
                try {
                    process.destroy();
                } catch (Throwable ignored) {
                    // 销毁失败忽略
                }
            }
        }
    }

    /**
     * 轮询等待子进程结束并取退出码（不用 waitFor()，避免 _exit 状态下的无界阻塞）。
     *
     * @return 退出码；超时返回 -1
     */
    private static int waitForExit(Process process, long timeoutMs) {
        long deadline = SystemClock.uptimeMillis() + timeoutMs;
        while (SystemClock.uptimeMillis() < deadline) {
            try {
                return process.exitValue();
            } catch (IllegalThreadStateException notYet) {
                // 子进程还没结束，小睡一下再查
                SystemClock.sleep(SHELL_POLL_INTERVAL_MS);
            }
        }
        return -1;
    }
}
