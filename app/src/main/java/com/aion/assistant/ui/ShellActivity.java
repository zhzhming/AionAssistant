package com.aion.assistant.ui;

import android.os.Bundle;
import android.text.TextUtils;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.content.Context;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.aion.assistant.R;
import com.aion.assistant.boottask.BootTaskExecutor;

/**
 * 「Shell 终端」界面。
 *
 * <p>功能：输入一条命令 → 点「执行」（或按键盘上的发送键）→
 * 由 {@link BootTaskExecutor} 用 {@code /system/bin/sh -c} 执行，
 * 输出（stdout + stderr 合并）按终端样式追加到下方的等宽可滚动文本区。</p>
 *
 * <p>要点：</p>
 * <ul>
 *   <li>命令执行是阻塞 IO，全部放到后台线程，结果 post 回主线程刷新界面；</li>
 *   <li>同一个 {@link BootTaskExecutor} 也用于开机任务，行为完全一致（同样的超时保护、同样的输出合并）；</li>
 *   <li>本 App 用 platform 签名时以 uid=1000(system) 运行，所以默认命令 {@code id}
 *       能直接看到 uid=1000(system) —— 这也是它能操作很多系统设置的原因；</li>
 *   <li>会话输出保存在内存里，旋转屏幕时通过 onSaveInstanceState 恢复。</li>
 * </ul>
 */
public class ShellActivity extends ImmersiveBaseActivity {

    private static final String TAG = "ShellActivity";

    /** onSaveInstanceState 的 key：本次会话的全部输出 */
    private static final String STATE_OUTPUT = "state_output";
    /** onSaveInstanceState 的 key：输入框内容 */
    private static final String STATE_COMMAND = "state_command";

    /** 终端启动时的欢迎语 */
    private static final String WELCOME =
            "Aion Assistant · Shell 终端\n"
                    + "命令由 /system/bin/sh -c 执行，stdout 与 stderr 合并显示。\n"
                    + "默认命令 id 可查看本 App 的运行身份（platform 签名时为 uid=1000 system）。\n"
                    + "注意：不支持交互式命令（vi、top 这类需要终端的程序），top 请写 top -n 1。\n\n";

    private EditText mEtCommand;
    private Button mBtnRun;
    private Button mBtnClear;
    private TextView mTvOutput;
    private ScrollView mSvOutput;

    /** 本次会话累积的输出（同时写入 TextView） */
    private final StringBuilder mSessionLog = new StringBuilder();
    /** 是否正在执行，防止连点重复跑同一条命令 */
    private boolean mRunning = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_shell);

        mEtCommand = findViewById(R.id.et_command);
        mBtnRun = findViewById(R.id.btn_run);
        mBtnClear = findViewById(R.id.btn_clear);
        mTvOutput = findViewById(R.id.tv_output);
        mSvOutput = findViewById(R.id.sv_output);

        // 顶部返回
        View btnBack = findViewById(R.id.tv_back);
        btnBack.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });

        // 执行
        mBtnRun.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                runCommand();
            }
        });

        // 清空输出
        mBtnClear.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                mSessionLog.setLength(0);
                mTvOutput.setText(WELCOME);
                Toast.makeText(ShellActivity.this, "已清空输出", Toast.LENGTH_SHORT).show();
            }
        });

        // 键盘上的「发送 / 完成」键也触发执行
        mEtCommand.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override
            public boolean onEditorAction(TextView v, int actionId, KeyEvent event) {
                if (actionId == EditorInfo.IME_ACTION_SEND
                        || actionId == EditorInfo.IME_ACTION_GO
                        || actionId == EditorInfo.IME_ACTION_DONE
                        || actionId == EditorInfo.IME_NULL) {
                    runCommand();
                    return true;
                }
                return false;
            }
        });

        // 恢复旋转前的会话内容（如果有）
        String restoredOutput = savedInstanceState == null ? null : savedInstanceState.getString(STATE_OUTPUT);
        String restoredCommand = savedInstanceState == null ? null : savedInstanceState.getString(STATE_COMMAND);
        if (!TextUtils.isEmpty(restoredOutput)) {
            mSessionLog.setLength(0);
            mSessionLog.append(restoredOutput);
            mTvOutput.setText(mSessionLog.toString());
            scrollToBottom();
        } else {
            mTvOutput.setText(WELCOME);
        }
        if (!TextUtils.isEmpty(restoredCommand)) {
            mEtCommand.setText(restoredCommand);
            mEtCommand.setSelection(restoredCommand.length());
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putString(STATE_OUTPUT, mSessionLog.toString());
        outState.putString(STATE_COMMAND, mEtCommand.getText().toString());
    }

    /* ================================ 执行命令 ================================ */

    /** 取输入框里的命令并执行（后台线程）。 */
    private void runCommand() {
        if (mRunning) {
            Toast.makeText(this, "上一条命令还在执行中…", Toast.LENGTH_SHORT).show();
            return;
        }
        final String command = mEtCommand.getText().toString().trim();
        if (TextUtils.isEmpty(command)) {
            Toast.makeText(this, "请输入命令，例如 id", Toast.LENGTH_SHORT).show();
            return;
        }

        // 收起软键盘，避免挡住输出区
        hideKeyboard();
        setRunning(true);

        new Thread(new Runnable() {
            @Override
            public void run() {
                // 阻塞执行：sh -c 解释命令，stdout/stderr 合并，超时自动杀进程
                final BootTaskExecutor.Result result =
                        BootTaskExecutor.execResult(command, BootTaskExecutor.DEFAULT_TIMEOUT_MS);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        setRunning(false);
                        if (isFinishing() || isDestroyed()) {
                            return;
                        }
                        appendOutput(result.toDisplayText() + "\n\n");
                    }
                });
            }
        }, "shell-terminal").start();
    }

    /** 切换「执行中」状态：改按钮文案/可用性，防止连点。 */
    private void setRunning(boolean running) {
        mRunning = running;
        mBtnRun.setEnabled(!running);
        mBtnRun.setText(running ? "执行中…" : "执行");
    }

    /** 把新输出追加到会话文本并滚到底部。 */
    private void appendOutput(String text) {
        mSessionLog.append(text);
        mTvOutput.setText(mSessionLog.toString());
        scrollToBottom();
    }

    /** 滚动输出区到最底部。 */
    private void scrollToBottom() {
        mSvOutput.post(new Runnable() {
            @Override
            public void run() {
                mSvOutput.fullScroll(View.FOCUS_DOWN);
            }
        });
    }

    /** 收起软键盘。 */
    private void hideKeyboard() {
        try {
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) {
                imm.hideSoftInputFromWindow(mEtCommand.getWindowToken(), 0);
            }
        } catch (Exception ignored) {
            // 收起键盘失败不影响功能
        }
    }
}
