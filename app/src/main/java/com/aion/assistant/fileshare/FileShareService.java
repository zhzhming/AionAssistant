package com.aion.assistant.fileshare;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.security.SecureRandom;

/**
 * C1 本地 HTTP 文件管理的前台服务（照抄 BackKeyService 的前台服务骨架）。
 *
 * 要点：
 *  1. Android 8.0+ 后台服务限制：startForegroundService() 启动，onCreate 里 5 秒内
 *     startForeground()，低优先级 NotificationChannel 常驻通知；
 *  2. 主线程不阻塞：HTTP 服务 FileShareServer.start() 在专用后台线程调用；
 *  3. M2：PIN 只存在本类的静态字段 sPin（进程内存），SecureRandom 生成 6 位数字，
 *     关服务/进程重启即失效，从不写 SharedPreferences（FileSharePrefs 里没有任何 PIN 方法）；
 *  4. M5：五项权限由 PermissionProvider 每次请求直接读 FileSharePrefs（apply() 内存立即生效），
 *     界面改开关后无需重启服务；
 *  5. M7：上传/下载期间申请 PARTIAL_WAKE_LOCK（5 分钟超时），结束在 finally 释放，
 *     配合常驻通知保证传输不被休眠打断。
 *
 * 依赖 FileShareServer（同包，另一个模块并行实现），接口签名：
 *   new FileShareServer(File root, char[] pin, PermissionProvider perm, LogSink log, TransferCallback cb)
 *   start(int port) throws IOException / stop() / getPort()
 */
public class FileShareService extends Service {
    private static final Object serverLifecycleLock = new Object();
    /** Only the current instance may publish process-wide runtime state and PIN. */
    private static FileShareService currentInstance;
    private static volatile String runtimeState = "STOPPED";
    public static String getRuntimeState() { return runtimeState; }

    private static final String TAG = "FileShareService";

    /** 通知渠道（低优先级，仅保留前台服务所必需） */
    private static final String CHANNEL_ID = "aion_fileshare_channel";
    private static final CharSequence CHANNEL_NAME = "文件管理";
    private static final int NOTIFICATION_ID = 20261223;

    /** 固定监听端口：绑定失败不跳端口，直接记日志并 stopSelf */
    public static final int PORT = 8088;
    /** WakeLock 超时：5 分钟，防止异常时永久持锁 */
    private static final long WAKELOCK_TIMEOUT_MS = 5L * 60L * 1000L;

    /** M2：PIN 只在内存中，以不可变 String 快照按服务实例发布。 */
    private volatile String pinSnapshot;
    private static final SecureRandom PIN_RANDOM = new SecureRandom();

    private FileShareServer server;
    private PowerManager.WakeLock wakeLock;
    /** 并发传输引用计数：每对 start/end 加减，计数归零才真正 release。 */
    private int wakeLockRefCount = 0;
    /** 后台启动线程引用，onDestroy 时可判断状态 */
    private Thread serverThread;
    /** 服务是否已销毁：防止后台线程在销毁后才 start server */
    private volatile boolean destroyed;

    // ------------------------------------------------------------------
    // 静态入口
    // ------------------------------------------------------------------

    /** 开启文件管理：写开关 true + 启动前台服务 */
    public static void start(Context context) {
        if (context == null) {
            return;
        }
        FileSharePrefs.setEnabled(context, true);
        startServiceInternal(context);
    }

    /** 关闭文件管理：写开关 false + 停服务（onDestroy 里清 PIN、停 HTTP、撤通知） */
    public static void stop(Context context) {
        if (context == null) {
            return;
        }
        FileSharePrefs.setEnabled(context, false);
        // 服务实例只向自己绑定的认证提供者发布不可变快照。
        synchronized (serverLifecycleLock) {
            if (currentInstance != null) currentInstance.pinSnapshot = null;
            runtimeState = "STOPPED";
        }
        try {
            context.stopService(new Intent(context, FileShareService.class));
        } catch (Throwable t) {
            Log.w(TAG, "stopService failed: " + t);
        }
    }

    /** 仅当开关为 true 时启动（App 启动时恢复用；不写 BootReceiver，开机不自启） */
    public static void startIfEnabled(Context context) {
        if (context == null || !FileSharePrefs.isEnabled(context)) {
            return;
        }
        startServiceInternal(context);
    }

