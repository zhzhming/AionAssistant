package com.aion.assistant.drl;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.RemoteException;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * 日行灯（DRL）控制 —— 通过车机 svcarinfo 服务的原始 Binder 事务读写。
 *
 * 【机制说明】通过车机系统自带的车辆信息服务公开接口标识（AIDL descriptor）直接组装 Binder 事务。
 * 车机上日行灯不是 Settings 键 / setprop / CAN 直连，而是德赛（Desay）车机自带的
 * 车辆信息服务：
 *
 *   服务包名  com.desay_svautomotive.svcarinfo
 *   服务类    com.desay_svautomotive.svcarinfo.CarInfoService
 *   接口      com.desay_svautomotive.libsvcarinfo.ICarInfo（AIDL descriptor 字符串）
 *
 * 本类不引入 AIDL 生成类（厂商 jar 无法分发），直接用原始 Parcel 按 descriptor 组包：
 *
 *   读 transact(3)：writeInterfaceToken → writeInt(module) → writeInt(id)
 *                   → transact(3, data, reply, 0) → reply.readException()
 *                   → reply.createIntArray()
 *   写 transact(4)：writeInterfaceToken → writeInt(module) → writeInt(cmd)
 *                   → writeIntArray(values) → transact(4, data, null, 1)
 *                   （flag = 1 = FLAG_ONEWAY，单向调用，车机不回包）
 *   transact(1)/(2) 是注册 / 注销回调，本功能不需要（用 transact(3) 轮询即可）。
 *
 * 【日行灯参数】
 *   写：module = 0，cmd = 30，values = new int[]{2} 开 / new int[]{1} 关
 *   读：getValues(module = 0, id = 27) → int[]，arr[0] == 1 表示「开」，其它 = 关
 *
 * 【三条硬规矩】（与 DisplayController / SystemTools 一致）
 *  1) 绝不阻塞主线程：所有 transact 都在单线程 Executor 里跑，结果 post 回主线程；
 *  2) 绝不因为车机没有这个服务而崩：绑定失败 / 绑定超时 / RemoteException / 任何
 *     Throwable 都收敛成「未连接」这一句白话结果交给界面；Parcel 一定在 finally recycle；
 *  3) 写后读回校验：transact(4) 是单向的，收不到车机回执，所以写完隔一小会儿再用
 *     transact(3) 读回真实状态，把读回值如实报给界面（绝不假装写成功了）。
 *
 * 【权限】bindService 不需要任何权限；本 App 是 platform 签名的 system app，
 * 但 svcarinfo 服务本身并没有声明调用方权限，普通 App 也能绑（实测普通 App 亦可）。
 */
public final class DrlController {

    private static final String TAG = "AionDrl";

    // =====================================================================
    // 0. 公共常量（车机服务 / 事务号 / 日行灯参数）
    // =====================================================================

    /** 车机车辆信息服务：包名 */
    public static final String CAR_SERVICE_PACKAGE = "com.desay_svautomotive.svcarinfo";
    /** 车机车辆信息服务：服务类全名 */
    public static final String CAR_SERVICE_CLASS = "com.desay_svautomotive.svcarinfo.CarInfoService";
    /** AIDL 接口 descriptor（原始 Parcel 组包必须写对，否则车机直接拒收） */
    public static final String DESCRIPTOR = "com.desay_svautomotive.libsvcarinfo.ICarInfo";

    /** transact 事务号：读（getValues） */
    private static final int TRANSACT_GET_VALUES = 3;
    /** transact 事务号：写（setValues） */
    private static final int TRANSACT_SET_VALUES = 4;
    /** 单向标志：FLAG_ONEWAY（IBinder.FLAG_ONEWAY == 1） */
    private static final int FLAG_ONEWAY = IBinder.FLAG_ONEWAY;

    /** 日行灯所在模块号 */
    public static final int MODULE_DRL = 0;
    /** 日行灯命令号（写 transact(4) 的第 2 个 int） */
    public static final int CMD_DRL = 30;
    /** 日行灯状态 id（读 transact(3) 的第 2 个 int） */
    public static final int ID_DRL_STATE = 27;
    /** 写值：开 */
    public static final int DRL_VALUE_ON = 2;
    /** 写值：关 */
    public static final int DRL_VALUE_OFF = 1;

