package com.aion.assistant.store;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInstaller;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

import java.security.MessageDigest;
import java.util.Locale;

/**
 * APK 安装封装（1.0 商店预留模块）：
 *
 * 核心机制与安全护栏：
 * 1. 强制要求 HTTPS 链接与 64 位 SHA-256 校验值，下载后先校验完整性再进入安装会话；
 * 2. 使用系统 PackageInstaller 会话（createSession → openSession → openWrite → fsync → commit）；
 * 3. API 31+ 使用显式包名 + FLAG_MUTABLE PendingIntent 以便系统附加安装结果 extra；
 * 4. 正确处理 STATUS_PENDING_USER_ACTION（拉起系统确认界面），并在异常路径释放接收器与会话。
 */
public class AppInstaller {

    /** 安装结果回调，所有回调均切回主线程。 */
    public interface InstallCallback {
        void onSuccess(AppInfo app);

        void onFailure(AppInfo app, String message);
    }

    private static final int BUFFER_SIZE = 8192;

    /**
     * 从内置清单给出的 HTTPS URL 下载 APK，校验 SHA-256 后安装。
     * 非阻塞：立即返回，下载与安装过程在后台线程执行。
     */
    public void installFromUrl(Context context, AppInfo app, InstallCallback callback) {
        final Context appContext = context.getApplicationContext();
        if (app == null) {
            postFailure(callback, null, "应用信息为空");
            return;
        }
        final String rawUrl = app.getUrl() == null ? "" : app.getUrl().trim();
        if (rawUrl.isEmpty()) {
            postFailure(callback, app, "该应用没有配置下载地址");
            return;
        }
        if (!rawUrl.toLowerCase(Locale.ROOT).startsWith("https://")) {
            postFailure(callback, app, "安全限制：仅允许 HTTPS 下载地址");
            return;
        }
        final String expectedSha256 = app.getSha256() == null ? "" : app.getSha256().trim().toLowerCase(Locale.ROOT);
        if (!expectedSha256.matches("[0-9a-f]{64}")) {
            postFailure(callback, app, "安全限制：缺少有效的 SHA-256 校验值，已拒绝安装");
            return;
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && !appContext.getPackageManager().canRequestPackageInstalls()) {
            postFailure(callback, app,
                    "缺少安装权限。"
                            + "请在系统设置中允许助手安装未知来源应用，"
                            + "如无此选项，请联系车机服务方。");
            return;
        }

        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                File apk = null;
                PackageInstaller.Session session = null;
                InstallResultReceiver receiver = null;
                try {
                    // 第一步：下载 APK 到应用私有缓存目录，并校验 SHA-256。
                    apk = downloadAndVerifyApk(appContext, rawUrl, expectedSha256);

                    // 第二步：创建 PackageInstaller 会话并写入 APK 字节流。
                    PackageInstaller installer = appContext.getPackageManager().getPackageInstaller();
                    PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                            PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                    params.setAppLabel(app.getName());
                    params.setSize(apk.length());
                    int sessionId = installer.createSession(params);
                    session = installer.openSession(sessionId);

                    OutputStream out = session.openWrite("base.apk", 0, -1);
                    try {
                        writeFileToStream(apk, out);
                        session.fsync(out);
                    } finally {
                        out.close();
                    }

                    // 第三步：注册一次性广播接收安装结果，再用 commit 提交会话。
                    String action = appContext.getPackageName()
                            + ".store.INSTALL_RESULT_" + sessionId + "_" + System.nanoTime();
                    receiver = new InstallResultReceiver(action, app, callback, appContext);
                    receiver.register();

                    Intent base = new Intent(action);
                    base.setPackage(appContext.getPackageName());
                    int piFlags = PendingIntent.FLAG_UPDATE_CURRENT
                            | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
                    PendingIntent pending = PendingIntent.getBroadcast(
                            appContext, sessionId, base, piFlags);
                    session.commit(pending.getIntentSender());
                    session = null;
                    receiver = null; // 交由系统广播或超时自动注销
                } catch (Exception e) {
                    if (receiver != null) {
                        receiver.cancel();
                    }
                    if (session != null) {
                        try {
                            session.abandon();
                        } catch (Exception ignored) {
                        }
                    }
                    postFailure(callback, app, "安装失败：" + e.getMessage());
                } finally {
                    if (apk != null && apk.exists()) {
                        if (!apk.delete()) {
                            apk.deleteOnExit();
                        }
                    }
                }
            }
        }, "aion-store-install");
        worker.setDaemon(true);
        worker.start();
    }

    /** 用 HttpURLConnection 下载 APK（仅 HTTPS）并边下边算 SHA-256，校验不通过立即删除临时文件。 */
    private File downloadAndVerifyApk(Context context, String urlString, String expectedSha256) throws IOException {
        HttpURLConnection connection = null;
        InputStream in = null;
        FileOutputStream out = null;
        File temp = null;
        try {
            URL url = new URL(urlString);
            if (!"https".equalsIgnoreCase(url.getProtocol())) {
                throw new IOException("仅允许 HTTPS 协议");
            }
            connection = (HttpURLConnection) url.openConnection();
            connection.setInstanceFollowRedirects(false); // 手动校验跳转，防止降级为明文 HTTP
            connection.setConnectTimeout(15000);
            connection.setReadTimeout(30000);
            connection.setRequestMethod("GET");
            int redirects = 0;
            int code = connection.getResponseCode();
            while ((code == HttpURLConnection.HTTP_MOVED_TEMP
                    || code == HttpURLConnection.HTTP_MOVED_PERM
                    || code == HttpURLConnection.HTTP_SEE_OTHER
                    || code == 307 || code == 308) && redirects < 5) {
                String loc = connection.getHeaderField("Location");
                connection.disconnect();
                if (loc == null || loc.trim().isEmpty()) {
                    throw new IOException("无效重定向地址");
                }
                URL next = new URL(url, loc.trim());
                if (!"https".equalsIgnoreCase(next.getProtocol())) {
                    throw new IOException("拒绝降级重定向到非 HTTPS 地址");
                }
                url = next;
                connection = (HttpURLConnection) url.openConnection();
                connection.setInstanceFollowRedirects(false);
                connection.setConnectTimeout(15000);
                connection.setReadTimeout(30000);
                connection.setRequestMethod("GET");
                code = connection.getResponseCode();
                redirects++;
            }
            if (code < 200 || code >= 300) {
                throw new IOException("HTTP " + code);
            }

            String baseName = "store_" + System.currentTimeMillis() + ".apk";
            temp = new File(context.getCacheDir(), baseName);
            MessageDigest md;
            try {
                md = MessageDigest.getInstance("SHA-256");
            } catch (Exception e) {
                throw new IOException("系统不支持 SHA-256", e);
            }
            in = new BufferedInputStream(connection.getInputStream(), BUFFER_SIZE);
            out = new FileOutputStream(temp);
            byte[] buffer = new byte[BUFFER_SIZE];
            int len;
            while ((len = in.read(buffer)) != -1) {
                md.update(buffer, 0, len);
                out.write(buffer, 0, len);
            }
            out.flush();
            if (temp.length() == 0) {
                throw new IOException("下载内容为空");
            }
            String actualSha256 = toHex(md.digest());
            if (!MessageDigest.isEqual(
                    expectedSha256.getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                    actualSha256.getBytes(java.nio.charset.StandardCharsets.US_ASCII))) {
                throw new IOException("安装包 SHA-256 校验失败，已中止安装");
            }
            return temp;
        } catch (IOException e) {
            if (temp != null && temp.exists()) {
                temp.delete();
            }
            throw e;
        } finally {
            if (out != null) {
                try {
                    out.close();
                } catch (IOException ignored) {
                }
            }
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                }
            }
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private static String toHex(byte[] bytes) {
        char[] hex = "0123456789abcdef".toCharArray();
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = hex[v >>> 4];
            out[i * 2 + 1] = hex[v & 0x0F];
        }
        return new String(out);
    }

    /** 把临时 APK 文件内容写进 PackageInstaller 会话的输出流。 */
    private void writeFileToStream(File file, OutputStream out) throws IOException {
        InputStream in = new java.io.BufferedInputStream(new java.io.FileInputStream(file), BUFFER_SIZE);
        try {
            byte[] buffer = new byte[BUFFER_SIZE];
            int len;
            while ((len = in.read(buffer)) != -1) {
                out.write(buffer, 0, len);
            }
            out.flush();
        } finally {
            in.close();
        }
    }

    /**
     * 备用引导：打开系统“安装未知应用”设置页（需要在 UI 线程调用）。
     */
    public void openUnknownSourcesSettings(Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent intent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + context.getPackageName()));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
        }
    }

    /** 把失败结果切回主线程回调。 */
    private void postFailure(final InstallCallback callback, final AppInfo app, final String message) {
        if (callback == null) {
            return;
        }
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                callback.onFailure(app, message);
            }
        });
    }

    /**
     * 接收系统安装结果的一次性广播（动态注册，带 60 秒超时保护）。
     */
    private static class InstallResultReceiver extends BroadcastReceiver {
        private static final long RESULT_TIMEOUT_MS = 60_000L;

        private final AppInfo mApp;
        private final InstallCallback mCallback;
        private final Context mContext;
        private final String mAction;
        private final Handler mMainHandler;
        private final Runnable mTimeoutRunnable;
        private volatile boolean mFinished;
        private volatile boolean mRegistered;

        InstallResultReceiver(String action, AppInfo app, InstallCallback callback, Context context) {
            mAction = action;
            mApp = app;
            mCallback = callback;
            mContext = context;
            mMainHandler = new Handler(Looper.getMainLooper());
            mTimeoutRunnable = new Runnable() {
                @Override
                public void run() {
                    if (mFinished) {
                        return;
                    }
                    finish();
                    postFailure(mCallback, mApp,
                            "安装结果超时（" + (RESULT_TIMEOUT_MS / 1000)
                                    + " 秒内未收到系统回调），请检查安装权限后重试");
                }
            };
        }

        void register() {
            mContext.registerReceiver(this, new IntentFilter(mAction));
            mRegistered = true;
            mMainHandler.postDelayed(mTimeoutRunnable, RESULT_TIMEOUT_MS);
        }

        void cancel() {
            finish();
        }

        private void finish() {
            mFinished = true;
            mMainHandler.removeCallbacks(mTimeoutRunnable);
            if (mRegistered) {
                mRegistered = false;
                try {
                    mContext.unregisterReceiver(this);
                } catch (IllegalArgumentException ignored) {
                }
            }
        }

        @Override
        public void onReceive(Context context, Intent intent) {
            if (mFinished || intent == null) {
                return;
            }
            int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS,
                    PackageInstaller.STATUS_FAILURE);
            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
                if (confirm != null) {
                    try {
                        confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        mContext.startActivity(confirm);
                        return; // 等待用户确认后的最终结果广播
                    } catch (Exception e) {
                        finish();
                        postFailure(mCallback, mApp, "无法拉起系统安装确认页：" + e.getMessage());
                        return;
                    }
                }
            }
            finish();
            if (status == PackageInstaller.STATUS_SUCCESS) {
                if (mCallback != null) {
                    mMainHandler.post(() -> mCallback.onSuccess(mApp));
                }
            } else {
                String message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
                if (message == null || message.isEmpty()) {
                    message = "安装失败，状态码 " + status;
                }
                postFailure(mCallback, mApp, message);
            }
        }

        private void postFailure(final InstallCallback callback, final AppInfo app, final String message) {
            if (callback == null) {
                return;
            }
            mMainHandler.post(new Runnable() {
                @Override
                public void run() {
                    callback.onFailure(app, message);
                }
            });
        }
    }
}
