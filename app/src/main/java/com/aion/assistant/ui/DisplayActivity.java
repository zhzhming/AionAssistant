package com.aion.assistant.ui;

import android.app.AlertDialog;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.CompoundButton;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.widget.SwitchCompat;
import androidx.core.content.ContextCompat;

import com.aion.assistant.R;
import com.aion.assistant.display.DisplayController;
import com.aion.assistant.tools.SystemTools;

/**
 * 「显示调优」页面 —— 车机显示相关系统设置的集中开关。
 *
 * 三张卡片（亮度调节已移除：屏幕亮度由原车自带系统调节，本助手不提供亮度功能）：
 * 1. 沉浸模式：App 内粘性沉浸（v0.5.1，不再写全局 policy_control）
 *      - 开启 → 只写 SharedPreferences 标记 app_immersive_enabled=true，
 *        ImmersiveBaseActivity 据此套 IMMERSIVE_STICKY | HIDE_NAVIGATION | FULLSCREEN；
 *        助手页面内底边上滑提供约 2 秒临时显示兜底；原生边缘手势由 ROM 处理；退出 App 自动恢复。
 *      - 关闭 → 清标记，Activity 恢复 SYSTEM_UI_FLAG_VISIBLE，系统栏立刻回来；
 *        同时兼容清理历史版本遗留的全局 policy_control 沉浸值。
 * 2. 屏幕旋转：accelerometer_rotation（自动旋转开关）+ user_rotation（0/90/180/270 四档锁定）
 * 3. 熄屏时间：screen_off_timeout 六档预设（30 秒 / 1 分钟 / 2 分钟 / 5 分钟 / 10 分钟）
 *
 * 硬规矩（本页所有写入都遵守）：
 * - 【写后读回校验】写入成功后一定再读一次真实值；
 *   不一致 → Toast 报错 + 立刻用读回值刷新界面（绝不显示「我以为写进去的值」）。
 *
 * 业务逻辑全部在 {@link DisplayController}，本类只负责「读 → 显示 → 响应点击 → 校验」。
 */
public class DisplayActivity extends ImmersiveBaseActivity {

    /** 写入后延迟复核的时间（毫秒）：全局沉浸等写入可能被系统略晚回写 */
    private static final long RECHECK_DELAY_MS = 1200L;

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

    // ---- ③ 熄屏时间卡片 ----
    private TextView tvTimeoutCurrent;
    /** 六档熄屏按钮，下标与 DisplayController.SCREEN_OFF_OPTIONS 一一对应 */
    private TextView[] timeoutButtons;

    /** 正在把「系统真实值」写进控件：此期间控件回调一律忽略，避免自己触发自己写 */
    private boolean updatingUi = false;

    /** 主线程 Handler：用于延迟复核（如全局沉浸写入是否被系统回写） */
    private final Handler handler = new Handler(Looper.getMainLooper());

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

        // ③ 熄屏时间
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

