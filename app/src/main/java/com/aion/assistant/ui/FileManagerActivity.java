package com.aion.assistant.ui;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Bundle;
import android.view.View;
import android.util.TypedValue;
import android.view.ViewGroup;
import android.graphics.drawable.GradientDrawable;
import androidx.appcompat.widget.SwitchCompat;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.aion.assistant.R;
import com.aion.assistant.fileshare.FileSharePrefs;
import com.aion.assistant.fileshare.FileShareServer;
import com.aion.assistant.fileshare.FileShareService;

import org.json.JSONArray;

/**
 * C1 本地 HTTP 文件管理设置页。
 *
 * <p>只负责 UI：读写 {@link FileSharePrefs} 并调用 {@link FileShareService} 的
 * start / stop / rotatePin，服务逻辑与 HTTP 服务均不在此类。所有状态由
 * {@link #refresh()} 统一从 pref 与 service 读回显示。</p>
 */
public class FileManagerActivity extends ImmersiveBaseActivity {
    private final android.os.Handler serviceStateHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable serviceStateRefresh = new Runnable() {
        @Override public void run() {
            updateServiceStatus();
            serviceStateHandler.postDelayed(this, 1000L);
        }
    };

    @Override protected void onPause() {
        serviceStateHandler.removeCallbacks(serviceStateRefresh);
        super.onPause();
    }

    private void updateServiceStatus() {
        boolean desired = FileSharePrefs.isEnabled(this);
        String state = FileShareService.getRuntimeState();
        boolean listening = desired && "RUNNING".equals(state);
        String label = !desired ? "未启用"
                : listening ? "已监听（端口 " + HTTP_PORT + "）"
                : "FAILED".equals(state) ? "启动失败，请关闭后重试"
                : "正在启动，尚未确认监听";
        String statusText = "当前：" + label;
        if (!android.text.TextUtils.equals(tvServiceState.getText(), statusText))
            tvServiceState.setText(statusText);
        char[] pin = listening ? FileShareService.getCurrentPin() : null;
        String pinText = pin != null ? new String(pin) : "不可用";
        if (!android.text.TextUtils.equals(tvPin.getText(), pinText)) tvPin.setText(pinText);
        rotatePinButton.setEnabled(pin != null);
        rotatePinButton.setAlpha(pin != null ? 1f : 0.5f);
    }

    /** HTTP 服务端口，复用 FileShareService.PORT。 */
    private static final int HTTP_PORT = FileShareService.PORT;
    /** 日志最多显示的行数。 */
    private static final int MAX_LOG_LINES = 20;

    private static final int PERM_BROWSE = 0;
    private static final int PERM_DOWNLOAD = 1;
    private static final int PERM_UPLOAD = 2;
    private static final int PERM_DELETE = 3;
    private static final int PERM_RENAME = 4;

    private SwitchCompat swServiceEnabled;
    private TextView tvServiceState;
    private TextView tvPin;
    private View rotatePinButton;
    private LinearLayout llUrls;
    private SwitchCompat swBrowse;
    private SwitchCompat swDownload;
    private SwitchCompat swUpload;
    private SwitchCompat swDelete;
    private SwitchCompat swRename;
    private TextView tvRootPath;
    private TextView tvLog;

    private final java.util.Map<SwitchCompat, TextView> stateLabels = new java.util.HashMap<>();

