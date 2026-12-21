package com.aion.assistant.ui;

import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.CompoundButton;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.widget.SwitchCompat;
import androidx.core.content.ContextCompat;

import com.aion.assistant.R;
import com.aion.assistant.display.DisplayController;

/**
 * 「显示调优」页面 —— 车机显示相关系统设置的集中开关。
 *
 * 四张卡片：
 * 1. 沉浸模式：读写 Settings.Global "policy_control"
 *      - 开启 → 写 "immersive.full=*"（全局隐藏状态栏 / 导航栏），写之前先把原值备份到
 *        SharedPreferences（车机可能自带预设），可一键「恢复原值」；
 *      - 关闭 → 把备份的原值写回去（没有备份就写空串）。
 * 2. 屏幕旋转：accelerometer_rotation（自动旋转开关）+ user_rotation（0/90/180/270 四档锁定）
 * 3. 亮度：screen_brightness_mode（自动亮度开关）+ screen_brightness（0-255 滑条，松手才写）
 * 4. 熄屏时间：screen_off_timeout 五档预设（30 秒 / 1 分钟 / 2 分钟 / 5 分钟 / 10 分钟）
 *
 * 两条硬规矩（本页所有写入都遵守）：
 * - 【写后读回校验】写入成功后一定再读一次真实值；
 *   不一致 → Toast 报错 + 立刻用读回值刷新界面（绝不显示「我以为写进去的值」）。
 * - 【只相信读回来的值】车机亮度会被厂商 sv 亮度服务按昼夜回写（日 12 / 夜 9），
 *   被覆盖时如实显示读回值，并提示「已被系统覆盖」。
 *
 * 业务逻辑全部在 {@link DisplayController}，本类只负责「读 → 显示 → 响应点击 → 校验」。
 */
public class DisplayActivity extends ImmersiveBaseActivity {

    /** 亮度写入后延迟复核的时间（毫秒）：厂商亮度服务可能略晚一点才回写 */
    private static final long BRIGHTNESS_RECHECK_DELAY_MS = 1200L;

    // ---- ① 沉浸模式卡片 ----
    private TextView tvImmersiveState;
    private TextView tvPolicyValue;
    private TextView tvPolicyBackup;
    private TextView btnImmersiveToggle;
    private TextView btnImmersiveRestore;

    // ---- ② 屏幕旋转卡片 ----
    private SwitchCompat swAutoRotate;
    private TextView tvRotationState;
    /** 四个角度按钮，下标 = user_rotation（0=0° 1=90° 2=180° 3=270°） */
    private TextView[] rotButtons;

    // ---- ③ 亮度卡片 ----
    private SwitchCompat swAutoBrightness;
    private SeekBar sbBrightness;
    private TextView tvBrightnessValue;
    private TextView tvBrightnessMode;
    private TextView tvBrightnessScale;

    // ---- ④ 熄屏时间卡片 ----
    private TextView tvTimeoutCurrent;
    /** 五档熄屏按钮，下标与 DisplayController.SCREEN_OFF_OPTIONS 一一对应 */
    private TextView[] timeoutButtons;

    /** 正在把「系统真实值」写进控件：此期间控件回调一律忽略，避免自己触发自己写 */
    private boolean updatingUi = false;

    /** 主线程 Handler：只用于亮度写入后的延迟复核 */
    private final Handler handler = new Handler(Looper.getMainLooper());

    /** 最近一次写入的目标亮度（延迟复核时拿来比对；-1 表示没有待复核的任务） */
    private int pendingBrightnessValue = -1;

    /** 亮度延迟复核任务：厂商服务若晚一步回写，这里能发现并提示「已被系统覆盖」 */
    private final Runnable brightnessRecheck = new Runnable() {
        @Override
        public void run() {
            final int expected = pendingBrightnessValue;
            pendingBrightnessValue = -1;
            if (expected < 0) {
                return;
            }
            // 每次都读真实值（不缓存）
            final int actual = DisplayController.readBrightness(DisplayActivity.this);
            if (actual != expected) {
                toastLong("亮度已被系统覆盖：目标 " + expected + "，当前 " + actual
                        + "（厂商亮度服务按昼夜回写）");
            }
            // 无论是否被覆盖，都用读回值刷新界面
            refreshBrightness();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_display);

        bindViews();
        bindListeners();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 回到页面时全量重读（用户在别处 / 厂商服务改过设置也能立刻反映出来）
        refreshAll();
    }