    /** 状态：未知（没连上 / 读不到） */
    public static final int STATE_UNKNOWN = -1;
    /** 状态：关 */
    public static final int STATE_OFF = 0;
    /** 状态：开 */
    public static final int STATE_ON = 1;

    /** 绑定超时：超过这个时间还没 onServiceConnected 就认定「车机不支持 / 服务没起来」 */
    private static final long BIND_TIMEOUT_MS = 4000L;
    /** 单向写入后等车机把状态位写回去的时间（读回校验前等一下，避免读到旧值） */
    private static final long WRITE_SETTLE_MS = 150L;

    // ---- 给界面直接用的白话文案 ----
    public static final String MSG_CONNECTED = "已连接车机服务";
    public static final String MSG_UNSUPPORTED = "未找到日行灯服务，请确认车型是否支持。";
    public static final String MSG_NOT_CONNECTED = "尚未连接日行灯服务，请稍后重试。";
    public static final String MSG_BIND_TIMEOUT = "连接日行灯服务超时，请稍后重试。";
    public static final String MSG_READ_FAILED = "读取日行灯状态失败（车机没有回传数据）";

    // =====================================================================
    // 1. 回调
    // =====================================================================

    /**
     * 所有 API 的统一回调（一律在主线程回调，界面里可以直接改控件）。
     *
     * @param ok      true  = 本次操作成功（绑定上了 / 读到了 / 写指令发出去了）；
     *                false = 失败（车机没有这个服务、没连上、transact 抛异常…），message 是原因
     * @param state   日行灯状态 {@link #STATE_ON} / {@link #STATE_OFF} / {@link #STATE_UNKNOWN}；
     *                非读操作（bind、失败）时为 {@link #STATE_UNKNOWN}
     * @param message 给界面直接显示的一句白话说明
     */
    public interface Callback {
        void onResult(boolean ok, int state, String message);
    }

    /** 状态 → 中文（界面 / 日志共用）。 */
    public static String describeState(int state) {
        if (state == STATE_ON) {
            return "开";
        }
        if (state == STATE_OFF) {
            return "关";
        }
        return "未知";
    }

    // =====================================================================
    // 2. 内部状态
    // =====================================================================

    private static final Object LOCK = new Object();

    /** 主线程 Handler：所有回调都 post 到这里（Activity 直接改控件） */
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    /** Application Context（绝不留 Activity 引用，避免泄漏） */
    private static Context appContext;
    /** 车机服务的 Binder（跨线程读 → volatile） */
    private static volatile IBinder binder;
    /** 是否已经调用过 bindService 且还没 unbind（unbindService 必须配平，否则抛 IllegalArgumentException） */
    private static boolean bound;
    /** 是否正在绑定中（避免重复 bind） */
    private static boolean binding;
    /** 绑定中排队的回调（连上 / 超时 / 失败时一起回） */
    private static final List<Callback> pendingBindCallbacks = new ArrayList<>();

    /** 单线程 Executor：保证「写 → 读」按顺序执行，且绝不占用主线程 */
    private static ExecutorService executor;
    private static final java.util.concurrent.atomic.AtomicBoolean rpcBusy =
            new java.util.concurrent.atomic.AtomicBoolean();
    private static volatile long requestGeneration;
    private static final long RPC_TIMEOUT_MS = 4000L;

    public static boolean isBusy() { return rpcBusy.get(); }

    /** A timed-out Binder cannot be interrupted: release UI/callback but retain one busy slot. */
    private static final class Request implements Callback {
        private Callback target;
        private final long generation = requestGeneration;
        private final java.util.concurrent.atomic.AtomicBoolean delivered =
                new java.util.concurrent.atomic.AtomicBoolean();
        final Runnable timeout = () -> deliver(this, false, STATE_UNKNOWN,
                "车辆服务响应超时，结果未知；旧请求仍在执行时不再提交新请求");
        Request(Callback target) { this.target = target; }
        @Override public void onResult(boolean ok, int state, String message) {
            if (!delivered.compareAndSet(false, true)) return;
            MAIN.removeCallbacks(timeout);
            Callback cb = target; target = null;
            if (generation == requestGeneration && cb != null) cb.onResult(ok, state, message);
        }
    }