    /** 程序化 setChecked 时屏蔽监听，避免 refresh() 反向触发写 pref / 弹窗。 */
    private boolean updatingUi = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_file_manager);

        swServiceEnabled = findViewById(R.id.sw_service_enabled);
        tvServiceState = findViewById(R.id.tv_service_state);
        tvPin = findViewById(R.id.tv_pin);
        llUrls = findViewById(R.id.ll_urls);
        swBrowse = findViewById(R.id.sw_browse);
        swDownload = findViewById(R.id.sw_download);
        swUpload = findViewById(R.id.sw_upload);
        swDelete = findViewById(R.id.sw_delete);
        swRename = findViewById(R.id.sw_rename);
        tvRootPath = findViewById(R.id.tv_root_path);
        tvLog = findViewById(R.id.tv_log);

        stateLabels.put(swServiceEnabled, (TextView) findViewById(R.id.tv_state_service_enabled));
        stateLabels.put(swBrowse, (TextView) findViewById(R.id.tv_state_browse));
        stateLabels.put(swDownload, (TextView) findViewById(R.id.tv_state_download));
        stateLabels.put(swUpload, (TextView) findViewById(R.id.tv_state_upload));
        stateLabels.put(swDelete, (TextView) findViewById(R.id.tv_state_delete));
        stateLabels.put(swRename, (TextView) findViewById(R.id.tv_state_rename));
        bindListeners();
        refresh();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Poll actual service state only while visible; desired preference is not readiness.
        refresh();
        serviceStateHandler.removeCallbacks(serviceStateRefresh);
        serviceStateHandler.post(serviceStateRefresh);
    }

    /** 整行可点：开关所在行点击即切换，触控区远大于开关本身。 */
    private void bindRowToggle(final SwitchCompat sw) {
        View parent = (View) sw.getParent();
        if (parent == null) return;
        parent.setClickable(true);
        parent.setFocusable(true);
        android.util.TypedValue fg = new android.util.TypedValue();
        if (getTheme().resolveAttribute(android.R.attr.selectableItemBackground, fg, true)) {
            parent.setForeground(getDrawable(fg.resourceId));
        }
        parent.setMinimumHeight(dp(64));
        parent.setOnClickListener(v -> sw.setChecked(!sw.isChecked()));
    }

    private void bindListeners() {
        bindRowToggle(swServiceEnabled);
        bindRowToggle(swBrowse);
        bindRowToggle(swDownload);
        bindRowToggle(swUpload);
        bindRowToggle(swDelete);
        bindRowToggle(swRename);
        findViewById(R.id.tv_back).setOnClickListener(v -> finish());

        swServiceEnabled.setOnCheckedChangeListener(
                (button, checked) -> onServiceToggle(checked));

        rotatePinButton = findViewById(R.id.btn_rotate_pin);
        rotatePinButton.setOnClickListener(v -> {
            boolean changed = FileShareService.rotatePin();
            refresh();
            toast(changed ? "PIN 已更换" : "服务尚未启动，无法更换 PIN");
        });

        bindPermission(swBrowse, PERM_BROWSE);
        bindPermission(swDownload, PERM_DOWNLOAD);
        bindPermission(swUpload, PERM_UPLOAD);
        bindPermission(swDelete, PERM_DELETE);
        bindPermission(swRename, PERM_RENAME);

        findViewById(R.id.btn_clear_log).setOnClickListener(v -> confirmClearLog());
    }

    /** 统一刷新：pref → 开关，service → PIN，网卡 → 地址，pref → 根目录与日志。 */
    private void refresh() {
        boolean enabled = FileSharePrefs.isEnabled(this);
        setCheckedQuietly(swServiceEnabled, enabled);
        updateServiceStatus();

        refreshUrls();

        setCheckedQuietly(swBrowse, FileSharePrefs.isBrowse(this));
        setCheckedQuietly(swDownload, FileSharePrefs.isDownload(this));
        setCheckedQuietly(swUpload, FileSharePrefs.isUpload(this));
        setCheckedQuietly(swDelete, FileSharePrefs.isDelete(this));
        setCheckedQuietly(swRename, FileSharePrefs.isRename(this));

        String root = FileSharePrefs.getRootPath(this);
        tvRootPath.setText(root == null ? "" : root);

        tvLog.setText(formatLog(FileSharePrefs.getLog(this)));
    }

    /** 地址列表：每个候选 IP 一行 http://ip:8088，点击或长按复制到剪贴板。 */
    private void refreshUrls() {
        llUrls.removeAllViews();
        String[] ips = FileShareServer.listCandidateIPs();
        if (ips == null || ips.length == 0) {
            TextView empty = new TextView(this);
            empty.setText("未检测到可用网络地址，请连接 Wi-Fi 或局域网后重试");
            empty.setTextColor(ThemeManager.palette(this).sub);
            empty.setTextSize(17f);
            llUrls.addView(empty);
            return;
        }
        for (String ip : ips) {
            if (ip == null || ip.trim().isEmpty()) {
                continue;
            }
            final String url = "http://" + ip.trim() + ":" + HTTP_PORT;
            TextView row = new TextView(this);
            row.setText(url);
            ThemeManager.Palette pal = ThemeManager.palette(this);
            row.setTextColor(pal.accent);
            row.setTextSize(19f);
            GradientDrawable card = new GradientDrawable();
            card.setColor(pal.card);
            card.setCornerRadius(dp(16));
            card.setStroke(Math.max(1, dp(1)), pal.divider);
            row.setBackground(card);
            row.setMinimumHeight(dp(56));
            row.setGravity(android.view.Gravity.CENTER_VERTICAL);
            row.setClickable(true);
            row.setFocusable(true);
            TypedValue fg = new TypedValue();
            if (getTheme().resolveAttribute(android.R.attr.selectableItemBackground, fg, true)) {
                row.setForeground(getDrawable(fg.resourceId));
            }
            int pad = dp(16);
            row.setPadding(pad, pad, pad, pad);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(8);
            row.setLayoutParams(lp);
            row.setOnClickListener(v -> copyUrl(url));
            row.setOnLongClickListener(v -> {
                copyUrl(url);
                return true;
            });
            llUrls.addView(row);
        }
    }

    /** 复制访问地址到剪贴板。 */
    private void copyUrl(String url) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("Aion 文件管理地址", url));
        }
        toast("已复制：" + url);
    }

    /** 总开关：开启直接生效；关闭做二次确认，取消时把开关还原。 */
    private void onServiceToggle(boolean checked) {
        if (updatingUi) {
            return;
        }
        if (checked) {
            if (!FileSharePrefs.isLanNoticeAcked(this)) {
                immersiveBuilder()
                        .setTitle("局域网传输安全提示")
                        .setMessage("本地文件管理采用明文 HTTP 协议（需 6 位随机 PIN 访问），仅建议在个人手机热点或可信车内局域网下使用。\n\n切勿在公共 Wi-Fi 下长期开启；用完请及时关闭。")
                        .setNegativeButton("取消", (d, w) -> {
                            setCheckedQuietly(swServiceEnabled, false);
                            updateServiceStatus();
                        })
                        .setPositiveButton("我知道了，开启", (d, w) -> {
                            FileSharePrefs.setLanNoticeAcked(this);
                            FileSharePrefs.setEnabled(this, true);
                            FileShareService.start(this);
                            refresh();
                            toast("启动请求已发送，请以监听状态为准");
                        })
                        .setOnCancelListener(d -> {
                            setCheckedQuietly(swServiceEnabled, false);
                            updateServiceStatus();
                        })
                        .show();
                return;
            }
            FileSharePrefs.setEnabled(this, true);
            FileShareService.start(this);
            refresh();
            toast("启动请求已发送，请以监听状态为准");
            return;
        }
        immersiveBuilder()
                .setTitle("关闭本地 HTTP 服务")
                .setMessage("关闭后局域网设备将无法再打开共享页面，确定继续？")
                .setPositiveButton("关闭服务", (d, w) -> {
                    FileSharePrefs.setEnabled(this, false);
                    FileShareService.stop(this);
                    refresh();
                    toast("本地 HTTP 服务已关闭");
                })
                .setNegativeButton("取消", (d, w) -> {
                    setCheckedQuietly(swServiceEnabled, true);
                    updateServiceStatus();
                })
                .show();
    }

    /** 绑定一个权限开关；底层每个请求都读 pref，这里写入即生效。 */
    private void bindPermission(final SwitchCompat box, final int which) {
        box.setOnCheckedChangeListener((button, checked) -> {
            if (updatingUi) {
                return;
            }
            applyPermission(which, checked);
            updateStateLabel(box, checked);
            toast("已生效");
        });
    }

    private void applyPermission(int which, boolean checked) {
        switch (which) {
            case PERM_BROWSE:
                FileSharePrefs.setBrowse(this, checked);
                break;
            case PERM_DOWNLOAD:
                FileSharePrefs.setDownload(this, checked);
                break;
            case PERM_UPLOAD:
                FileSharePrefs.setUpload(this, checked);
                break;
            case PERM_DELETE:
                FileSharePrefs.setDelete(this, checked);
                break;
            case PERM_RENAME:
                FileSharePrefs.setRename(this, checked);
                break;
            default:
                break;
        }
    }

    /** 清空日志二次确认。 */
    private void confirmClearLog() {
        immersiveBuilder()
                .setTitle("清空访问日志")
                .setMessage("确定清空全部访问记录？此操作不可恢复。")
                .setPositiveButton("清空", (d, w) -> {
                    FileSharePrefs.clearLog(this);
                    refresh();
                    toast("日志已清空");
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void setCheckedQuietly(SwitchCompat box, boolean checked) {
        updatingUi = true;
        box.setChecked(checked);
        updatingUi = false;
        updateStateLabel(box, checked);
    }

    private void updateStateLabel(SwitchCompat box, boolean checked) {
        TextView label = stateLabels.get(box);
        if (label == null) return;
        label.setText(checked ? "已开启" : "已关闭");
        label.setTextColor(checked ? ThemeManager.palette(this).accent
                : ThemeManager.palette(this).sub);
    }

    /** 日志是 JSONArray（每行一条），只展示最近 MAX_LOG_LINES 条。 */
    private static String formatLog(JSONArray arr) {
        if (arr == null || arr.length() == 0) {
            return "暂无日志";
        }
        int start = Math.max(0, arr.length() - MAX_LOG_LINES);
        StringBuilder sb = new StringBuilder();
        for (int i = start; i < arr.length(); i++) {
            sb.append(arr.optString(i)).append((char) 10);
        }
        return sb.toString().trim();
    }

    private int dp(int value) {
        return (int) (getResources().getDisplayMetrics().density * value + 0.5f);
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }
}
