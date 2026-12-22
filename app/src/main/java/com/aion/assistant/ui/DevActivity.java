package com.aion.assistant.ui;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;
import android.view.View;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.aion.assistant.R;
import com.aion.assistant.boottask.BootTaskExecutor;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 开发调试页（DevActivity）—— 预设快捷命令，避免开发时手敲长命令。
 *
 * <p>定位：ShellActivity 能执行任意命令；本页只放「车机上线后即时排查」最常用的预设按钮。
 * 只读查询走 {@link BootTaskExecutor#execResult(String, long)}（与开机任务同一套超时保护、
 * 同样把 stdout/stderr 合并），在后台线程执行，结果回主线程追加到下方等宽输出区。</p>
 *
 * <p><b>写操作为什么优先用 Settings API 而不是 {@code settings put} 命令：</b>
 * redroid 实测（uid10074 普通身份）执行 {@code settings put global policy_control ''}
 * 报 {@code Security exception: You either need MANAGE_USERS or CREATE_USERS permission}，
 * 命令通道的身份校验和 App 持有的权限是两条路。本 App 持有 WRITE_SECURE_SETTINGS
 * （platform 签名 uid=1000），直接调 {@link Settings} API 才是被授权的路径。
 * 因此写操作顺序为：二次确认 → Settings API 直写（try/catch）→ 失败才回退 shell → 读回确认。</p>
 *
 * <p>安全约束：</p>
 * <ul>
 *   <li>本页不进主界面可见入口 —— 入口由 MainActivity 侧「长按 5 秒」的隐藏手势提供，
 *       本类不修改 MainActivity / Manifest；</li>
 *   <li>顶部常驻醒目警示条；</li>
 *   <li>所有写操作必须二次确认弹窗，且写后立刻读回、提供「读回当前设置值」按钮；</li>
 *   <li>执行中禁用所有命令按钮，防止连点；输出支持一键复制到剪贴板，方便贴给分析方。</li>
 * </ul>
 */
public class DevActivity extends ImmersiveBaseActivity {

    private static final String TAG = "DevActivity";

    /** onSaveInstanceState key：本次会话的累积输出 */
    private static final String STATE_OUTPUT = "state_output";

    /** 实时短命令的超时（比开机任务的 15s 默认值短，避免卡住 UI 太久） */
    private static final long DEV_TIMEOUT_MS = 5000L;

    /** 输出区最多保留的字符数，防止长时间调试把内存撑爆 */
    private static final int MAX_OUTPUT_CHARS = 20000;

    private static final String WELCOME =
            "Aion Assistant · 开发调试页\n"
                    + "仅供开发者使用；误操作可能影响车机，改完记得还原。\n"
                    + "只读查询：/system/bin/sh -c 执行（stdout + stderr 合并）。\n"
                    + "写操作：优先 Settings API 直写，失败才回退 shell，写后自动读回确认。\n\n";

    // ---- 只读查询命令 ----
    private static final String CMD_ID = "id";
    private static final String CMD_POLICY = "settings get global policy_control";
    private static final String CMD_NIGHT = "settings get secure ui_night_mode";
    private static final String CMD_BRIGHTNESS =
            "settings get system screen_brightness; settings get system screen_brightness_mode";
    private static final String CMD_VENDOR_BRIGHTNESS =
            "getprop persist.sv.brightness.day.last.value; getprop persist.sv.brightness.night.last.value";
    private static final String CMD_FOREGROUND =
            "dumpsys activity activities | grep mResumedActivity | head -1";
    private static final String CMD_LOGCAT = "logcat -d -t 80 -v time";
    private static final String CMD_LOGCAT_FILTERED =
            "logcat -d -t 80 -v time -s DayNightController:D AionDisplay:*";
    private static final String CMD_WALLPAPER = "dumpsys wallpaper | head -30";

    // ---- 写操作：Java Settings API 直写失败时的 shell 回退命令 ----
    private static final String CMD_CLEAR_POLICY = "settings put global policy_control ''";
    private static final String CMD_SET_DAY = "settings put secure ui_night_mode 1";
    private static final String CMD_SET_NIGHT = "settings put secure ui_night_mode 2";

    /** 写操作涉及的 Settings key 与取值 */
    private static final String KEY_POLICY_CONTROL = "policy_control";
    private static final String KEY_UI_NIGHT_MODE = "ui_night_mode";
    private static final int NIGHT_MODE_DAY = 1;
    private static final int NIGHT_MODE_NIGHT = 2;

    /** 写操作类型：决定用 Settings API 写哪个命名空间、失败时回退哪条 shell 命令 */
    private enum WriteKind {
        /** 清沉浸：Settings.Global.policy_control = "" */
        CLEAR_POLICY,
        /** 设昼夜：Settings.Secure.ui_night_mode = 1（日间） */
        NIGHT_DAY,
        /** 设昼夜：Settings.Secure.ui_night_mode = 2（夜间） */
        NIGHT_NIGHT
    }

    /** 读回按钮：shell 侧交叉验证用的三条命令 */
    private static final String[] READBACK_COMMANDS = new String[]{
            CMD_POLICY,
            CMD_NIGHT,
            "settings get system screen_brightness"
    };

    private TextView mTvOutput;
    private ScrollView mSvOutput;

    /** 本次会话累积的输出 */
    private final StringBuilder mSessionLog = new StringBuilder();

    /** 所有会触发命令的按钮，执行时统一禁用防连点 */
    private View[] mCommandViews;

    private volatile boolean mRunning = false;

    private final SimpleDateFormat mTimeFormat =
            new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_dev);

        mTvOutput = findViewById(R.id.tv_output);
        mSvOutput = findViewById(R.id.sv_output);

        // 顶部返回
        findViewById(R.id.tv_back).setOnClickListener(v -> finish());

        // ① 只读查询：点一下就执行
        bindCommand(R.id.btn_id, CMD_ID);
        bindCommand(R.id.btn_policy, CMD_POLICY);
        bindCommand(R.id.btn_night, CMD_NIGHT);
        bindCommand(R.id.btn_brightness, CMD_BRIGHTNESS);
        bindCommand(R.id.btn_vendor_brightness, CMD_VENDOR_BRIGHTNESS);
        bindCommand(R.id.btn_foreground, CMD_FOREGROUND);
        bindCommand(R.id.btn_logcat, CMD_LOGCAT);
        bindCommand(R.id.btn_logcat_filtered, CMD_LOGCAT_FILTERED);
        bindCommand(R.id.btn_wallpaper, CMD_WALLPAPER);

        // ② 写操作：二次确认后，优先 Settings API 直写（失败才回退 shell），写后读回
        bindWrite(R.id.btn_clear_policy, WriteKind.CLEAR_POLICY,
                "清除全局沉浸 policy_control", "把 policy_control 置空，用于沉浸把界面锁死时救场。",
                "Settings.Global.putString(policy_control, \"\")"
                        + "（失败回退：settings put global policy_control ''）");
        bindWrite(R.id.btn_day, WriteKind.NIGHT_DAY,
                "强制设为日间模式", "ui_night_mode = 1，车机会保持日间配色。",
                "Settings.Secure.putInt(ui_night_mode, 1)"
                        + "（失败回退：settings put secure ui_night_mode 1）");
        bindWrite(R.id.btn_night_mode, WriteKind.NIGHT_NIGHT,
                "强制设为夜间模式", "ui_night_mode = 2，车机会保持夜间配色。",
                "Settings.Secure.putInt(ui_night_mode, 2)"
                        + "（失败回退：settings put secure ui_night_mode 2）");

        // 写操作对应的读回按钮（Settings API 读回 + shell 交叉验证）
        findViewById(R.id.btn_readback).setOnClickListener(v -> runReadback());

        // ③ 快捷跳转 / 工具
        findViewById(R.id.btn_open_shell).setOnClickListener(v -> {
            try {
                startActivity(new Intent(this, ShellActivity.class));
            } catch (Exception e) {
                Toast.makeText(this, "打开 Shell 失败：" + e.getMessage(), Toast.LENGTH_SHORT).show();
            }
        });
        findViewById(R.id.btn_copy_output).setOnClickListener(v -> copyOutput());
        findViewById(R.id.btn_clear_output).setOnClickListener(v -> clearOutput());

        mCommandViews = new View[]{
                findViewById(R.id.btn_id), findViewById(R.id.btn_policy),
                findViewById(R.id.btn_night), findViewById(R.id.btn_brightness),
                findViewById(R.id.btn_vendor_brightness), findViewById(R.id.btn_foreground),
                findViewById(R.id.btn_logcat), findViewById(R.id.btn_logcat_filtered),
                findViewById(R.id.btn_wallpaper), findViewById(R.id.btn_clear_policy),
                findViewById(R.id.btn_readback), findViewById(R.id.btn_day),
                findViewById(R.id.btn_night_mode)
        };

        String restored = savedInstanceState == null ? null : savedInstanceState.getString(STATE_OUTPUT);
        if (!TextUtils.isEmpty(restored)) {
            mSessionLog.append(restored);
            mTvOutput.setText(mSessionLog.toString());
            scrollToBottom();
        } else {
            mTvOutput.setText(WELCOME);
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putString(STATE_OUTPUT, mSessionLog.toString());
    }

    /* ================================ 按钮绑定 ================================ */

    /** 只读按钮：直接执行。 */
    private void bindCommand(int id, final String command) {
        findViewById(id).setOnClickListener(v -> runCommands(new String[]{command}));
    }

    /**
     * 写操作按钮：先弹二次确认（保持原弹窗样式），确认后才执行。
     *
     * @param kind     写操作类型，决定用 Settings API 写哪个命名空间、失败回退哪条 shell 命令
     * @param execDesc 弹窗里展示给开发者的「将执行」说明
     */
    private void bindWrite(int id, final WriteKind kind, final String title,
                           final String warning, final String execDesc) {
        findViewById(id).setOnClickListener(v -> {
            if (mRunning) {
                Toast.makeText(this, "上一条命令还在执行中…", Toast.LENGTH_SHORT).show();
                return;
            }
            appCompatImmersiveBuilder()
                    .setTitle("⚠ 写操作二次确认")
                    .setMessage(title + "\n\n" + warning
                            + "\n\n将执行：" + execDesc
                            + "\n\n仅开发者使用，改完记得还原。确认继续？")
                    .setPositiveButton("确认执行", (dialog, which) -> runWrite(kind))
                    .setNegativeButton("取消", null)
                    .show();
        });
    }

    /* ================================ 只读命令执行 ================================ */

    /** 在后台线程顺序执行多条命令，每条结果都带时间戳与命令回显追加到输出区。 */
    private void runCommands(final String[] commands) {
        if (mRunning) {
            Toast.makeText(this, "上一条命令还在执行中…", Toast.LENGTH_SHORT).show();
            return;
        }
        mRunning = true;
        setCommandButtonsEnabled(false);

        new Thread(() -> {
            StringBuilder batch = new StringBuilder();
            for (String cmd : commands) {
                // 复用 BootTaskExecutor：超时保护 + stdout/stderr 合并，与 ShellActivity 一致
                BootTaskExecutor.Result result = BootTaskExecutor.execResult(cmd, DEV_TIMEOUT_MS);
                batch.append("── ").append(mTimeFormat.format(new Date())).append(" ──\n")
                        .append(result.toDisplayText()).append("\n");
            }
            final String text = batch.toString();
            runOnUiThread(() -> {
                mRunning = false;
                setCommandButtonsEnabled(true);
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                appendOutput(text);
            });
        }, "dev-shortcut-cmd").start();
    }

    /* ================================ 写操作（Settings API 优先） ================================ */

    /**
     * 在后台线程执行写操作：Settings API 直写 → 读回；直写失败才回退 shell → 再读回。
     * 结果回主线程追加到输出区（执行期间按钮保持禁用，防止连点）。
     */
    private void runWrite(final WriteKind kind) {
        if (mRunning) {
            Toast.makeText(this, "上一条命令还在执行中…", Toast.LENGTH_SHORT).show();
            return;
        }
        mRunning = true;
        setCommandButtonsEnabled(false);

        new Thread(() -> {
            String text;
            try {
                text = executeWrite(kind);
            } catch (Throwable t) {
                text = "── " + mTimeFormat.format(new Date()) + " ──\n"
                        + "写操作异常：" + describe(t) + "\n";
            }
            final String out = text;
            runOnUiThread(() -> {
                mRunning = false;
                setCommandButtonsEnabled(true);
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                appendOutput(out);
            });
        }, "dev-shortcut-write").start();
    }

    /**
     * 执行一次写操作并拼出日志文本。
     *
     * <p>每一步先走 Java Settings API（try/catch，返回 false 或抛异常都算失败），
     * 失败才回退 shell 命令；无论走哪条路，最后都用 Settings API 读回真实值并比对。</p>
     */
    private String executeWrite(WriteKind kind) {
        StringBuilder sb = new StringBuilder();
        sb.append("── ").append(mTimeFormat.format(new Date())).append(" ──\n");

        switch (kind) {
            case CLEAR_POLICY: {
                sb.append("写操作：清除全局沉浸 policy_control\n");

                boolean ok = false;
                String err = null;
                try {
                    ok = Settings.Global.putString(getContentResolver(), KEY_POLICY_CONTROL, "");
                } catch (Exception e) {
                    err = describe(e);
                    Log.w(TAG, "Settings.Global.putString(policy_control) 异常: " + e);
                }
                if (ok) {
                    sb.append("已通过 Settings API 清除（Settings.Global.putString(\"policy_control\", \"\")）\n");
                } else {
                    sb.append(err != null
                            ? "Settings API 直写异常：" + err
                            : "Settings API 直写返回 false")
                            .append(" → 回退 shell：").append(CMD_CLEAR_POLICY).append("\n");
                    sb.append(execShell(CMD_CLEAR_POLICY));
                }

                // 读回确认
                String actual = readGlobalString(KEY_POLICY_CONTROL);
                sb.append("读回 Settings.Global.getString(\"policy_control\") = ")
                        .append(globalStringDisplay(actual)).append("\n");
                if (actual == null || actual.isEmpty()) {
                    sb.append("✔ 读回一致：policy_control 已为空\n");
                } else {
                    sb.append("⚠ 读回不一致：policy_control 仍为 \"").append(actual).append("\"\n");
                }
                break;
            }
            case NIGHT_DAY:
            case NIGHT_NIGHT: {
                final int target = (kind == WriteKind.NIGHT_DAY) ? NIGHT_MODE_DAY : NIGHT_MODE_NIGHT;
                final String fallbackCmd = (target == NIGHT_MODE_DAY) ? CMD_SET_DAY : CMD_SET_NIGHT;
                sb.append("写操作：设昼夜为").append(target == NIGHT_MODE_DAY ? "日间" : "夜间")
                        .append("（ui_night_mode = ").append(target).append("）\n");

                boolean ok = false;
                String err = null;
                try {
                    ok = Settings.Secure.putInt(getContentResolver(), KEY_UI_NIGHT_MODE, target);
                } catch (Exception e) {
                    err = describe(e);
                    Log.w(TAG, "Settings.Secure.putInt(ui_night_mode) 异常: " + e);
                }
                if (ok) {
                    sb.append("已通过 Settings API 写入（Settings.Secure.putInt(\"ui_night_mode\", ")
                            .append(target).append(")）\n");
                } else {
                    sb.append(err != null
                            ? "Settings API 直写异常：" + err
                            : "Settings API 直写返回 false")
                            .append(" → 回退 shell：").append(fallbackCmd).append("\n");
                    sb.append(execShell(fallbackCmd));
                }

                // 读回确认
                int actual = readSecureInt(KEY_UI_NIGHT_MODE, Integer.MIN_VALUE);
                sb.append("读回 Settings.Secure.getInt(\"ui_night_mode\", -1) = ")
                        .append(nightModeDisplay(actual)).append("\n");
                if (actual == target) {
                    sb.append("✔ 读回一致：ui_night_mode = ").append(target).append("\n");
                } else {
                    sb.append("⚠ 读回不一致：期望 ").append(target).append("，实际 ").append(actual).append("\n");
                }
                break;
            }
            default:
                sb.append("未知的写操作类型：").append(kind).append("\n");
                break;
        }
        return sb.toString();
    }

    /** 回退 shell：用 BootTaskExecutor 执行一条命令（超时保护 + stdout/stderr 合并）。 */
    private String execShell(String command) {
        BootTaskExecutor.Result result = BootTaskExecutor.execResult(command, DEV_TIMEOUT_MS);
        return result.toDisplayText() + "\n";
    }

    /* ================================ 读回 ================================ */

    /** 「读回当前设置值」：先用 Settings API 读回（任何身份都允许读），再附 shell 交叉验证。 */
    private void runReadback() {
        if (mRunning) {
            Toast.makeText(this, "上一条命令还在执行中…", Toast.LENGTH_SHORT).show();
            return;
        }
        mRunning = true;
        setCommandButtonsEnabled(false);

        new Thread(() -> {
            StringBuilder batch = new StringBuilder();
            batch.append("── ").append(mTimeFormat.format(new Date())).append(" ──\n");
            batch.append("【Settings API 读回】\n");
            batch.append("Settings.Global.getString(\"policy_control\") = ")
                    .append(globalStringDisplay(readGlobalString(KEY_POLICY_CONTROL))).append("\n");
            batch.append("Settings.Secure.getInt(\"ui_night_mode\", -1) = ")
                    .append(nightModeDisplay(readSecureInt(KEY_UI_NIGHT_MODE, -1))).append("\n");
            batch.append("Settings.System.getInt(\"screen_brightness\", -1) = ")
                    .append(readSystemInt("screen_brightness", -1)).append("\n");
            batch.append("Settings.System.getInt(\"screen_brightness_mode\", -1) = ")
                    .append(readSystemInt("screen_brightness_mode", -1)).append("\n");
            batch.append("【shell 读回（交叉验证）】\n");
            for (String cmd : READBACK_COMMANDS) {
                BootTaskExecutor.Result result = BootTaskExecutor.execResult(cmd, DEV_TIMEOUT_MS);
                batch.append(result.toDisplayText()).append("\n");
            }
            final String text = batch.toString();
            runOnUiThread(() -> {
                mRunning = false;
                setCommandButtonsEnabled(true);
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                appendOutput(text);
            });
        }, "dev-shortcut-readback").start();
    }

    /** 读 Settings.Global 字符串，异常返回 null。 */
    private String readGlobalString(String key) {
        try {
            return Settings.Global.getString(getContentResolver(), key);
        } catch (Exception e) {
            Log.w(TAG, "Settings.Global.getString(" + key + ") 异常: " + e);
            return null;
        }
    }

    /** 读 Settings.Secure 整型，异常返回 fallback。 */
    private int readSecureInt(String key, int fallback) {
        try {
            return Settings.Secure.getInt(getContentResolver(), key, fallback);
        } catch (Exception e) {
            Log.w(TAG, "Settings.Secure.getInt(" + key + ") 异常: " + e);
            return fallback;
        }
    }

    /** 读 Settings.System 整型，异常返回 fallback。 */
    private int readSystemInt(String key, int fallback) {
        try {
            return Settings.System.getInt(getContentResolver(), key, fallback);
        } catch (Exception e) {
            Log.w(TAG, "Settings.System.getInt(" + key + ") 异常: " + e);
            return fallback;
        }
    }

    /** policy_control 值的展示格式。 */
    private static String globalStringDisplay(String value) {
        if (value == null) {
            return "(null · 未设置)";
        }
        if (value.isEmpty()) {
            return "\"\"（空字符串 · 已清除）";
        }
        return "\"" + value + "\"";
    }

    /** ui_night_mode 值的展示格式（1=日间，2=夜间，0=跟随系统）。 */
    private static String nightModeDisplay(int value) {
        if (value < 0) {
            return value + "（未设置 / 读取失败）";
        }
        String label;
        if (value == NIGHT_MODE_DAY) {
            label = "日间";
        } else if (value == NIGHT_MODE_NIGHT) {
            label = "夜间";
        } else if (value == 0) {
            label = "跟随系统（自动）";
        } else {
            label = "未知";
        }
        return value + "（" + label + "）";
    }

    /** 异常描述，方便在输出区里看清失败原因。 */
    private static String describe(Throwable t) {
        String msg = t.getMessage();
        return t.getClass().getSimpleName() + (TextUtils.isEmpty(msg) ? "" : ": " + msg);
    }

    /** 执行期间禁用所有命令按钮，防止连点导致并发写系统设置。 */
    private void setCommandButtonsEnabled(boolean enabled) {
        if (mCommandViews == null) {
            return;
        }
        for (View v : mCommandViews) {
            v.setEnabled(enabled);
            v.setAlpha(enabled ? 1.0f : 0.45f);
        }
    }

    /* ================================ 输出区 ================================ */

    /** 追加输出、限制总长度并滚到底部。 */
    private void appendOutput(String text) {
        mSessionLog.append(text);
        if (mSessionLog.length() > MAX_OUTPUT_CHARS) {
            // 保留最近的内容，避免长时间调试无限增长
            mSessionLog.delete(0, mSessionLog.length() - MAX_OUTPUT_CHARS);
        }
        mTvOutput.setText(mSessionLog.toString());
        scrollToBottom();
    }

    private void scrollToBottom() {
        mSvOutput.post(() -> mSvOutput.fullScroll(View.FOCUS_DOWN));
    }

    private void clearOutput() {
        mSessionLog.setLength(0);
        mTvOutput.setText(WELCOME);
        Toast.makeText(this, "已清空输出", Toast.LENGTH_SHORT).show();
    }

    /** 把全部输出复制到剪贴板，方便贴给分析方。 */
    private void copyOutput() {
        String text = mSessionLog.toString();
        if (TextUtils.isEmpty(text)) {
            Toast.makeText(this, "输出为空，无需复制", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null) {
                Toast.makeText(this, "剪贴板不可用", Toast.LENGTH_SHORT).show();
                return;
            }
            cm.setPrimaryClip(ClipData.newPlainText("AionAssistant 开发调试输出", text));
            Toast.makeText(this, "已复制全部输出（" + text.length() + " 字符）", Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            Toast.makeText(this, "复制失败：" + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }
}
