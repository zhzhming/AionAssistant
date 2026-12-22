package com.aion.assistant.ui;

import android.app.AlertDialog;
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
 * 1. 沉浸模式：App 内粘性沉浸（v0.5.1，不再写全局 policy_control）
 *      - 开启 → 只写 SharedPreferences 标记 app_immersive_enabled=true，
 *        ImmersiveBaseActivity 据此套 IMMERSIVE_STICKY | HIDE_NAVIGATION | FULLSCREEN；
 *        从屏幕底部上滑临时显示状态栏 / 导航栏，约 2 秒后自动隐藏；退出 App 自动恢复。
 *      - 关闭 → 清标记，Activity 恢复 SYSTEM_UI_FLAG_VISIBLE，系统栏立刻回来；
 *        同时兼容清理历史版本遗留的全局 policy_control 沉浸值。
 * 2. 屏幕旋转：accelerometer_rotation（自动旋转开关）+ user_rotation（0/90/180/270 四档锁定）
 * 3. 亮度：screen_brightness_mode（自动亮度开关）+ screen_brightness（滑条，松手才写）
 *      v0.5.2 / B-005：滑条上限跟着「本机真实档位上限」走 ——
 *      车机（德赛 sv 亮度服务，persist.sv.brightness.*）是 0-15 级，标准 AOSP 是 0-255。
 *      以前固定 0-255，车机上写进去的值远超档位被裁剪 / 覆盖 → 用户拖滑条「不生效」。
 * 4. 熄屏时间：screen_off_timeout 六档预设（30 秒 / 1 分钟 / 2 分钟 / 5 分钟 / 10 分钟）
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
    private TextView tvGlobalImmersiveState;
    private TextView btnGlobalImmersiveToggle;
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
    /** 六档熄屏按钮，下标与 DisplayController.SCREEN_OFF_OPTIONS 一一对应 */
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
        tvGlobalImmersiveState = findViewById(R.id.tv_global_immersive_state);
        btnGlobalImmersiveToggle = findViewById(R.id.btn_global_immersive_toggle);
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
                findViewById(R.id.btn_timeout_10m),
                findViewById(R.id.btn_timeout_never)
        };
    }

    private void bindListeners() {
        // 返回
        findViewById(R.id.tv_back).setOnClickListener(v -> finish());

        // ① 沉浸模式：开启 / 关闭（切换） + 恢复原值
        btnImmersiveToggle.setOnClickListener(v -> onImmersiveToggleClicked());
        btnGlobalImmersiveToggle.setOnClickListener(v -> onGlobalImmersiveToggleClicked());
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
                    // 拖动时实时显示，让手指和数字对得上（上限用滑条自己的 max：车机 15 / 标准 255）
                    tvBrightnessValue.setText(progress + " / " + seekBar.getMax());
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

        // ④ 六档熄屏时间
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

    /** ① 沉浸模式双开关：本 App 标记 + 全局 policy_control 读回（状态以真实值为准）。 */
    private void refreshImmersive() {
        final boolean on = DisplayController.isAppImmersiveEnabled(this);
        final boolean globalOn = DisplayController.isGlobalImmersiveEnabled(this);

        tvImmersiveState.setText(on ? "已开启" : "未开启");
        tvImmersiveState.setTextColor(color(on ? R.color.ios_green : R.color.ios_subtext));
        tvGlobalImmersiveState.setText(globalOn ? "已开启" : "未开启");
        tvGlobalImmersiveState.setTextColor(color(globalOn ? R.color.ios_green : R.color.ios_subtext));

        final String policy = DisplayController.readPolicyControl(this);
        tvPolicyValue.setText("系统 policy_control：" + DisplayController.describePolicyControl(policy)
                + (globalOn ? "（全局沉浸生效中，助手自身已排除）"
                    : DisplayController.containsImmersiveFull(policy)
                    ? "（历史遗留，点全部关闭会自动清理）" : ""));

        final String backup = DisplayController.readPolicyBackup(this);
        if (backup == null) {
            tvPolicyBackup.setText("policy_control 原值备份：尚未备份（首次开启全局沉浸时自动备份）");
        } else {
            tvPolicyBackup.setText("policy_control 原值备份："
                    + DisplayController.describePolicyControl(backup));
        }

        // 按钮文案跟着真实状态走，随时可点回来。
        btnImmersiveToggle.setText(on ? "关闭本 App 沉浸" : "开启本 App 沉浸");
        btnGlobalImmersiveToggle.setText(globalOn ? "关闭全局沉浸" : "开启全局沉浸");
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
        // v0.5.2 / B-005：用「本机真实档位上限」—— 车机（sv 亮度服务）0-15 级，标准 AOSP 0-255
        final int max = DisplayController.getBrightnessMax(this);
        final boolean vendorScale = DisplayController.isVendorBrightnessScale();
        // 系统里存的值可能超出档位（别处写进来的 / 厂商服务写的），滑条最多顶到 max
        final int shown = Math.max(DisplayController.BRIGHTNESS_MIN, Math.min(value, max));

        updatingUi = true;
        swAutoBrightness.setChecked(auto);
        // 滑条上限必须先设好，再 setProgress（否则进度会被旧的 255 上限收敛）
        sbBrightness.setMax(max);
        sbBrightness.setProgress(shown);
        updatingUi = false;

        // 滑条位置用读回来的真实值（写后被覆盖也会立刻反映出来）
        tvBrightnessValue.setText(shown + " / " + max
                + (value > max ? "（系统值 " + value + " 超出档位）" : ""));

        tvBrightnessMode.setText("当前模式：" + (auto ? "自动亮度" : "手动")
                + "（screen_brightness_mode = " + mode + "）");

        if (vendorScale) {
            tvBrightnessScale.setText("亮度档位：0–" + max + " 级（车机厂商档位，读自 persist.sv.brightness.day/night.last.value = "
                    + DisplayController.readVendorBrightnessLevel() + "）"
                    + "\n滑条已按 0–" + max + " 级写入 screen_brightness；车机亮度由厂商 sv 亮度服务按昼夜回写"
                    + "（日 12 / 夜 9）：写后读回若被改，会如实显示读回值并提示「已被系统覆盖」");
        } else {
            tvBrightnessScale.setText("亮度档位：0–" + max + "（AOSP config_screenBrightnessSettingMaximum）"
                    + "\n拖动滑条松手后写入 screen_brightness（0–" + max + "）；写后读回若被系统改动，"
                    + "会如实显示读回值并提示「已被系统覆盖」");
        }
    }

    /** ④ 熄屏时间：当前值 + 六档按钮高亮。 */
    private void refreshTimeout() {
        final int timeout = DisplayController.readScreenOffTimeout(this);
        final int index = DisplayController.findScreenOffOptionIndex(timeout);

        if (index >= 0) {
            tvTimeoutCurrent.setText(timeout >= DisplayController.SCREEN_OFF_NEVER
                    ? "当前：永不（不熄屏）"
                    : "当前：" + DisplayController.SCREEN_OFF_LABELS[index]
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

    /** 本 App 沉浸切换：只影响本助手，不动全局 policy_control。 */
    private void onImmersiveToggleClicked() {
        if (DisplayController.isAppImmersiveEnabled(this)) {
            DisplayController.restorePolicyControl(this, success -> {
                if (!success) {
                    toast("设置失败（权限不足？）");
                } else if (DisplayController.isAppImmersiveEnabled(this)) {
                    toastLong("关闭本 App 沉浸未生效！");
                } else {
                    toast("已关闭本 App 沉浸");
                }
                applyImmersiveFullscreen();
                refreshImmersive();
            });
        } else {
            DisplayController.enableImmersive(this, success -> {
                if (!success) {
                    toast("设置失败（缺少权限？）");
                    refreshImmersive();
                    return;
                }
                if (!DisplayController.isAppImmersiveEnabled(this)) {
                    toastLong("沉浸写入未生效！app_immersive_enabled 未写入");
                } else {
                    applyImmersiveFullscreen();
                    toast("已开启本 App 沉浸（只在本助手内全屏，退出自动恢复）");
                }
                refreshImmersive();
            });
        }
    }

    /** 全局沉浸切换：开启前弹风险确认；写后读回 + 延迟复核厂商回写。 */
    private void onGlobalImmersiveToggleClicked() {
        if (DisplayController.isGlobalImmersiveEnabled(this)) {
            doDisableGlobalImmersive("已关闭全局沉浸，系统栏已恢复");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("开启全局沉浸？")
                .setMessage("所有 App 都将隐藏状态栏和导航栏（本助手除外，开关够得着）。\n\n"
                        + "⚠️ 风险：车机底栏（主页/空调）可能一并被隐藏，上滑未必呼得出。\n"
                        + "回不来时：长按悬浮球选「关闭全局沉浸」，或回本页点「全部关闭并恢复」。")
                .setNegativeButton("取消", null)
                .setPositiveButton("开启", (dialog, which) -> doEnableGlobalImmersive())
                .show();
    }

    private void doEnableGlobalImmersive() {
        DisplayController.enableGlobalImmersive(this, success -> {
            if (!success) {
                toast("全局沉浸写入失败（权限不足？）");
                refreshImmersive();
                return;
            }
            if (!DisplayController.isGlobalImmersiveEnabled(this)) {
                toastLong("全局沉浸未生效！policy_control="
                        + DisplayController.describePolicyControl(
                                DisplayController.readPolicyControl(this)));
                refreshImmersive();
                return;
            }
            toast("已开启全局沉浸（助手自身已排除）");
            refreshImmersive();
            // 延迟复核：厂商可能晚一步回写 policy_control
            handler.postDelayed(() -> {
                if (!DisplayController.isGlobalImmersiveEnabled(this)) {
                    toastLong("全局沉浸已被系统覆盖：policy_control="
                            + DisplayController.describePolicyControl(
                                    DisplayController.readPolicyControl(this)));
                }
                refreshImmersive();
            }, BRIGHTNESS_RECHECK_DELAY_MS);
        });
    }

    private void doDisableGlobalImmersive(final String okMessage) {
        DisplayController.disableGlobalImmersive(this, success -> {
            if (!success) {
                toast("关闭全局沉浸失败（权限不足？）");
            } else if (DisplayController.isGlobalImmersiveEnabled(this)) {
                toastLong("关闭全局沉浸未生效！policy_control="
                        + DisplayController.describePolicyControl(
                                DisplayController.readPolicyControl(this)));
            } else {
                toast(okMessage);
            }
            refreshImmersive();
        });
    }

    /** 「全部关闭并恢复」：本 App + 全局沉浸一起关，policy_control 恢复原值（紧急出口）。 */
    private void onImmersiveRestoreClicked() {
        DisplayController.restorePolicyControl(this, appSuccess ->
                DisplayController.disableGlobalImmersive(this, globalSuccess -> {
                    final boolean appOn = DisplayController.isAppImmersiveEnabled(this);
                    final boolean globalOn = DisplayController.isGlobalImmersiveEnabled(this);
                    if (!appSuccess || !globalSuccess || appOn || globalOn) {
                        toastLong("全部关闭未完全生效：本App=" + appOn + "，全局=" + globalOn
                                + "，policy_control=" + DisplayController.describePolicyControl(
                                        DisplayController.readPolicyControl(this)));
                    } else {
                        toast("已全部关闭并恢复系统栏");
                    }
                    applyImmersiveFullscreen();
                    refreshImmersive();
                }));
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
        // v0.5.2 / B-005：按「本机真实档位上限」clamp（车机 0-15 / 标准 0-255），
        // 写进去的值一定落在车机认得的档位里，不会再被裁剪成「没反应」。
        final int max = DisplayController.getBrightnessMax(this);
        final boolean vendorScale = DisplayController.isVendorBrightnessScale();
        final int target = Math.max(DisplayController.BRIGHTNESS_MIN, Math.min(value, max));
        final boolean wasAuto = DisplayController.isAutoBrightnessEnabled(this);
        DisplayController.setManualBrightness(this, target, success -> {
            if (!success) {
                toast("亮度写入失败（权限不足？）");
                refreshBrightness();
                return;
            }
            final int actual = DisplayController.readBrightness(this);
            if (actual != target) {
                // 立刻就被覆盖了：如实显示读回值
                toastLong("亮度已被系统覆盖：写入 " + target + " / " + max + "，读回 " + actual
                        + (vendorScale ? "（厂商 sv 亮度服务按昼夜回写日 12 / 夜 9）" : ""));
                refreshBrightness();
                return;
            }
            toast("亮度已设为 " + target + " / " + max
                    + (wasAuto ? "（已同时关闭自动亮度）" : ""));
            refreshBrightness();
            // 再延迟复核一次：厂商 sv 亮度服务可能过一会儿才回写
            pendingBrightnessValue = target;
            handler.removeCallbacks(brightnessRecheck);
            handler.postDelayed(brightnessRecheck, BRIGHTNESS_RECHECK_DELAY_MS);
        });
    }

    // =====================================================================
    // 点击处理：④ 熄屏时间
    // =====================================================================

    /** 六档熄屏时间：写 screen_off_timeout，写后读回校验。 */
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
            final int blue = ThemeManager.palette(this).accent; // 跟随当前配色，深色下不刺眼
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