    private static void startServiceInternal(Context context) {
        synchronized (serverLifecycleLock) {
            if (currentInstance == null || currentInstance.pinSnapshot == null) runtimeState = "STARTING";
        }
        try {
            Intent intent = new Intent(context, FileShareService.class);
            boolean accepted = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? context.startForegroundService(intent) != null : context.startService(intent) != null;
            if (!accepted) throw new IllegalStateException("Service not found");
        } catch (RuntimeException t) {
            // A rejected duplicate request must not invalidate a live listener.
            synchronized (serverLifecycleLock) {
                if ((currentInstance == null || currentInstance.pinSnapshot == null)
                        && "STARTING".equals(runtimeState)) runtimeState = "FAILED";
            }
            Log.e(TAG, "start service failed: " + t);
        }
    }

    // ------------------------------------------------------------------
    // M2：PIN 生命周期（仅内存）
    // ------------------------------------------------------------------

    /** 生成 6 位数字 PIN（SecureRandom，字符 0..9） */
    private static char[] newPin() {
        char[] pin = new char[6];
        for (int i = 0; i < pin.length; i++) {
            pin[i] = (char) (48 + PIN_RANDOM.nextInt(10)); // 48 = ASCII 0
        }
        return pin;
    }

    /** UI 只展示已开始监听的 PIN，并返回独立副本。 */
    public static char[] getCurrentPin() {
        synchronized (serverLifecycleLock) {
            FileShareService active = currentInstance;
            if (!"RUNNING".equals(runtimeState) || active == null || active.pinSnapshot == null) return null;
            return active.pinSnapshot.toCharArray();
        }
    }

    /** 仅对已监听的服务原子更换 PIN；未更换时返回 false。 */
    public static boolean rotatePin() {
        synchronized (serverLifecycleLock) {
            FileShareService active = currentInstance;
            if (!"RUNNING".equals(runtimeState) || active == null || active.pinSnapshot == null) return false;
            String nextPin;
            do {
                nextPin = new String(newPin());
            } while (nextPin.equals(active.pinSnapshot));
            active.pinSnapshot = nextPin;
            Log.i(TAG, "PIN rotated");
            return true;
        }
    }

    // ------------------------------------------------------------------
    // 生命周期
    // ------------------------------------------------------------------

