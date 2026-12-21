package com.aion.assistant.ui;

import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.aion.assistant.R;
import com.aion.assistant.backkey.BackKeyPrefs;
import com.aion.assistant.backkey.BackKeyService;
import com.aion.assistant.core.AdbController;
import com.aion.assistant.daynight.DayNightController;
import com.aion.assistant.daynight.LampObserverService;

import java.util.ArrayList;
import java.util.List;

/**
 * iOS / Apple 风格主界面 —— 横屏车机首页（分类排版）。
 *
 * v0.3.4 改动：
 *  - 全屏沉浸（跟清风一样占满屏）：theme windowFullscreen + 沉浸 flags（onCreate/onWindowFocusChanged）
 *  - 分类格子改用「按行 LinearLayout」拼（修 B-003：GridView 套 ScrollView 在真车上第 5 项被裁）
 *  - ADB 开关：写后读回，明确 Toast「✅ ADB 已开启 / 已关闭」（修 B-001）
 *  - 首次安装打开 App 自动打开 ADB + 「已打开 ADB」Toast（B-004）
 *  - 回到车机主页：系统控制里加「⌂ 回主页」入口；MainActivity 双击返回键退到车机主页
 */
public class MainActivity extends ImmersiveBaseActivity {

    private static final String PREFS_NAME = "aion_assistant_prefs";
    private static final String KEY_FIRST_ADB_DONE = "first_adb_auto_done";
    private static final long DOUBLE_BACK_INTERVAL_MS = 2000L;

    private TextView tvHeaderStatus;
    private TextView tvAdbSummary;
    private long lastBackTime = 0L;

    /** 一个功能入口 */
    private static class Feature {
        final String symbol;
        final String title;
        final int colorRes;
        final Runnable action;

        Feature(String symbol, String title, int colorRes, Runnable action) {
            this.symbol = symbol;
            this.title = title;
            this.colorRes = colorRes;
            this.action = action;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        // 全屏沉浸（跟清风一样占满屏）
        applyImmersiveFullscreen();

        tvHeaderStatus = findViewById(R.id.tv_header_status);
        tvAdbSummary = findViewById(R.id.tv_adb_summary);

        // 底部导航栏：返回键 / Home 键（像正常 App 的导航栏）
        View btnNavBack = findViewById(R.id.btn_nav_back);
        if (btnNavBack != null) {
            btnNavBack.setOnClickListener(v -> onBackPressed());
        }
        View btnNavHome = findViewById(R.id.btn_nav_home);
        if (btnNavHome != null) {
            btnNavHome.setOnClickListener(v -> goHome());
        }

        // B-004：首次安装后第一次打开 App → 自动打开 ADB +「已打开 ADB」Toast（约 2 秒）
        autoEnableAdbOnFirstRun();

        // 昼夜自动跟随：后台隐藏服务，无 UI 入口；App 启动时自动拉起（默认开启）
        if (DayNightController.isAutoFollowEnabled(this)) {
            LampObserverService.start(this);
        }

        // 悬浮返回键：按上次开关状态恢复（默认关闭，首次需在「返回键」里手动开）
        BackKeyService.startIfEnabled(this);

        buildSections();
        refreshAdbStatus();
    }

    /**
     * B-004：首次安装后第一次打开 App 自动把 ADB 打开，Toast「已打开 ADB」（LENGTH_SHORT ≈ 2 秒）；
     * 只做一次（SharedPreferences 标记），之后由用户自己用「ADB 开关」控制。
     */
    private void autoEnableAdbOnFirstRun() {
        SharedPreferences sp = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        if (sp.getBoolean(KEY_FIRST_ADB_DONE, false)) {
            return;
        }
        AdbController.enableAdb(this);
        int now = AdbController.readAdbEnabled(this);
        if (now == 1) {
            Toast.makeText(this, "已打开 ADB", Toast.LENGTH_SHORT).show();
            sp.edit().putBoolean(KEY_FIRST_ADB_DONE, true).apply();
            refreshAdbStatusLater();
        } else {
            Toast.makeText(this, "自动打开 ADB 失败（adb_enabled=" + now + "）", Toast.LENGTH_SHORT).show();
        }
    }

    private void refreshAdbStatusLater() {
        getWindow().getDecorView().post(this::refreshAdbStatus);
    }

    @Override
    public void onBackPressed() {
        // 双击返回键：2 秒内再按一次 → 回原车机主页（退出本 App）
        long now = SystemClock.elapsedRealtime();
        if (now - lastBackTime < DOUBLE_BACK_INTERVAL_MS) {
            lastBackTime = 0L;
            goHome();
        } else {
            lastBackTime = now;
            Toast.makeText(this, "再按一次返回车机主页", Toast.LENGTH_SHORT).show();
        }
    }

