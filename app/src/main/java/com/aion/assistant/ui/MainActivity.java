package com.aion.assistant.ui;

import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.GridView;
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
 * 三个分类：
 *  - 系统控制：ADB 开关 / 系统工具 / 系统信息
 *  - 应用：应用管理 / 本地商店
 *  - 任务与终端：开机任务 / Shell 终端
 *
 * 注意：昼夜自动跟随已改为「后台隐藏」功能（默认开启、无 UI 入口），
 * 由 onCreate 自动拉起 LampObserverService。
 */
public class MainActivity extends AppCompatActivity {

    private TextView tvHeaderStatus;
    private TextView tvAdbSummary;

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

        tvHeaderStatus = findViewById(R.id.tv_header_status);
        tvAdbSummary = findViewById(R.id.tv_adb_summary);

        // 昼夜自动跟随：后台隐藏服务，无 UI 入口；App 启动时自动拉起（默认开启）
        if (DayNightController.isAutoFollowEnabled(this)) {
            LampObserverService.start(this);
        }

        // 悬浮返回键：按上次开关状态恢复（默认关闭，首次需在「返回键」里手动开）
        BackKeyService.startIfEnabled(this);

        buildSections();
        refreshAdbStatus();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshAdbStatus();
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
        sys.add(new Feature("←", "返回键", R.color.ios_red, this::showBackKeyDialog));
        addSection(container, "系统控制", sys);

        List<Feature> apps = new ArrayList<>();
        apps.add(new Feature("▤", "应用管理", R.color.ios_indigo, this::openApps));
        apps.add(new Feature("▣", "本地商店", R.color.ios_green, this::openStore));
        addSection(container, "应用", apps);

        List<Feature> tasks = new ArrayList<>();
        tasks.add(new Feature("↻", "开机任务", R.color.ios_orange, this::openBootTask));
        tasks.add(new Feature(">_", "Shell 终端", R.color.ios_gray, this::openShell));
        addSection(container, "任务与终端", tasks);
    }

    /** 添加一个分类卡片（标题 + 4 列 GridView）。 */
    private void addSection(LinearLayout container, String title, List<Feature> features) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundResource(R.drawable.bg_card);
        card.setPadding(dp(20), dp(16), dp(20), dp(12));
        card.setElevation(dp(4));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        clp.bottomMargin = dp(16);
        card.setLayoutParams(clp);

        TextView tv = new TextView(this);
        tv.setText(title);
        tv.setTextSize(17f);
        tv.setTextColor(ContextCompat.getColor(this, R.color.ios_text));
        tv.setTypeface(null, Typeface.BOLD);
        card.addView(tv);

        GridView gv = new GridView(this);
        gv.setNumColumns(4);
        gv.setHorizontalSpacing(dp(16));
        gv.setVerticalSpacing(dp(16));
        gv.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        gv.setVerticalScrollBarEnabled(false);
        gv.setAdapter(new FeatureAdapter(this, features));
        gv.setOnItemClickListener((parent, view, position, id) -> features.get(position).action.run());
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        glp.topMargin = dp(12);
        card.addView(gv, glp);

        container.addView(card);
    }

    private void openTools() {
        startActivity(new Intent(this, ToolsActivity.class));
    }

    private void openMedia() {
        startActivity(new Intent(this, MediaActivity.class));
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

    /** ADB 对话框：显示真实状态并提供打开/关闭按钮，操作后读回刷新。 */
    private void showAdbDialog() {
        int enabled = AdbController.readAdbEnabled(this);
        String port = AdbController.readTcpPort(this);
        String portText = port == null || port.isEmpty() ? "未设置" : port;
        String message = "adb_enabled = " + enabled + (enabled == 1 ? "（开启）" : "（关闭）")
                + "\nTCP 端口 = " + portText;

        new AlertDialog.Builder(this)
                .setTitle("ADB 开关")
                .setMessage(message)
                .setNeutralButton("刷新状态", null)
                .setPositiveButton(enabled == 1 ? "关闭 ADB" : "打开 ADB", (dialog, which) -> {
                    boolean ok = enabled == 1
                            ? AdbController.disableAdb(this)
                            : AdbController.enableAdb(this);
                    Toast.makeText(this,
                            ok ? "指令已写入，正在读回确认" : "操作失败（权限不足？）",
                            Toast.LENGTH_SHORT).show();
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
        new AlertDialog.Builder(this)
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
        new AlertDialog.Builder(this)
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

    /** 网格适配器：彩色圆角图标块 + 白色符号 + 标题文字。 */
    private static class FeatureAdapter extends BaseAdapter {
        private final Context context;
        private final List<Feature> data;

        FeatureAdapter(Context context, List<Feature> data) {
            this.context = context;
            this.data = data;
        }

        @Override
        public int getCount() {
            return data.size();
        }

        @Override
        public Object getItem(int position) {
            return data.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            LinearLayout cell;
            if (convertView instanceof LinearLayout) {
                cell = (LinearLayout) convertView;
            } else {
                cell = buildCell();
            }
            Feature f = data.get(position);
            TextView icon = (TextView) cell.getChildAt(0);
            TextView label = (TextView) cell.getChildAt(1);
            icon.setText(f.symbol);
            GradientDrawable gd = new GradientDrawable();
            gd.setColor(ContextCompat.getColor(context, f.colorRes));
            gd.setCornerRadius(dp(22));
            icon.setBackground(gd);
            label.setText(f.title);
            return cell;
        }

        private LinearLayout buildCell() {
            LinearLayout cell = new LinearLayout(context);
            cell.setOrientation(LinearLayout.VERTICAL);
            cell.setGravity(Gravity.CENTER_HORIZONTAL);
            cell.setPadding(8, 8, 8, 8);

            TextView icon = new TextView(context);
            int size = dp(96);
            LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(size, size);
            ip.gravity = Gravity.CENTER_HORIZONTAL;
            icon.setLayoutParams(ip);
            icon.setGravity(Gravity.CENTER);
            icon.setTextColor(0xFFFFFFFF);
            icon.setTextSize(40f);
            icon.setPadding(0, 0, 0, 4);

            TextView label = new TextView(context);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(12);
            lp.gravity = Gravity.CENTER_HORIZONTAL;
            label.setLayoutParams(lp);
            label.setTextColor(ContextCompat.getColor(context, R.color.ios_text));
            label.setTextSize(15f);
            label.setGravity(Gravity.CENTER);

            cell.addView(icon);
            cell.addView(label);
            return cell;
        }

        private int dp(int value) {
            float density = context.getResources().getDisplayMetrics().density;
            return Math.round(value * density);
        }
    }
}
