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

/**
 * APK 安装封装：不依赖服务器接口、不需要代理劫持。
 *
 * 核心机制：
 * 1. 清单里的 url 指向内置 APK 直链，HttpURLConnection 直接下载到应用缓存目录；
 * 2. 使用系统 PackageInstaller 会话（createSession → openSession → openWrite
 *    → fsync → commit）流式安装，等同于 adb shell cmd package install-create/write/commit；
 * 3. Android 8.0（API 26）起安装未知来源应用需要 REQUEST_INSTALL_PACKAGES 权限，
 *    安装前用 canRequestPackageInstalls() 检查，未授权时给出跳转设置的引导；
 * 4. 下载属于网络 IO，放在独立线程执行，结果通过主线程 Handler 回调 UI。
 *
 * 注意：本类不修改 AndroidManifest，也不需要任何新增权限声明
 * （REQUEST_INSTALL_PACKAGES 是运行时“未知来源”开关，由系统设置页授予）。
 */
public class AppInstaller {

    /** 安装结果回调，所有回调均切回主线程。 */
    public interface InstallCallback {
        void onSuccess(AppInfo app);

        void onFailure(AppInfo app, String message);
    }

    private static final int BUFFER_SIZE = 8192;

    /**
     * 从内置清单给出的 URL 下载 APK 并安装。
     * 非阻塞：立即返回，下载与安装过程在后台线程执行。
     */
    public void installFromUrl(Context context, AppInfo app, InstallCallback callback) {
        final Context appContext = context.getApplicationContext();
        if (app == null) {
            postFailure(callback, null, "应用信息为空");
            return;
        }
        if (app.getUrl() == null || app.getUrl().trim().isEmpty()) {
            postFailure(callback, app, "该应用没有内置下载地址");
            return;
        }

        // Android 8+ 未知来源安装开关：未打开时系统会在 commit 阶段直接拒绝，
        // 这里提前检查并提示用户去设置页授权，避免毫无意义的下载。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && !appContext.getPackageManager().canRequestPackageInstalls()) {
            postFailure(callback, app, "请先允许本应用安装未知来源应用（REQUEST_INSTALL_PACKAGES）");
            return;
        }

        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                File apk = null;
                PackageInstaller.Session session = null;
                try {
                    // 第一步：下载 APK 到应用私有缓存目录（不写外部存储，无需存储权限）。
                    apk = downloadApk(appContext, app.getUrl());

                    // 第二步：创建 PackageInstaller 会话并写入 APK 字节流。
                    PackageInstaller installer = appContext.getPackageManager().getPackageInstaller();
                    PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                            PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                    params.setAppLabel(app.getName()); // 安装确认界面显示的应用名
                    params.setSize(apk.length());      // 让系统预留空间并做基本校验
                    int sessionId = installer.createSession(params);
                    session = installer.openSession(sessionId);

                    // openWrite 的 (name, sizeBytes, offset) 重载是 API 28 才加入的；
                    // 这里用兼容 minSdk 24 的旧重载 (name, offset, length)，length=-1 表示未知长度。
                    OutputStream out = session.openWrite("base.apk", 0, -1);
                    writeFileToStream(apk, out);
                    session.fsync(out);   // 确保数据落盘后再提交
                    out.close();

                    // 第三步：注册一次性广播接收安装结果，再用 commit 提交会话。
                    // 由于不能改 AndroidManifest，这里在代码里动态注册接收器。
                    String action = "com.aion.assistant.store.INSTALL_RESULT_" + sessionId;
                    InstallResultReceiver receiver =
                            new InstallResultReceiver(action, app, callback, appContext);
                    appContext.registerReceiver(receiver, new IntentFilter(action));

                    Intent base = new Intent(action);
                    base.setPackage(appContext.getPackageName());
                    PendingIntent pending = PendingIntent.getBroadcast(
                            appContext, sessionId, base, PendingIntent.FLAG_UPDATE_CURRENT);
                    session.commit(pending.getIntentSender());
                    session = null; // 提交后会话所有权交给系统，不能再 abandon
                } catch (Exception e) {
                    // 下载失败、会话创建失败、写流失败都要放弃会话，避免残留垃圾。
                    if (session != null) {
                        try {
                            session.abandon();
                        } catch (Exception ignored) {
                            // 放弃失败不影响错误回调
                        }
                    }
                    postFailure(callback, app, "安装失败：" + e.getMessage());
                } finally {
                    if (apk != null && apk.exists()) {
                        // commit 前数据已写入会话，临时文件可以安全删除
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

    /** 用 HttpURLConnection 下载 APK，返回缓存目录下的临时文件。 */
    private File downloadApk(Context context, String urlString) throws IOException {
        HttpURLConnection connection = null;
        InputStream in = null;
        FileOutputStream out = null;
        File temp = null;
        try {
            URL url = new URL(urlString);
            connection = (HttpURLConnection) url.openConnection();
            connection.setInstanceFollowRedirects(true); // 直链常会 302 到 CDN
            connection.setConnectTimeout(15000);
            connection.setReadTimeout(30000);
            connection.setRequestMethod("GET");
            int code = connection.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new IOException("HTTP " + code);
            }

            // 文件名带时间戳，避免并发安装互相覆盖
            String baseName = "store_" + System.currentTimeMillis() + ".apk";
            temp = new File(context.getCacheDir(), baseName);
            in = new BufferedInputStream(connection.getInputStream(), BUFFER_SIZE);
            out = new FileOutputStream(temp);
            byte[] buffer = new byte[BUFFER_SIZE];
            int len;
            while ((len = in.read(buffer)) != -1) {
                out.write(buffer, 0, len);
            }
            out.flush();
            if (temp.length() == 0) {
                throw new IOException("下载内容为空");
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
                    // 忽略关闭异常
                }
            }
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                    // 忽略关闭异常
                }
            }
            if (connection != null) {
                connection.disconnect();
            }
        }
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

    /** 打开系统“安装未知应用”设置页（需要在 UI 线程调用）。 */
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

    /** 接收系统安装结果的一次性广播（动态注册，不需要在 Manifest 声明）。 */
    private static class InstallResultReceiver extends BroadcastReceiver {
        private final AppInfo mApp;
        private final InstallCallback mCallback;
        private final Context mContext;
        private final String mAction;
        private boolean mReceived;

        InstallResultReceiver(String action, AppInfo app, InstallCallback callback, Context context) {
            mAction = action;
            mApp = app;
            mCallback = callback;
            mContext = context;
        }

        @Override
        public void onReceive(Context context, Intent intent) {
            if (mReceived) {
                return;
            }
            mReceived = true;
            try {
                mContext.unregisterReceiver(this);
            } catch (IllegalArgumentException ignored) {
                // 已经注销则忽略
            }

            int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS,
                    PackageInstaller.STATUS_FAILURE);
            if (status == PackageInstaller.STATUS_SUCCESS) {
                if (mCallback != null) {
                    mCallback.onSuccess(mApp);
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
            new Handler(Looper.getMainLooper()).post(new Runnable() {
                @Override
                public void run() {
                    callback.onFailure(app, message);
                }
            });
        }
    }
}