        // ③ 六档熄屏时间
        for (int i = 0; i < timeoutButtons.length; i++) {
            final int millis = DisplayController.SCREEN_OFF_OPTIONS[i];
            timeoutButtons[i].setOnClickListener(v -> applyScreenOffTimeout(millis));
        }
    }

    // =====================================================================
    // 刷新（读真实值 → 写进控件）
    // =====================================================================

    /** 全量刷新三张卡片。 */
    private void refreshAll() {
        refreshImmersive();
        refreshRotation();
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
        tvPolicyValue.setText("系统栏设置：" + DisplayController.describePolicyControl(policy)
                + (globalOn ? "（全局沉浸生效中，助手自身已排除）"
                    : DisplayController.containsImmersiveFull(policy)
                    ? "（历史遗留，点全部关闭会自动清理）" : ""));

        final String backup = DisplayController.readPolicyBackup(this);
        if (backup == null) {
            tvPolicyBackup.setText("系统栏设置原值备份：尚未备份（首次开启全局沉浸时自动备份）");
        } else {
            tvPolicyBackup.setText("系统栏设置原值备份："
                    + DisplayController.describePolicyControl(backup));
        }

        // 按钮文案跟着真实状态走，随时可点回来。
        btnImmersiveToggle.setText(on ? "关闭本 App 沉浸" : "开启本 App 沉浸");
        btnGlobalImmersiveToggle.setText(globalOn ? "关闭全局沉浸" : "开启全局沉浸");
    }

    /** ② 屏幕旋转：自动旋转开关 + 当前方向 + 角度按钮高亮。 */
    private void refreshRotation() {
        final Boolean auto = SystemTools.isAutoRotateEnabled(this);
        final int rotation = SystemTools.readUserRotationForDisplay(this);

        // 先置标记再改控件，避免 setChecked 触发监听去写系统
        updatingUi = true;
        swAutoRotate.setVisibility(auto == null ? View.GONE : View.VISIBLE);
        if (auto != null) swAutoRotate.setChecked(auto);
        updatingUi = false;

        if (auto == null) {
            tvRotationState.setText("自动旋转状态未知");
        } else if (auto) {
            tvRotationState.setText("自动旋转已开启，屏幕跟随重力传感器");
        } else if (rotation < 0) {
            tvRotationState.setText("自动旋转已关闭，锁定方向未知");
        } else {
            tvRotationState.setText("方向已锁定为 " + DisplayController.rotationDegreesText(rotation));
        }

        // 高亮 user_rotation 对应的角度按钮（这是系统里真实存着的值）
        for (int i = 0; i < rotButtons.length; i++) {
            setOptionSelected(rotButtons[i], auto != null && i == rotation);
        }
    }

    /** ③ 熄屏时间：当前值 + 六档按钮高亮。 */
    private void refreshTimeout() {
        final int timeout = DisplayController.readScreenOffTimeout(this);
        final int index = DisplayController.findScreenOffOptionIndex(timeout);

        if (index >= 0) {
            tvTimeoutCurrent.setText(timeout >= DisplayController.SCREEN_OFF_NEVER
                    ? "当前：永不（不熄屏）"
                    : "当前：" + DisplayController.SCREEN_OFF_LABELS[index]);
        } else {
            // 不是预设档位（比如车机自己设的 15 秒）：如实显示，不高亮任何按钮
            tvTimeoutCurrent.setText("当前：" + DisplayController.formatTimeout(timeout));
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
                    toastSettingsFailure("设置失败（权限不足？）");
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
                    toastSettingsFailure("设置失败（缺少权限？）");
                    refreshImmersive();
                    return;
                }
                if (!DisplayController.isAppImmersiveEnabled(this)) {
                    toastLong("沉浸写入未生效！请检查系统设置权限");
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
        appCompatImmersiveBuilder()
                .setTitle("开启全局沉浸？")
                .setMessage("所有 App 都将隐藏状态栏和导航栏（本助手除外）。\n\n"
                        + "⚠️ 风险：车机底栏（主页/空调）可能一并被隐藏，上滑未必呼得出。\n"
                        + "回不来时：长按悬浮球选「关闭全局沉浸」，或回本页点「全部关闭并恢复」。")
                .setNegativeButton("取消", null)
                .setPositiveButton("开启", (dialog, which) -> doEnableGlobalImmersive())
                .show();
    }

    private void doEnableGlobalImmersive() {
        DisplayController.enableGlobalImmersive(this, success -> {
            if (!success) {
                toastSettingsFailure("全局沉浸写入失败（权限不足？）");
                refreshImmersive();
                return;
            }
            if (!DisplayController.isGlobalImmersiveEnabled(this)) {
                toastLong("全局沉浸未生效！系统栏设置="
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
                    toastLong("全局沉浸已被系统覆盖：系统栏设置="
                            + DisplayController.describePolicyControl(
                                    DisplayController.readPolicyControl(this)));
                }
                refreshImmersive();
            }, RECHECK_DELAY_MS);
        });
    }

    private void doDisableGlobalImmersive(final String okMessage) {
        DisplayController.disableGlobalImmersive(this, success -> {
            if (!success) {
                toastSettingsFailure("关闭全局沉浸失败（权限不足？）");
            } else if (DisplayController.isGlobalImmersiveEnabled(this)) {
                toastLong("关闭全局沉浸未生效！系统栏设置="
                        + DisplayController.describePolicyControl(
                                DisplayController.readPolicyControl(this)));
            } else {
                toast(okMessage);
            }
            refreshImmersive();
        });
    }

    /** 「全部关闭并恢复」：本 App + 全局沉浸一起关，policy_control 恢复原值（紧急出口，不受历史隔离阻断）。 */
    private void onImmersiveRestoreClicked() {
        DisplayController.emergencyExitAllImmersive(this, success -> {
            boolean appOn = DisplayController.isAppImmersiveEnabled(this);
            String policy = DisplayController.readPolicyControl(this);
            boolean anyImmersive = !DisplayController.stripImmersiveRules(policy).equals(policy);
            if (!success || appOn || anyImmersive) {
                toastSettingsFailure("全部关闭未确认：" + DisplayController.describePolicyControl(policy));
            } else toast("已全部关闭沉浸并恢复系统栏");
            applyImmersiveFullscreen();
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
                toastSettingsFailure("设置失败（权限不足？）");
                refreshRotation();
                return;
            }
            final Boolean actual = SystemTools.isAutoRotateEnabled(this);
            if (actual == null) {
                toastLong("自动旋转状态未知");
            } else if (actual != target) {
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
                toastSettingsFailure("设置失败（权限不足？）");
                refreshRotation();
                return;
            }
            final Boolean auto = SystemTools.isAutoRotateEnabled(this);
            final int actual = SystemTools.readUserRotationForDisplay(this);
            if (auto == null || actual < 0) {
                toastLong("旋转方向状态未知");
            } else if (auto) {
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
    // 点击处理：③ 熄屏时间
    // =====================================================================

    /** 六档熄屏时间：写 screen_off_timeout，写后读回校验。 */
    private void applyScreenOffTimeout(final int millis) {
        DisplayController.setScreenOffTimeout(this, millis, success -> {
            if (!success) {
                toastSettingsFailure("设置失败（权限不足？）");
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

    private void toastSettingsFailure(String fallback) {
        toastLong(DisplayController.settingsFailureMessage(this, fallback));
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
