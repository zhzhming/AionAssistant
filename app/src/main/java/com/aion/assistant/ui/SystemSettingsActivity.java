package com.aion.assistant.ui;

import android.content.ContentResolver;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.os.Bundle;
import android.provider.Settings;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.widget.SwitchCompat;

import com.aion.assistant.R;

import java.util.ArrayList;
import java.util.List;

/**
 * 系统设置页（v0.3.10）—— 照 Minis「可用工具」页的 iOS 分组卡片风格：
 *  - 灰底 #F2F2F7，顶部圆角返回按钮 + 居中标题「系统设置」；
 *  - 每项：白色圆角卡片（蓝色小图标 + 标题 + key 小字 + 右侧绿色 iOS 开关），
 *    卡片下灰色说明（功能 + 风险）；
 *  - 开关写入 Settings.System/Secure/Global（本 App uid1000 有 WRITE_SECURE_SETTINGS），
 *    写后读回校验，失败回滚开关并 Toast。
 */
public class SystemSettingsActivity extends ImmersiveBaseActivity {

    private static final String TAG = "SystemSettings";

    private static final int DOMAIN_SYSTEM = 0;
    private static final int DOMAIN_SECURE = 1;
    private static final int DOMAIN_GLOBAL = 2;

    /** 一个开关项的定义。 */
    private static class Item {
        final String icon;      // 蓝色小图标（字符）
        final String title;     // 标题
        final String key;       // settings 键名（副标题）
        final int domain;       // DOMAIN_*
        final int onValue;      // 开=写入值
        final int offValue;     // 关=写入值
        final int defValue;     // 读不到时的默认值
        final String desc;      // 功能说明
        final String risk;      // 风险说明（可为空）

        Item(String icon, String title, String key, int domain,
             int onValue, int offValue, int defValue, String desc, String risk) {
            this.icon = icon; this.title = title; this.key = key; this.domain = domain;
            this.onValue = onValue; this.offValue = offValue; this.defValue = defValue;
            this.desc = desc; this.risk = risk;
        }
    }