    /** 回到原车机主页（桌面 launcher）。 */
    private void goHome() {
        try {
            Intent home = new Intent(Intent.ACTION_MAIN);
            home.addCategory(Intent.CATEGORY_HOME);
            home.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(home);
        } catch (Exception e) {
            Toast.makeText(this, "无法回主页：" + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    /** 按分类构建首页功能块。 */
    private void buildSections() {
        LinearLayout container = findViewById(R.id.ll_sections);
        container.removeAllViews();

        List<Feature> sys = new ArrayList<>();
        sys.add(new Feature("⚙", "ADB 开关", R.color.ios_blue, this::showAdbDialog));
        sys.add(new Feature("⚒", "系统工具", R.color.ios_teal, this::openTools));
        sys.add(new Feature("ⓘ", "系统信息", R.color.ios_purple, this::showSystemInfoDialog));
        sys.add(new Feature("♪", "媒体监听", R.color.ios_orange, this::openMedia));
        sys.add(new Feature("←", "悬浮返回键", R.color.ios_red, this::showBackKeyDialog));
        sys.add(new Feature("☀", "显示调优", R.color.ios_teal, this::openDisplay));
        sys.add(new Feature("▧", "车机壁纸", R.color.ios_purple, this::openWallpaper));
        addSection(container, "系统控制", sys);

        List<Feature> apps = new ArrayList<>();
        apps.add(new Feature("▤", "应用管理", R.color.ios_indigo, this::openApps));
        apps.add(new Feature("▣", "本地商店", R.color.ios_green, this::openStore));
        apps.add(new Feature("✔", "权限管理", R.color.ios_indigo, this::openPermissions));
        apps.add(new Feature("⏻", "自启管理", R.color.ios_orange, this::openAutoStart));
        apps.add(new Feature("🧹", "后台管理", R.color.ios_teal, this::openTaskMgr));
        addSection(container, "应用", apps);

        List<Feature> tasks = new ArrayList<>();
        tasks.add(new Feature("↻", "开机任务", R.color.ios_orange, this::openBootTask));
        tasks.add(new Feature(">_", "Shell 终端", R.color.ios_gray, this::openShell));
        addSection(container, "任务与终端", tasks);
    }

    /**
     * 添加一个分类卡片（标题 + 4 列图标行）。
     * v0.3.4：不再用 GridView（它在 ScrollView 里 wrap_content 测量不稳，真车上第 5 项被裁掉 = B-003），
     * 改成按行 LinearLayout 拼，每行最多 4 个格子（weight 均分）。
     */
    private void addSection(LinearLayout container, String title, List<Feature> features) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundResource(R.drawable.bg_card);
        card.setPadding(dp(20), dp(8), dp(20), dp(6));
        card.setElevation(dp(4));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        clp.bottomMargin = dp(8);
        card.setLayoutParams(clp);

        TextView tv = new TextView(this);
        tv.setText(title);
        tv.setTextSize(17f);
        tv.setTextColor(ContextCompat.getColor(this, R.color.ios_text));
        tv.setTypeface(null, Typeface.BOLD);
        card.addView(tv);

        final int columns = 4;
        for (int start = 0; start < features.size(); start += columns) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            rlp.topMargin = (start == 0) ? dp(6) : dp(8);
            row.setLayoutParams(rlp);

            for (int col = 0; col < columns; col++) {
                final int idx = start + col;
                if (idx < features.size()) {
                    final Feature f = features.get(idx);
                    View cell = buildCell(f);
                    LinearLayout.LayoutParams ccl = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                    cell.setLayoutParams(ccl);
                    cell.setOnClickListener(v -> f.action.run());
                    row.addView(cell);
                } else {
                    // 占位，让不足 4 个的行保持列对齐
                    View spacer = new View(this);
                    spacer.setLayoutParams(new LinearLayout.LayoutParams(0, 1, 1f));
                    row.addView(spacer);
                }
            }
            card.addView(row);
        }

        container.addView(card);
    }

    /** 单个功能格子：彩色圆角图标块（96dp）+ 白色符号 + 下方标题。 */
    private View buildCell(Feature f) {
        LinearLayout cell = new LinearLayout(this);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setGravity(Gravity.CENTER_HORIZONTAL);
        cell.setPadding(4, 4, 4, 4);

        TextView icon = new TextView(this);
        int size = dp(80);
        LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(size, size);
        ip.gravity = Gravity.CENTER_HORIZONTAL;
        icon.setLayoutParams(ip);
        icon.setGravity(Gravity.CENTER);
        icon.setTextColor(0xFFFFFFFF);
        icon.setTextSize(34f);
        icon.setText(f.symbol);
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(ContextCompat.getColor(this, f.colorRes));
        gd.setCornerRadius(dp(18));
        icon.setBackground(gd);

        TextView label = new TextView(this);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(4);
        lp.gravity = Gravity.CENTER_HORIZONTAL;
        label.setLayoutParams(lp);
        label.setTextColor(ContextCompat.getColor(this, R.color.ios_text));
        label.setTextSize(13f);
        label.setGravity(Gravity.CENTER);
        label.setText(f.title);

        cell.addView(icon);
        cell.addView(label);
        return cell;
    }

    private void openTools() {
        startActivity(new Intent(this, ToolsActivity.class));
    }

    private void openMedia() {
        startActivity(new Intent(this, MediaActivity.class));
    }

    private void openDisplay() {
        startActivity(new Intent(this, DisplayActivity.class));
    }

    private void openWallpaper() {
        startActivity(new Intent(this, WallpaperActivity.class));
    }

    private void openTaskMgr() {
        startActivity(new Intent(this, TaskMgrActivity.class));
    }

    private void openPermissions() {
        startActivity(new Intent(this, PermissionsActivity.class));
    }

    private void openAutoStart() {
        startActivity(new Intent(this, AutoStartActivity.class));
    }


    private void openApps() {
        startActivity(new Intent(this, AppsActivity.class));
    }

    private void openBootTask() {
        startActivity(new Intent(this, BootTaskActivity.class));
    }

    private void openShell() {
        startActivity(new Intent(this, ShellActivity.class));
    }

    private void openStore() {
        startActivity(new Intent(this, StoreActivity.class));
    }

    /** 读回真实 ADB 状态并刷新顶部/底部摘要。 */
    private void refreshAdbStatus() {
        int enabled = AdbController.readAdbEnabled(this);
        String port = AdbController.readTcpPort(this);
        String state = enabled == 1 ? "开" : "关";
        String portText = port == null || port.isEmpty() ? "未设置" : port;
        if (tvHeaderStatus != null) {
            tvHeaderStatus.setText("ADB · " + state);
        }
        if (tvAdbSummary != null) {
            tvAdbSummary.setText("ADB 开关：" + state + "    TCP 端口：" + portText);
        }
    }

    /** ADB 对话框：显示真实状态并提供打开/关闭按钮；写后读回，明确提示成功/失败（B-001）。 */
    private void showAdbDialog() {
        final int enabled = AdbController.readAdbEnabled(this);
        String port = AdbController.readTcpPort(this);
        String portText = port == null || port.isEmpty() ? "未设置" : port;
        String message = "adb_enabled = " + enabled + (enabled == 1 ? "（开启）" : "（关闭）")
                + "\nTCP 端口 = " + portText;

        immersiveBuilder()
                .setTitle("ADB 开关")
                .setMessage(message)
                .setNeutralButton("刷新状态", null)
                .setPositiveButton(enabled == 1 ? "关闭 ADB" : "打开 ADB", (dialog, which) -> {
                    final boolean wantEnable = (enabled != 1);
                    if (wantEnable) {
                        AdbController.enableAdb(this);
                    } else {
                        AdbController.disableAdb(this);
                    }
                    final int now = AdbController.readAdbEnabled(this);
                    if (now == (wantEnable ? 1 : 0)) {
                        Toast.makeText(this,
                                wantEnable ? "✅ ADB 已开启" : "✅ ADB 已关闭",
                                Toast.LENGTH_SHORT).show();
                    } else {
                        Toast.makeText(this,
                                "❌ 写入未生效（当前 adb_enabled=" + now + "）",
                                Toast.LENGTH_LONG).show();
                    }
                    refreshAdbStatus();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 系统信息：只读，使用 Build 类。 */
    private void showSystemInfoDialog() {
        String abi = (Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0)
                ? Build.SUPPORTED_ABIS[0] : "未知";
        String info = "设备：" + Build.DEVICE
                + "\n型号：" + Build.MODEL
                + "\n品牌：" + Build.BRAND
                + "\nAndroid 版本：" + Build.VERSION.RELEASE
                + "\nSDK 等级：" + Build.VERSION.SDK_INT
                + "\nCPU 架构：" + abi;
        immersiveBuilder()
                .setTitle("系统信息")
                .setMessage(info)
                .setPositiveButton("知道了", null)
                .show();
    }

    /** 悬浮返回键：屏幕边缘悬浮按钮开关（默认关闭）。 */
    private void showBackKeyDialog() {
        boolean on = BackKeyPrefs.isEnabled(this);
        String message = "屏幕边缘显示一个悬浮返回按钮，点一下返回上一级（可拖动）。\n\n当前："
                + (on ? "已开启" : "已关闭");
        immersiveBuilder()
                .setTitle("悬浮返回键")
                .setMessage(message)
                .setPositiveButton(on ? "关闭" : "开启", (dialog, which) -> {
                    if (on) {
                        BackKeyService.stop(this);
                        Toast.makeText(this, "返回键已关闭", Toast.LENGTH_SHORT).show();
                    } else {
                        BackKeyService.start(this);
                        Toast.makeText(this, "返回键已开启（屏幕右侧悬浮按钮）", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