    @Override
    public void onCreate() {
        super.onCreate();
        Log.i(TAG, "onCreate");
        final FileShareServer supersededServer;
        synchronized (serverLifecycleLock) {
            FileShareService prev = currentInstance;
            if (prev != null && prev != this && prev.server != null) {
                supersededServer = prev.server;
                prev.server = null;
                prev.pinSnapshot = null;
            } else {
                supersededServer = null;
            }
            destroyed = false;
            currentInstance = this;
            pinSnapshot = new String(newPin());
            runtimeState = "STARTING";
        }

        try {
            createNotificationChannel();
            // 必须尽早调用，避免 Android 8+ 判定为 ANR / 后台服务违规（5 秒规则）
            startForeground(NOTIFICATION_ID, buildNotification());
        } catch (RuntimeException denied) {
            if (supersededServer != null) {
                try { supersededServer.stop(); }
                catch (Throwable failure) { Log.w(TAG, "superseded server.stop failed", failure); }
            }
            publishStartFailure("前台服务启动失败", denied);
            return;
        }

        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "aion:fileshare_transfer");
            wakeLock.setReferenceCounted(false);
            // 不在这里 acquire：只在传输期间持锁（见 TransferCallback）
        }

        // 主线程不阻塞：HTTP 服务绑定端口放到专用后台线程
        startWorker(supersededServer);
    }

    // Only workers take this lock; a rapid re-enable must not bind twice.
    private final Object bindLock = new Object();
    private void startWorker() {
        startWorker(null);
    }

    private void startWorker(final FileShareServer supersededServer) {
        serverThread = new Thread(new Runnable() {
            @Override
            public void run() {
                synchronized (bindLock) { startServerOnBackgroundThread(supersededServer); }
            }
        }, "fileshare-server");
        serverThread.setDaemon(true);
        serverThread.start();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Log.i(TAG, "onStartCommand");
        // 开关被关掉后（或系统 START_STICKY 重建时用户已关闭），不再提供服务
        if (!FileSharePrefs.isEnabled(this)) {
            Log.i(TAG, "fileshare disabled in prefs, stopSelf");
            stopSelf();
            return START_NOT_STICKY;
        }
        // A stop followed by a start can be delivered to the same live instance.
        synchronized (serverLifecycleLock) {
            if (!destroyed && currentInstance == this && pinSnapshot == null
                    && "STARTING".equals(runtimeState) && FileSharePrefs.isEnabled(this)) {
                pinSnapshot = new String(newPin());
                if (server != null) runtimeState = "RUNNING";
                else startWorker(null);
            }
        }
        // 被系统杀死后自动重建；重建时仍要过上面的开关检查
        return START_STICKY;
    }

    /** 后台线程里实例化并启动 HTTP 服务，不能在主线程做 socket 绑定 */
    private void startServerOnBackgroundThread(final FileShareServer supersededServer) {
        if (supersededServer != null) {
            try { supersededServer.stop(); }
            catch (Throwable failure) { Log.w(TAG, "superseded server.stop failed", failure); }
        }
        FileShareServer candidate = null;
        boolean published = false;
        try {
            final FileShareServer.PinProvider pinProvider = new FileShareServer.PinProvider() {
                @Override
                public String getPinSnapshot() {
                    return pinSnapshot;
                }
            };
            synchronized (serverLifecycleLock) {
                if (destroyed || currentInstance != this || pinSnapshot == null || server != null
                        || !"STARTING".equals(runtimeState) || !FileSharePrefs.isEnabled(this)) return;
            }
            // M5：权限即时生效 —— 每次请求 PermissionProvider 都重新读 FileSharePrefs
            FileShareServer.PermissionProvider perm = new FileShareServer.PermissionProvider() {
                @Override
                public boolean browse() {
                    return FileSharePrefs.isBrowse(FileShareService.this);
                }

                @Override
                public boolean download() {
                    return FileSharePrefs.isDownload(FileShareService.this);
                }

                @Override
                public boolean upload() {
                    return FileSharePrefs.isUpload(FileShareService.this);
                }

                @Override
                public boolean delete() {
                    return FileSharePrefs.isDelete(FileShareService.this);
                }

                @Override
                public boolean rename() {
                    return FileSharePrefs.isRename(FileShareService.this);
                }
            };
            FileShareServer.LogSink logSink = new FileShareServer.LogSink() {
                @Override
                public void log(String line) {
                    FileSharePrefs.appendLog(FileShareService.this, line);
                }
            };
            // M7：传输开始/结束回调里申请/释放 WakeLock，finally 保底释放
            FileShareServer.TransferCallback transferCb = new FileShareServer.TransferCallback() {
                @Override
                public void onTransferStart() {
                    acquireWakeLock();
                }

                @Override
                public void onTransferEnd() {
                    releaseWakeLock();
                }
            };

            File root = new File(FileSharePrefs.getRootPath(this));
            candidate = FileShareServer.withPinProvider(root, pinProvider, perm, logSink, transferCb);
            candidate.start(PORT);
            synchronized (serverLifecycleLock) {
                if (destroyed || currentInstance != this || pinSnapshot == null || server != null
                        || !"STARTING".equals(runtimeState) || !FileSharePrefs.isEnabled(this)) return;
                server = candidate;
                published = true;
                runtimeState = "RUNNING";
                Log.i(TAG, "HTTP server started on port " + candidate.getPort());
                appendServiceLog("HTTP 服务已启动，端口 " + PORT);
            }
        } catch (IOException e) {
            publishStartFailure("端口 " + PORT + " 绑定失败", e);
        } catch (Throwable t) {
            publishStartFailure("HTTP 服务启动失败", t);
        } finally {
            if (!published && candidate != null) {
                try { candidate.stop(); }
                catch (Throwable failure) { Log.w(TAG, "candidate.stop failed", failure); }
            }
        }
    }

    private void publishStartFailure(String message, Throwable failure) {
        synchronized (serverLifecycleLock) {
            // A destroyed/superseded worker must not overwrite a newer service's state.
            if (destroyed || currentInstance != this || pinSnapshot == null || server != null
                        || !"STARTING".equals(runtimeState) || !FileSharePrefs.isEnabled(this)) return;
            runtimeState = "FAILED";
            try {
                Log.e(TAG, message + ": " + failure);
                appendServiceLog(message);
            } finally {
                stopSelf();
            }
        }
    }

    /** Diagnostics must never change the service lifecycle result. */
    private void appendServiceLog(String message) {
        try { FileSharePrefs.appendLog(this, message); }
        catch (Throwable ignored) { /* A failed diagnostic must not abort stopSelf(). */ }
    }

    /** M7：仅传输期间持 PARTIAL_WAKE_LOCK，5 分钟超时兜底；每次传输开始刷新超时，引用计数归零才释放。 */
    private synchronized void acquireWakeLock() {
        wakeLockRefCount++;
        if (wakeLock == null) {
            return;
        }
        try {
            wakeLock.acquire(WAKELOCK_TIMEOUT_MS);
            Log.i(TAG, "WakeLock acquired/renewed (refs=" + wakeLockRefCount + ")");
        } catch (Throwable t) {
            Log.w(TAG, "WakeLock acquire failed: " + t);
        }
    }

    /** M7：传输结束必须释放；只有最后一个传输结束（计数归零）才 release。 */
    private synchronized void releaseWakeLock() {
        if (wakeLockRefCount > 0) {
            wakeLockRefCount--;
        }
        if (wakeLockRefCount > 0) {
            return; // 还有其它传输进行中，保持锁。
        }
        if (wakeLock == null) {
            return;
        }
        try {
            if (wakeLock.isHeld()) {
                wakeLock.release();
                Log.i(TAG, "WakeLock released (refs=0)");
            }
        } catch (Throwable t) {
            Log.w(TAG, "WakeLock release failed: " + t);
        } finally {
            if (wakeLock.isHeld()) {
                Log.w(TAG, "WakeLock still held after release");
            }
        }
    }

    @Override
    public void onDestroy() {
        Log.i(TAG, "onDestroy");
        final FileShareServer stopping;
        synchronized (serverLifecycleLock) {
            destroyed = true;
            stopping = server; server = null;
            pinSnapshot = null;
            if (currentInstance == this) {
                currentInstance = null;
                if (!"FAILED".equals(runtimeState)) runtimeState = "STOPPED";
            }
        }
        if (stopping != null) {
            try { stopping.stop(); }
            catch (Throwable failure) { Log.w(TAG, "server.stop failed", failure); }
        }
        // M7：释放 WakeLock（finally 保底）
        try {
            wakeLockRefCount = 0;
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Throwable t) {
            Log.w(TAG, "WakeLock force release failed: " + t);
        } finally {
            wakeLock = null;
        }
        // 移除常驻通知（compileSdk 31 / targetSdk 28 下 stopForeground(true) 是标准写法）
        stopForeground(true);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        // 纯前台服务，不提供绑定
        return null;
    }

    // ------------------------------------------------------------------
    // 通知
    // ------------------------------------------------------------------

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("本地 HTTP 文件管理服务正在运行");
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) {
                manager.createNotificationChannel(channel);
            }
        }
    }

    private Notification buildNotification() {
        PendingIntent contentIntent = buildLaunchIntent();
        // 使用系统内置图标，避免引入第三方库或新增资源文件
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder builder = new Notification.Builder(this, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.ic_menu_save)
                    .setContentTitle("文件管理")
                    .setContentText("本地文件管理服务运行中 · 端口 " + PORT)
                    .setOngoing(true)
                    .setCategory(Notification.CATEGORY_SERVICE);
            if (contentIntent != null) {
                builder.setContentIntent(contentIntent);
            }
            return builder.build();
        }
        // API 24/25 兼容分支（该构造器在较新 API 上已废弃，但 compileSdk 31 仍可编译）
        Notification.Builder builder = new Notification.Builder(this)
                .setSmallIcon(android.R.drawable.ic_menu_save)
                .setContentTitle("文件管理")
                .setContentText("本地文件管理服务运行中 · 端口 " + PORT)
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_SERVICE);
        if (contentIntent != null) {
            builder.setContentIntent(contentIntent);
        }
        return builder.build();
    }

    /** 点通知回到 App 主界面（不直接引用 MainActivity 类，避免跨模块耦合） */
    private PendingIntent buildLaunchIntent() {
        try {
            Intent launch = getPackageManager().getLaunchIntentForPackage(getPackageName());
            if (launch == null) {
                return null;
            }
            // FLAG_IMMUTABLE 自 API 23 起可用，minSdk 24 可放心直接用（仿 BackKeyService）
            return PendingIntent.getActivity(this, 0, launch,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        } catch (Throwable t) {
            Log.w(TAG, "build launch intent failed: " + t);
            return null;
        }
    }
}