    /** 工具类不允许实例化 */
    private DrlController() {
    }

    private static ExecutorService executor() {
        synchronized (LOCK) {
            if (executor == null || executor.isShutdown()) {
                executor = Executors.newSingleThreadExecutor(new ThreadFactory() {
                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "AionDrl");
                        t.setDaemon(true);
                        return t;
                    }
                });
            }
            return executor;
        }
    }

    // =====================================================================
    // 3. 绑定 / 解绑
    // =====================================================================

    /** 绑定超时任务：主线程上跑，到点还没连上就认定「车机不支持 / 服务没起来」。 */
    private static final Runnable BIND_TIMEOUT = new Runnable() {
        @Override
        public void run() {
            final List<Callback> callbacks;
            synchronized (LOCK) {
                if (!binding || binder != null) {
                    return;
                }
                binding = false;
                callbacks = new ArrayList<>(pendingBindCallbacks);
                pendingBindCallbacks.clear();
            }
            Log.w(TAG, "bind svcarinfo timeout after " + BIND_TIMEOUT_MS + "ms");
            // 解绑掉这次挂着的连接，下次还能重新试
            unbindInternal();
            for (Callback cb : callbacks) {
                deliver(cb, false, STATE_UNKNOWN, MSG_BIND_TIMEOUT);
            }
        }
    };

    /** 车机服务连接回调（ServiceConnection 的回调都在主线程）。 */
    private static final ServiceConnection CONNECTION = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            final List<Callback> callbacks;
            synchronized (LOCK) {
                binder = service;
                binding = false;
                callbacks = new ArrayList<>(pendingBindCallbacks);
                pendingBindCallbacks.clear();
            }
            MAIN.removeCallbacks(BIND_TIMEOUT);
            Log.i(TAG, "svcarinfo connected: " + name + " binder=" + service);
            for (Callback cb : callbacks) {
                deliver(cb, true, STATE_UNKNOWN, MSG_CONNECTED);
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            // 服务进程挂了（车机重启 / 服务被停）：只是标记未连接，系统会自动尝试重连
            synchronized (LOCK) {
                binder = null;
            }
            Log.w(TAG, "svcarinfo disconnected: " + name);
        }

        /** API 26+：绑定意外死亡（服务进程崩溃）。 */
        @Override
        public void onBindingDied(ComponentName name) {
            synchronized (LOCK) {
                binder = null;
            }
            Log.w(TAG, "svcarinfo binding died: " + name);
        }

        /** API 28+：服务 onBind 返回 null（服务存在但不可用）。 */
        @Override
        public void onNullBinding(ComponentName name) {
            final List<Callback> callbacks;
            synchronized (LOCK) {
                binder = null;
                binding = false;
                callbacks = new ArrayList<>(pendingBindCallbacks);
                pendingBindCallbacks.clear();
            }
            MAIN.removeCallbacks(BIND_TIMEOUT);
            Log.w(TAG, "svcarinfo onNullBinding: " + name);
            unbindInternal();
            for (Callback cb : callbacks) {
                deliver(cb, false, STATE_UNKNOWN, MSG_UNSUPPORTED);
            }
        }
    };

    /**
     * 绑定车机 svcarinfo 服务。必须在主线程调用（Activity onCreate / onResume）。
     *
     * 已经在连 / 已连上时不会重复 bindService：
     *  - 已连上 → 立刻回调成功；
     *  - 正在连 → 回调排进队列，连上（或超时 / 失败）时一起回；
     *  - 没连过 → bindService，失败（车机没这个服务）立刻回调「未连接」。
     *
     * @param context  任意 Context（内部只留 Application Context）
     * @param callback 结果回调（主线程）；可为 null
     */
    public static void bind(Context context, Callback callback) {
        if (context == null) {
            deliver(callback, false, STATE_UNKNOWN, MSG_NOT_CONNECTED);
            return;
        }
        // bindService 走系统服务，统一在主线程发起（Activity 本来就在主线程调）
        if (Looper.myLooper() != Looper.getMainLooper()) {
            final Context app = context.getApplicationContext() != null
                    ? context.getApplicationContext() : context;
            MAIN.post(new Runnable() {
                @Override
                public void run() {
                    bind(app, callback);
                }
            });
            return;
        }

        final Context app = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;

        synchronized (LOCK) {
            appContext = app;
            // ① 已经连上了：直接回调成功
            if (binder != null && binder.isBinderAlive()) {
                deliver(callback, true, STATE_UNKNOWN, MSG_CONNECTED);
                return;
            }
            // ② 正在绑定中：排队等结果
            if (binding) {
                if (callback != null) {
                    pendingBindCallbacks.add(callback);
                }
                return;
            }
            // ③ 发起绑定
            binding = true;
            if (callback != null) {
                pendingBindCallbacks.add(callback);
            }
        }

        final Intent intent = new Intent();
        intent.setClassName(CAR_SERVICE_PACKAGE, CAR_SERVICE_CLASS);

        boolean started;
        String failMessage = null;
        try {
            // BIND_AUTO_CREATE：车机服务没起来时让系统把它拉起来（普通 bindService，不需要权限）
            started = app.bindService(intent, CONNECTION, Context.BIND_AUTO_CREATE);
            if (!started) {
                failMessage = MSG_UNSUPPORTED;
            }
        } catch (SecurityException e) {
            // 个别车型给 svcarinfo 加了调用方限制
            Log.w(TAG, "bindService SecurityException: " + e);
            started = false;
            failMessage = "未连接：没有权限连接车机服务";
        } catch (Throwable t) {
            Log.w(TAG, "bindService failed: " + t);
            started = false;
            failMessage = MSG_UNSUPPORTED;
        }

        if (!started) {
            final List<Callback> callbacks;
            synchronized (LOCK) {
                binding = false;
                callbacks = new ArrayList<>(pendingBindCallbacks);
                pendingBindCallbacks.clear();
            }
            MAIN.removeCallbacks(BIND_TIMEOUT);
            for (Callback cb : callbacks) {
                deliver(cb, false, STATE_UNKNOWN, failMessage);
            }
            return;
        }

        synchronized (LOCK) {
            bound = true;
        }
        // 兜底：车机上服务不存在时 bindService 有时也返回 true，但永远等不到 onServiceConnected
        MAIN.removeCallbacks(BIND_TIMEOUT);
        MAIN.postDelayed(BIND_TIMEOUT, BIND_TIMEOUT_MS);
    }

    /** 解绑（Activity onDestroy 调用）。可重复调用，不会抛异常。 */
    public static void unbind() {
        MAIN.removeCallbacks(BIND_TIMEOUT);
        synchronized (LOCK) {
            // 页面都关了，排队的回调没人接了，直接丢掉（避免回调到已销毁的 Activity）
            pendingBindCallbacks.clear();
            binding = false;
            requestGeneration++;
        }
        unbindInternal();
        synchronized (LOCK) {
            if (executor != null && !rpcBusy.get()) {
                executor.shutdownNow();
                executor = null;
            }
        }
    }

    /** 真正调 unbindService（配平 bound 标记），任何异常都吞掉。 */
    private static void unbindInternal() {
        final Context ctx;
        final boolean needUnbind;
        synchronized (LOCK) {
            ctx = appContext;
            needUnbind = bound;
            bound = false;
            binder = null;
        }
        if (!needUnbind || ctx == null) {
            return;
        }
        try {
            ctx.unbindService(CONNECTION);
        } catch (IllegalArgumentException e) {
            // 没注册过（比如 bindService 返回 false 之后又来解绑）：忽略
            Log.w(TAG, "unbindService IllegalArgumentException: " + e);
        } catch (Throwable t) {
            Log.w(TAG, "unbindService failed: " + t);
        }
    }

    /** 当前是否已经连上车机 svcarinfo 服务。 */
    public static boolean isConnected() {
        final IBinder b = binder;
        return b != null && b.isBinderAlive();
    }

    // =====================================================================
    // 4. 写：开 / 关日行灯（transact 4，单向）
    // =====================================================================

    /**
     * 开 / 关日行灯。
     *
     * 流程（全部在后台线程）：
     *  1) transact(4) 单向写入：module=0，cmd=30，values={2}=开 / {1}=关；
     *  2) 等 {@link #WRITE_SETTLE_MS} 让车机把状态位写回去；
     *  3) transact(3) 读回真实状态，把读回值如实报给界面（写后读回校验）。
     *
     * @param on       true = 开，false = 关
     * @param callback 结果回调（主线程）
     */
    public static void setDrl(final boolean on, final Callback callback) {
        final IBinder b = binder;
        if (b == null || !b.isBinderAlive()) {
            deliver(callback, false, STATE_UNKNOWN, MSG_NOT_CONNECTED);
            return;
        }
        final String actionText = on ? "开启" : "关闭";
        final int value = on ? DRL_VALUE_ON : DRL_VALUE_OFF;

        final Request request = new Request(callback);
        runAsync(new Runnable() {
            @Override
            public void run() {
                // ---- ① transact(4) 单向写 ----
                Parcel data = null;
                boolean sent = false;
                String error = null;
                try {
                    data = Parcel.obtain();
                    data.writeInterfaceToken(DESCRIPTOR);
                    data.writeInt(MODULE_DRL);      // module = 0
                    data.writeInt(CMD_DRL);         // cmd = 30
                    data.writeIntArray(new int[]{value}); // {2} 开 / {1} 关
                    // flag = 1（FLAG_ONEWAY）：单向调用，reply 传 null
                    sent = b.transact(TRANSACT_SET_VALUES, data, null, FLAG_ONEWAY);
                    if (!sent) {
                        error = "车机拒绝了" + actionText + "指令";
                    }
                } catch (RemoteException e) {
                    Log.w(TAG, "setDrl RemoteException: " + e);
                    error = "车机服务已断开，请重新连接后再试";
                } catch (Throwable t) {
                    Log.w(TAG, "setDrl failed: " + t);
                    error = "写入失败：" + t.getClass().getSimpleName();
                } finally {
                    if (data != null) {
                        data.recycle();
                    }
                }

                if (!sent) {
                    deliver(request, false, STATE_UNKNOWN, error);
                    return;
                }

                // ---- ② 分步等一下，一旦车机把状态位写回去立即读回校验 ----
                final int expected = on ? STATE_ON : STATE_OFF;
                int actual = STATE_UNKNOWN;
                for (long delay : new long[] { 200L, 300L, 400L, 500L }) {
                    try {
                        Thread.sleep(delay);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    actual = readStateInternal(b);
                    if (actual == expected) break;
                }

                // ---- ③ transact(3) 读回校验（如分步轮询未取到，再做一次最终确认） ----
                if (actual != expected) actual = readStateInternal(b);
                final String message;
                if (actual == STATE_UNKNOWN) {
                    // 写指令发出去了，但状态读不回来：如实说，别假装成功
                    message = "已发送「" + actionText + "日行灯」指令，但状态读不回来，请看一眼车灯确认";
                } else if (actual == (on ? STATE_ON : STATE_OFF)) {
                    message = "已" + actionText + "日行灯（车机确认：" + describeState(actual) + "）";
                } else {
                    message = "已发送「" + actionText + "日行灯」指令，但读回状态仍是「"
                            + describeState(actual) + "」（该车型可能不支持）";
                }
                deliver(request, actual == (on ? STATE_ON : STATE_OFF), actual, message);
            }
        }, request);
    }

    // =====================================================================
    // 5. 读：当前日行灯状态（transact 3）
    // =====================================================================

    /**
     * 读日行灯状态：getValues(module = 0, id = 27) → int[]，arr[0] == 1 表示「开」。
     * 结果：{@link #STATE_ON} / {@link #STATE_OFF} / {@link #STATE_UNKNOWN}（读不到）。
     *
     * @param callback 结果回调（主线程）
     */
    public static void readDrlState(final Callback callback) {
        final IBinder b = binder;
        if (b == null || !b.isBinderAlive()) {
            deliver(callback, false, STATE_UNKNOWN, MSG_NOT_CONNECTED);
            return;
        }
        final Request request = new Request(callback);
        runAsync(new Runnable() {
            @Override
            public void run() {
                final int state = readStateInternal(b);
                if (state == STATE_UNKNOWN) {
                    deliver(request, false, STATE_UNKNOWN, MSG_READ_FAILED);
                } else {
                    deliver(request, true, state, "日行灯：" + describeState(state));
                }
            }
        }, request);
    }

    /**
     * 真正做 transact(3) 读。**必须在后台线程调用**（本方法会阻塞等车机回包）。
     *
     * @return {@link #STATE_ON} / {@link #STATE_OFF} / {@link #STATE_UNKNOWN}
     */
    private static int readStateInternal(IBinder b) {
        if (b == null) {
            return STATE_UNKNOWN;
        }
        Parcel data = null;
        Parcel reply = null;
        try {
            data = Parcel.obtain();
            reply = Parcel.obtain();
            data.writeInterfaceToken(DESCRIPTOR);
            data.writeInt(MODULE_DRL);      // module = 0
            data.writeInt(ID_DRL_STATE);    // id = 27
            final boolean ok = b.transact(TRANSACT_GET_VALUES, data, reply, 0);
            if (!ok) {
                Log.w(TAG, "readState transact(3) returned false");
                return STATE_UNKNOWN;
            }
            // 标准 AIDL 回包：第一个 int 是异常码（0 = 无异常），必须先 readException
            reply.readException();
            final int[] values = reply.createIntArray();
            if (values == null || values.length == 0) {
                Log.w(TAG, "readState returned empty int[]");
                return STATE_UNKNOWN;
            }
            // arr[0] == 1 表示「开」，其它（0 / 2 …）= 关
            return values[0] == 1 ? STATE_ON : STATE_OFF;
        } catch (RemoteException e) {
            Log.w(TAG, "readState RemoteException: " + e);
            return STATE_UNKNOWN;
        } catch (Throwable t) {
            // readException 遇到非标准异常码会抛 RuntimeException，这里一并兜住
            Log.w(TAG, "readState failed: " + t);
            return STATE_UNKNOWN;
        } finally {
            if (reply != null) {
                reply.recycle();
            }
            if (data != null) {
                data.recycle();
            }
        }
    }

    // =====================================================================
    // 6. 内部小工具
    // =====================================================================

    /** 丢到单线程 Executor 里跑（任何异常都在里面兜住，绝不让线程池把异常抛给系统）。 */
    private static void runAsync(final Runnable task, final Request request) {
        if (!rpcBusy.compareAndSet(false, true)) {
            deliver(request, false, STATE_UNKNOWN, "上一次车辆请求尚未结束，本次未执行");
            return;
        }
        MAIN.postDelayed(request.timeout, RPC_TIMEOUT_MS);
        try {
            executor().execute(() -> {
                try {
                    if (request.generation == requestGeneration) task.run();
                } catch (Throwable failure) {
                    deliver(request, false, STATE_UNKNOWN, "车辆请求失败，结果未知");
                } finally {
                    rpcBusy.set(false);
                    MAIN.removeCallbacks(request.timeout);
                }
            });
        } catch (Throwable failure) {
            rpcBusy.set(false);
            deliver(request, false, STATE_UNKNOWN, "无法提交车辆请求");
        }
    }

    /** 把结果 post 回主线程（回调里再抛异常也不影响别的逻辑）。 */
    private static void deliver(final Callback callback, final boolean ok,
                                final int state, final String message) {
        if (callback == null) {
            return;
        }
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                try {
                    callback.onResult(ok, state, message);
                } catch (Throwable t) {
                    Log.w(TAG, "callback threw: " + t);
                }
            }
        });
    }
}