    @Override
    protected void onPause() {
        super.onPause();
        // 页面不可见时清掉回调，避免后台空转和内存泄漏
        handler.removeCallbacksAndMessages(null);
        pendingBrightnessValue = -1;
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    // =====================================================================
    // 初始化
    // =====================================================================

    private void bindViews() {
        // ① 沉浸模式
        tvImmersiveState = findViewById(R.id.tv_immersive_state);
        tvPolicyValue = findViewById(R.id.tv_policy_value);
        tvPolicyBackup = findViewById(R.id.tv_policy_backup);
        btnImmersiveToggle = findViewById(R.id.btn_immersive_toggle);
        btnImmersiveRestore = findViewById(R.id.btn_immersive_restore);

        // ② 屏幕旋转
        swAutoRotate = findViewById(R.id.sw_auto_rotate);
        tvRotationState = findViewById(R.id.tv_rotation_state);
        rotButtons = new TextView[]{
                findViewById(R.id.btn_rot_0),
                findViewById(R.id.btn_rot_90),
                findViewById(R.id.btn_rot_180),
                findViewById(R.id.btn_rot_270)
        };

        // ③ 亮度
        swAutoBrightness = findViewById(R.id.sw_auto_brightness);
        sbBrightness = findViewById(R.id.sb_brightness);
        tvBrightnessValue = findViewById(R.id.tv_brightness_value);
        tvBrightnessMode = findViewById(R.id.tv_brightness_mode);
        tvBrightnessScale = findViewById(R.id.tv_brightness_scale);

        // ④ 熄屏时间
        tvTimeoutCurrent = findViewById(R.id.tv_timeout_current);
        timeoutButtons = new TextView[]{
                findViewById(R.id.btn_timeout_30s),
                findViewById(R.id.btn_timeout_1m),
                findViewById(R.id.btn_timeout_2m),
                findViewById(R.id.btn_timeout_5m),
                findViewById(R.id.btn_timeout_10m)
        };
    }

    private void bindListeners() {
        // 返回
        findViewById(R.id.tv_back).setOnClickListener(v -> finish());

        // ① 沉浸模式：开启 / 关闭（切换） + 恢复原值
        btnImmersiveToggle.setOnClickListener(v -> onImmersiveToggleClicked());
        btnImmersiveRestore.setOnClickListener(v -> onImmersiveRestoreClicked());

        // ② 自动旋转开关
        swAutoRotate.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                // 程序化刷新界面时不要触发写入
                if (updatingUi) {
                    return;
                }
                applyAutoRotate(isChecked);
            }
        });

        // ② 四个角度按钮
        for (int i = 0; i < rotButtons.length; i++) {
            final int rotation = i;
            rotButtons[i].setOnClickListener(v -> applyUserRotation(rotation));
        }

        // ③ 自动亮度开关
        swAutoBrightness.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                if (updatingUi) {
                    return;
                }
                applyAutoBrightness(isChecked);
            }
        });

        // ③ 亮度滑条：拖动过程中只更新数字，松手才写入系统
        sbBrightness.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (fromUser) {
                    // 拖动时实时显示，让手指和数字对得上
                    tvBrightnessValue.setText(progress + " / " + DisplayController.BRIGHTNESS_MAX);
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
                // 开始拖动：取消上一次的延迟复核，避免拖到一半弹「已被覆盖」
                handler.removeCallbacks(brightnessRecheck);
                pendingBrightnessValue = -1;
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                applyBrightness(seekBar.getProgress());
            }
        });

        // ④ 五档熄屏时间
        for (int i = 0; i < timeoutButtons.length; i++) {
            final int millis = DisplayController.SCREEN_OFF_OPTIONS[i];
            timeoutButtons[i].setOnClickListener(v -> applyScreenOffTimeout(millis));
        }
    }

    // =====================================================================
    // 刷新（读真实值 → 写进控件）
    // =====================================================================

    /** 全量刷新四张卡片。 */
    private void refreshAll() {
        refreshImmersive();
        refreshRotation();
        refreshBrightness();
        refreshTimeout();
    }

    /** ① 沉浸模式：当前 policy_control 值、备份值、按钮文案。 */
    private void refreshImmersive() {
        final String policy = DisplayController.readPolicyControl(this);
        final boolean on = DisplayController.containsImmersiveFull(policy);

        tvImmersiveState.setText(on ? "已开启" : "未开启");
        tvImmersiveState.setTextColor(color(on ? R.color.ios_green : R.color.ios_subtext));

        tvPolicyValue.setText("当前值：" + DisplayController.describePolicyControl(policy));

        final String backup = DisplayController.readPolicyBackup(this);
        if (backup == null) {
            tvPolicyBackup.setText("原值备份：尚未备份（开启时自动备份原值）");
        } else {
            tvPolicyBackup.setText("原值备份：" + DisplayController.describePolicyControl(backup));
        }

        // 按钮文案跟着真实状态走：已开启 → 文案是「关闭并恢复原值」
        btnImmersiveToggle.setText(on ? "关闭沉浸（恢复原值）" : "开启全屏沉浸");
        // 没备份时「恢复原值」按钮淡一点（仍可点，点了会提示）
        btnImmersiveRestore.setAlpha(backup == null ? 0.45f : 1f);
    }

    /** ② 屏幕旋转：自动旋转开关 + 当前方向 + 角度按钮高亮。 */
    private void refreshRotation() {
        final boolean auto = DisplayController.isAutoRotateEnabled(this);
        final int rotation = DisplayController.readUserRotation(this);
        final String degrees = DisplayController.rotationDegreesText(rotation);

        // 先置标记再改控件，避免 setChecked 触发监听去写系统
        updatingUi = true;
        swAutoRotate.setChecked(auto);
        updatingUi = false;

        if (auto) {
            tvRotationState.setText("自动旋转：已开启（屏幕跟随重力传感器）\n"
                    + "user_rotation = " + rotation + "（" + degrees + "）→ 自动旋转开启时不生效");
        } else {
            tvRotationState.setText("自动旋转：已关闭（方向已锁定）\n"
                    + "user_rotation = " + rotation + "（当前方向 " + degrees + "）");
        }

        // 高亮 user_rotation 对应的角度按钮（这是系统里真实存着的值）
        for (int i = 0; i < rotButtons.length; i++) {
            setOptionSelected(rotButtons[i], i == rotation);
        }
    }

    /** ③ 亮度：自动模式开关 + 当前亮度 + 滑条位置。 */
    private void refreshBrightness() {
        final int mode = DisplayController.readBrightnessMode(this);
        final int value = DisplayController.readBrightness(this);
        final boolean auto = (mode == DisplayController.BRIGHTNESS_MODE_AUTO);
        final int max = DisplayController.readBrightnessMax();

        updatingUi = true;
        swAutoBrightness.setChecked(auto);
        updatingUi = false;

        // 滑条位置用读回来的真实值（写后被覆盖也会立刻反映出来）
        sbBrightness.setProgress(value);
        tvBrightnessValue.setText(value + " / " + DisplayController.BRIGHTNESS_MAX);

        tvBrightnessMode.setText("当前模式：" + (auto ? "自动亮度" : "手动")
                + "（screen_brightness_mode = " + mode + "）");

        tvBrightnessScale.setText("设备亮度档位上限 " + max
                + (max != DisplayController.BRIGHTNESS_MAX ? "（车机自定义档位，滑条按 0-255 写入后由系统裁剪）" : "")
                + "\n车机亮度由厂商 sv 亮度服务按昼夜回写（日 12 / 夜 9）：写后读回若被改，"
                + "会如实显示读回值并提示「已被系统覆盖」");
    }

    /** ④ 熄屏时间：当前值 + 五档按钮高亮。 */
    private void refreshTimeout() {
        final int timeout = DisplayController.readScreenOffTimeout(this);
        final int index = DisplayController.findScreenOffOptionIndex(timeout);

        if (index >= 0) {
            tvTimeoutCurrent.setText("当前：" + DisplayController.SCREEN_OFF_LABELS[index]
                    + "（" + timeout + " ms）");
        } else {
            // 不是预设档位（比如车机自己设的 15 秒）：如实显示，不高亮任何按钮
            tvTimeoutCurrent.setText("当前：" + DisplayController.formatTimeout(timeout)
                    + "（" + timeout + " ms，非预设档位）");
        }

        for (int i = 0; i < timeoutButtons.length; i++) {
            setOptionSelected(timeoutButtons[i], i == index);
        }
    }

    // =====================================================================
    // 点击处理：① 沉浸模式
    // =====================================================================

    /** 「开启 / 关闭」切换按钮：按真实状态决定是开启还是要恢复原值。 */
    private void onImmersiveToggleClicked() {
        if (DisplayController.isImmersiveFull(this)) {
            // 当前是沉浸状态 → 关闭 = 把备份的原值写回去
            doRestorePolicyControl("已关闭沉浸，policy_control 已恢复原值");
        } else {
            DisplayController.enableImmersive(this, success -> {
                if (!success) {
                    toast("设置失败（缺少 WRITE_SECURE_SETTINGS 权限？）");
                    refreshImmersive();
                    return;
                }
                // 写后读回校验：系统里真的是 immersive.full=* 才算成功
                final String actual = DisplayController.readPolicyControl(this);
                if (!DisplayController.containsImmersiveFull(actual)) {
                    toastLong("沉浸写入未生效！读回 policy_control="
                            + DisplayController.describePolicyControl(actual));
                } else {
                    toast("已开启全屏沉浸（状态栏 / 导航栏已隐藏）");
                }
                refreshImmersive();
            });
        }
    }

    /** 「恢复原值」按钮。 */
    private void onImmersiveRestoreClicked() {
        if (!DisplayController.hasPolicyBackup(this)) {
            toast("没有可恢复的原值备份（还未开启过沉浸模式）");
            return;
        }
        doRestorePolicyControl("已恢复 policy_control 原值");
    }

    /**
     * 把 policy_control 恢复成备份的原值，并做写后读回校验。
     *
     * @param okMessage 校验通过时的提示文案
     */
    private void doRestorePolicyControl(final String okMessage) {
        // 目标值要在写之前先取出来（写完后备份可能被下一次开启覆盖）
        final String expected = DisplayController.expectedPolicyAfterRestore(this);
        DisplayController.restorePolicyControl(this, success -> {
            if (!success) {
                toast("设置失败（权限不足？）");
                refreshImmersive();
                return;
            }
            final String actual = DisplayController.readPolicyControl(this);
            if (!expected.equals(actual)) {
                toastLong("恢复未生效！期望「" + DisplayController.describePolicyControl(expected)
                        + "」，实际「" + DisplayController.describePolicyControl(actual) + "」");
            } else {
                toast(okMessage);
            }
            refreshImmersive();
        });
    }

    // =====================================================================
    // 点击处理：② 屏幕旋转
    // =====================================================================

    /** 自动旋转开关：写 accelerometer_rotation，写后读回校验。 */
    private void applyAutoRotate(final boolean target) {
        DisplayController.setAutoRotateEnabled(this, target, success -> {
            if (!success) {
                toast("设置失败（权限不足？）");
                refreshRotation();
                return;
            }
            final boolean actual = DisplayController.isAutoRotateEnabled(this);
            if (actual != target) {
                toastLong("自动旋转" + (target ? "开启" : "关闭") + "未生效，当前为"
                        + (actual ? "开启" : "关闭") + "（可能被系统策略锁定）");
            } else {
                toast(target ? "已开启自动旋转" : "已关闭自动旋转（锁定当前方向）");
            }
            refreshRotation();
        });
    }

    /**
     * 角度按钮：写 user_rotation 并关闭自动旋转（两者是一组，必须一起写才生效）。
     * 写后读回校验：加速度开关必须为 0、user_rotation 必须等于目标值。
     */
    private void applyUserRotation(final int rotation) {
        DisplayController.setUserRotationLocked(this, rotation, success -> {
            if (!success) {
                toast("设置失败（权限不足？）");
                refreshRotation();
                return;
            }
            final boolean auto = DisplayController.isAutoRotateEnabled(this);
            final int actual = DisplayController.readUserRotation(this);
            if (auto) {
                toastLong("已写 user_rotation，但自动旋转仍为开启（设置未生效）");
            } else if (actual != rotation) {
                toastLong("方向写入被系统覆盖：期望 "
                        + DisplayController.rotationDegreesText(rotation) + "，实际 "
                        + DisplayController.rotationDegreesText(actual));
            } else {
                toast("已锁定方向：" + DisplayController.rotationDegreesText(rotation));
            }
            refreshRotation();
        });
    }

    // =====================================================================
    // 点击处理：③ 亮度
    // =====================================================================

    /** 自动亮度开关：写 screen_brightness_mode，写后读回校验。 */
    private void applyAutoBrightness(final boolean target) {
        DisplayController.setAutoBrightnessEnabled(this, target, success -> {
            if (!success) {
                toast("设置失败（权限不足？）");
                refreshBrightness();
                return;
            }
            final int actualMode = DisplayController.readBrightnessMode(this);
            final boolean actualAuto =
                    actualMode == DisplayController.BRIGHTNESS_MODE_AUTO;
            if (actualAuto != target) {
                toastLong("自动亮度" + (target ? "开启" : "关闭") + "未生效，当前模式为 "
                        + actualMode + "（可能被厂商亮度服务覆盖）");
            } else {
                toast(target ? "已开启自动亮度" : "已关闭自动亮度（切到手动模式）");
            }
            refreshBrightness();
        });
    }

    /**
     * 手动亮度写入（滑条松手时调用）。
     *
     * 步骤：DisplayController.setManualBrightness 会先关掉自动亮度再写 screen_brightness；
     * 这里随后做【写后读回校验】：
     * - 读回值 != 目标值 → 说明被系统 / 厂商亮度服务覆盖了，如实显示读回值并提示「已被系统覆盖」；
     * - 读回值 == 目标值 → 再挂一个延迟复核（厂商服务可能晚一点回写）。
     */
    private void applyBrightness(final int value) {
        final boolean wasAuto = DisplayController.isAutoBrightnessEnabled(this);
        DisplayController.setManualBrightness(this, value, success -> {
            if (!success) {
                toast("亮度写入失败（权限不足？）");
                refreshBrightness();
                return;
            }
            final int actual = DisplayController.readBrightness(this);
            if (actual != value) {
                // 立刻就被覆盖了：如实显示读回值
                toastLong("亮度已被系统覆盖：写入 " + value + "，读回 " + actual);
                refreshBrightness();
                return;
            }
            toast("亮度已设为 " + value + (wasAuto ? "（已同时关闭自动亮度）" : ""));
            refreshBrightness();
            // 再延迟复核一次：厂商 sv 亮度服务可能过一会儿才回写
            pendingBrightnessValue = value;
            handler.removeCallbacks(brightnessRecheck);
            handler.postDelayed(brightnessRecheck, BRIGHTNESS_RECHECK_DELAY_MS);
        });
    }

    // =====================================================================
    // 点击处理：④ 熄屏时间
    // =====================================================================

    /** 五档熄屏时间：写 screen_off_timeout，写后读回校验。 */
    private void applyScreenOffTimeout(final int millis) {
        DisplayController.setScreenOffTimeout(this, millis, success -> {
            if (!success) {
                toast("设置失败（权限不足？）");
                refreshTimeout();
                return;
            }
            final int actual = DisplayController.readScreenOffTimeout(this);
            if (actual != millis) {
                toastLong("熄屏时间被覆盖：写入 " + DisplayController.formatTimeout(millis)
                        + "，读回 " + DisplayController.formatTimeout(actual));
            } else {
                toast("熄屏时间已设为 " + DisplayController.formatTimeout(millis));
            }
            refreshTimeout();
        });
    }

    // =====================================================================
    // 界面小工具
    // =====================================================================

    /**
     * 把某个选项按钮切成「选中 / 未选中」两种样式。
     * 选中：ios_blue 填充 + 20dp 圆角的胶囊（与 bg_card 同圆角），白字；
     * 未选中：原来的白底描边卡片（@drawable/bg_card）+ ios_blue 字。
     * 因为不能新增 drawable 资源，选中态背景直接用 GradientDrawable 现画。
     */
    private void setOptionSelected(TextView view, boolean selected) {
        if (view == null) {
            return;
        }
        if (selected) {
            final int blue = color(R.color.ios_blue);
            GradientDrawable drawable = new GradientDrawable();
            drawable.setShape(GradientDrawable.RECTANGLE);
            drawable.setCornerRadius(dp(20f));
            drawable.setColor(blue);
            drawable.setStroke(Math.max(1, (int) dp(0.5f)), blue);
            view.setBackground(drawable);
            view.setTextColor(Color.WHITE);
        } else {
            view.setBackgroundResource(R.drawable.bg_card);
            view.setTextColor(color(R.color.ios_blue));
        }
    }

    /** 取颜色资源（用 ContextCompat，避免过时 API）。 */
    private int color(int colorRes) {
        return ContextCompat.getColor(this, colorRes);
    }

    /** dp 转 px。 */
    private float dp(float value) {
        return value * getResources().getDisplayMetrics().density;
    }

    /** 短 Toast。 */
    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    /** 长 Toast（报错 / 被覆盖这类信息要留够阅读时间）。 */
    private void toastLong(String message) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }
}
