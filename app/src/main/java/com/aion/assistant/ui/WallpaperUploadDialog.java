package com.aion.assistant.ui;

import android.app.Dialog;
import android.content.Context;
import android.content.DialogInterface;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import com.aion.assistant.fileshare.FileSharePrefs;
import com.aion.assistant.fileshare.FileShareServer;
import com.aion.assistant.fileshare.FileShareService;

import java.util.List;

/** 壁纸「手机传图」弹窗：开启文件共享并实时显示网页登录账号与 6 位 PIN。 */
final class WallpaperUploadDialog {
    private WallpaperUploadDialog() {}

    static void show(final Context ctx, final Runnable onDone) {
        if (ctx instanceof android.app.Activity && ((android.app.Activity) ctx).isFinishing()) return;
        final Context app = ctx.getApplicationContext();
        FileSharePrefs.setBrowse(app, true);
        FileSharePrefs.setUpload(app, true);
        if (!"RUNNING".equals(FileShareService.getRuntimeState())) {
            FileSharePrefs.setEnabled(app, true);
            FileShareService.start(app);
        }

        final ImmersiveBaseActivity host = ctx instanceof ImmersiveBaseActivity
                ? (ImmersiveBaseActivity) ctx : null;
        final androidx.appcompat.app.AlertDialog.Builder builder = host != null
                ? host.appCompatImmersiveBuilder()
                : new androidx.appcompat.app.AlertDialog.Builder(ctx);
        builder.setTitle("手机传图，更换壁纸");

        final StringBuilder addr = new StringBuilder();
        final List<String> ips = java.util.Arrays.asList(FileShareServer.listCandidateIPs());
        if (ips != null) {
            for (final String ip : ips) {
                if (ip != null && !ip.trim().isEmpty()) {
                    if (addr.length() > 0) addr.append('\n');
                    addr.append("http://").append(ip.trim()).append(":8088");
                }
            }
        }
        final String addresses = addr.length() > 0
                ? addr.toString() : "未检测到可用 IP，请先让手机与车机连接同一热点 / Wi-Fi";

        final android.widget.LinearLayout box = new android.widget.LinearLayout(ctx);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        final int pad = (int) (16 * ctx.getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad / 2, pad, pad / 2);

        final android.widget.TextView addrView = new android.widget.TextView(ctx);
        addrView.setTextSize(15f);
        addrView.setTextIsSelectable(true);
        addrView.setText("访问地址（点击可复制）：\n" + addresses);

        final android.widget.TextView accountView = new android.widget.TextView(ctx);
        accountView.setTextSize(15f);
        accountView.setText("弹窗登录账号：aion（固定）");

        final android.widget.TextView pinView = new android.widget.TextView(ctx);
        pinView.setTextSize(15f);
        pinView.setTextIsSelectable(true);

        final android.widget.TextView guide = new android.widget.TextView(ctx);
        guide.setTextSize(14f);
        guide.setText("1. 手机与车机连同一热点\n"
                + "2. 手机浏览器打开上方地址，账号填 aion、密码填 6 位 PIN\n"
                + "3. 选图片 / MP4 点上传，传完点下方「传完了，去选壁纸」");

        box.addView(addrView);
        box.addView(accountView);
        box.addView(pinView);
        box.addView(guide);
        builder.setView(box);

        builder.setPositiveButton("传完了，去选壁纸", new DialogInterface.OnClickListener() {
            @Override public void onClick(DialogInterface dialog, int which) {
                if (onDone != null) onDone.run();
            }
        });
        builder.setNeutralButton("停止传图服务", new DialogInterface.OnClickListener() {
            @Override public void onClick(DialogInterface dialog, int which) {
                FileSharePrefs.setEnabled(app, false);
                FileShareService.stop(app);
                Toast.makeText(ctx, "已停止传图服务", Toast.LENGTH_SHORT).show();
            }
        });
        builder.setNegativeButton("关闭", null);

        final Dialog dialog = builder.create();
        final Handler handler = new Handler(Looper.getMainLooper());
        final Runnable tick = new Runnable() {
            @Override public void run() {
                final String state = FileShareService.getRuntimeState();
                if ("RUNNING".equals(state)) {
                    final char[] pinChars = FileShareService.getCurrentPin();
                    final String pin = pinChars == null ? "" : new String(pinChars);
                    pinView.setText("弹窗登录密码（6 位 PIN）："
                            + (pin == null || pin.isEmpty() ? "正在启动，请稍候…" : pin));
                } else if ("FAILED".equals(state)) {
                    pinView.setText("弹窗登录密码（6 位 PIN）：启动失败，请重试");
                } else {
                    pinView.setText("弹窗登录密码（6 位 PIN）：正在启动，请稍候…");
                }
                handler.postDelayed(this, 1000L);
            }
        };
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override public void onDismiss(DialogInterface d) {
                handler.removeCallbacks(tick);
            }
        });
        if (host != null) host.showDialogImmersive(dialog);
        else dialog.show();
        tick.run();
    }
}