    private final List<Item> mItems = new ArrayList<>();
    private final List<SwitchCompat> mSwitches = new ArrayList<>();
    private LinearLayout mList;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_system_settings);

        mList = findViewById(R.id.ss_list);
        findViewById(R.id.ss_back).setOnClickListener(v -> finish());

        buildItems();
        renderItems();
    }

    // ------------------------------------------------------------------
    // 开关清单（调研后定稿于 docs/SYSTEM_SETTINGS_SURVEY.md）
    // ------------------------------------------------------------------

    private void buildItems() {
        mItems.clear();

        mItems.add(new Item("⟳", "自动旋转", "accelerometer_rotation", DOMAIN_SYSTEM,
                1, 0, 1,
                "屏幕内容是否随重力自动旋转（0=锁定当前方向 / 1=自动旋转）。",
                "低风险：只影响屏幕方向。若车机界面被转歪，手动关掉即可。"));

        mItems.add(new Item("☀", "自动亮度", "screen_brightness_mode", DOMAIN_SYSTEM,
                1, 0, 0,
                "是否根据环境光自动调节屏幕亮度（1=自动 / 0=手动固定亮度）。",
                "低风险：只影响亮度；夜间过亮/过暗可在「系统工具」里看当前亮度值。"));

        mItems.add(new Item("☾", "夜间模式", "ui_night_mode", DOMAIN_SECURE,
                2, 1, 1,
                "车机系统昼夜模式：夜间(2) / 日间(1)。我们的「昼夜自动跟随」也会读它来通知高德。",
                "低风险：只是界面配色；改后系统 UI 会整体变暗色。"));
    }

    // ------------------------------------------------------------------
    // 渲染
    // ------------------------------------------------------------------

    private void renderItems() {
        mList.removeAllViews();
        mSwitches.clear();

        for (int i = 0; i < mItems.size(); i++) {
            final Item it = mItems.get(i);
            mList.addView(buildCard(it, i));
            mList.addView(buildDescription(it));
        }
    }

    private View buildCard(final Item it, final int index) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setBackgroundResource(R.drawable.bg_card);
        int padH = dp(18), padV = dp(14);
        card.setPadding(padH, padV, padH, padV);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        clp.topMargin = (index == 0) ? dp(6) : dp(18);
        card.setLayoutParams(clp);

        TextView icon = new TextView(this);
        icon.setText(it.icon);
        icon.setTextColor(0xFF007AFF);
        icon.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        card.addView(icon);

        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        tlp.leftMargin = dp(14);
        textCol.setLayoutParams(tlp);

        TextView title = new TextView(this);
        title.setText(it.title);
        title.setTextColor(0xFF1C1C1E);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        textCol.addView(title);

        TextView key = new TextView(this);
        key.setText(it.key);
        key.setTextColor(0xFF8E8E93);
        key.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        key.setTypeface(Typeface.MONOSPACE);
        textCol.addView(key);

        card.addView(textCol);

        final SwitchCompat sw = new SwitchCompat(this);
        sw.setChecked(isItemOn(it));
        applySwitchStyle(sw);
        sw.setOnCheckedChangeListener((buttonView, isChecked) -> {
            boolean ok = writeItem(it, isChecked);
            if (!ok) {
                // 写失败：回滚开关显示
                buttonView.setChecked(!isChecked);
                Toast.makeText(SystemSettingsActivity.this,
                        "写入失败：" + it.key, Toast.LENGTH_SHORT).show();
            } else {
                Log.i(TAG, "toggle " + it.key + " -> " + (isChecked ? it.onValue : it.offValue));
            }
        });
        card.addView(sw);
        mSwitches.add(sw);

        return card;
    }

    private View buildDescription(Item it) {
        String text = it.desc + (it.risk == null || it.risk.isEmpty() ? "" : "\n⚠ " + it.risk);
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(0xFF8E8E93);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tv.setLineSpacing(dp(2), 1f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(8);
        lp.rightMargin = dp(8);
        lp.topMargin = dp(8);
        tv.setLayoutParams(lp);
        return tv;
    }

    /** iOS 绿色开关（SwitchCompat + 自定义 tint）。 */
    private void applySwitchStyle(SwitchCompat sw) {
        ColorStateList track = new ColorStateList(
                new int[][]{
                        new int[]{android.R.attr.state_checked},
                        new int[]{}
                },
                new int[]{0xFF34C759, 0xFFE5E5EA});
        ColorStateList thumb = ColorStateList.valueOf(0xFFFFFFFF);
        sw.setTrackTintList(track);
        sw.setThumbTintList(thumb);
    }

    // ------------------------------------------------------------------
    // 读写
    // ------------------------------------------------------------------

    private int readInt(Item it) {
        ContentResolver cr = getContentResolver();
        try {
            switch (it.domain) {
                case DOMAIN_SECURE:
                    return Settings.Secure.getInt(cr, it.key, it.defValue);
                case DOMAIN_GLOBAL:
                    return Settings.Global.getInt(cr, it.key, it.defValue);
                case DOMAIN_SYSTEM:
                default:
                    return Settings.System.getInt(cr, it.key, it.defValue);
            }
        } catch (Throwable t) {
            Log.w(TAG, "readInt failed " + it.key + ": " + t);
            return it.defValue;
        }
    }

    private boolean isItemOn(Item it) {
        return readInt(it) == it.onValue;
    }

    private boolean writeItem(Item it, boolean on) {
        int value = on ? it.onValue : it.offValue;
        ContentResolver cr = getContentResolver();
        try {
            switch (it.domain) {
                case DOMAIN_SECURE:
                    Settings.Secure.putInt(cr, it.key, value);
                    break;
                case DOMAIN_GLOBAL:
                    Settings.Global.putInt(cr, it.key, value);
                    break;
                case DOMAIN_SYSTEM:
                default:
                    Settings.System.putInt(cr, it.key, value);
                    break;
            }
        } catch (Throwable t) {
            Log.w(TAG, "write failed " + it.key + ": " + t);
            return false;
        }
        // 读回校验（SELinux/ROM 可能拦写）
        int back = readInt(it);
        Log.i(TAG, "writeItem " + it.key + " want=" + value + " back=" + back);
        return (on ? back == it.onValue : back != it.onValue && back == it.offValue);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
