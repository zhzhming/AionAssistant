package com.aion.assistant.ui;

import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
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
import com.aion.assistant.core.AdbController;

import java.util.ArrayList;
import java.util.List;

/**
 * iOS / Apple 风格主界面 —— 横屏车机首页。
 * 纯代码构建网格图标，渐变/圆角/阴影统一由 material 与 resource 提供。
 */
public class MainActivity extends AppCompatActivity {

    private static final String PREFS_NAME = "aion_assistant_prefs";
    private static final String KEY_DAY_NIGHT_FOLLOW = "day_night_follow";

    private static final int TYPE_ADB = 0;
    private static final int TYPE_DAY_NIGHT = 1;
    private static final int TYPE_STORE = 2;
    private static final int TYPE_SYSTEM = 3;

    private TextView tvHeaderStatus;
    private TextView tvAdbSummary;
    private FeatureAdapter adapter;
    private final List<Feature> features = new ArrayList<>();

    private static class Feature {
        final int type;
        final String symbol;
        final String title;
        final int colorRes;

        Feature(int type, String symbol, String title, int colorRes) {
            this.type = type;
            this.symbol = symbol;
            this.title = title;
            this.colorRes = colorRes;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        tvHeaderStatus = findViewById(R.id.tv_header_status);
        tvAdbSummary = findViewById(R.id.tv_adb_summary);

        features.clear();
        features.add(new Feature(TYPE_ADB, "⚙", "ADB 开关", R.color.ios_blue));
        features.add(new Feature(TYPE_DAY_NIGHT, "☀", "昼夜跟随", R.color.ios_orange));
        features.add(new Feature(TYPE_STORE, "▣", "本地商店", R.color.ios_green));
        features.add(new Feature(TYPE_SYSTEM, "ⓘ", "系统信息", R.color.ios_purple));

        adapter = new FeatureAdapter(this, features);
        GridView gridView = findViewById(R.id.gv_features);
        gridView.setAdapter(adapter);
        gridView.setOnItemClickListener((parent, view, position, id) -> {
            Feature f = features.get(position);
            switch (f.type) {
                case TYPE_ADB:
                    showAdbDialog();
                    break;
                case TYPE_DAY_NIGHT:
                    showDayNightDialog();
                    break;
                case TYPE_STORE:
                    Toast.makeText(this, "本地商店：内置159款应用（开发中）", Toast.LENGTH_SHORT).show();
                    break;
                case TYPE_SYSTEM:
                    showSystemInfoDialog();
                    break;
                default:
                    break;
            }
        });

        refreshAdbStatus();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshAdbStatus();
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

    /** 昼夜跟随：用 SharedPreferences 保存开关，简单 Switch 提示。 */
    private void showDayNightDialog() {
        SharedPreferences sp = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        boolean followed = sp.getBoolean(KEY_DAY_NIGHT_FOLLOW, false);
        android.widget.Switch switcher = new android.widget.Switch(this);
        switcher.setChecked(followed);
        switcher.setText(followed ? "已开启昼夜跟随" : "已关闭昼夜跟随");
        switcher.setTextSize(15f);
        switcher.setPadding(48, 24, 48, 8);
        switcher.setOnCheckedChangeListener((button, isChecked) -> {
            sp.edit().putBoolean(KEY_DAY_NIGHT_FOLLOW, isChecked).apply();
            switcher.setText(isChecked ? "已开启昼夜跟随" : "已关闭昼夜跟随");
            Toast.makeText(this, isChecked ? "昼夜跟随已开启（开发中）" : "昼夜跟随已关闭（开发中）",
                    Toast.LENGTH_SHORT).show();
        });


        new AlertDialog.Builder(this)
                .setTitle("昼夜跟随")
                .setMessage("根据车灯状态自动切换导航昼夜模式（开发中）")
                .setView(switcher)
                .setPositiveButton("完成", (dialog, which) ->
                        Toast.makeText(this, "设置已保存（开发中）", Toast.LENGTH_SHORT).show())
                .setNegativeButton("取消", null)
                .show();
    }

    /** 系统信息：只读，使用 Build 类，不引用并行编写的类。 */
    private void showSystemInfoDialog() {
        String info = "设备：" + Build.DEVICE
                + "\n型号：" + Build.MODEL
                + "\n品牌：" + Build.BRAND
                + "\nAndroid 版本：" + Build.VERSION.RELEASE
                + "\nSDK 等级：" + Build.VERSION.SDK_INT
                + "\nCPU 架构：" + Build.SUPPORTED_ABIS[0];
        new AlertDialog.Builder(this)
                .setTitle("系统信息")
                .setMessage(info)
                .setPositiveButton("知道了", null)
                .show();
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
