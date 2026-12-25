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
import com.aion.assistant.boottask.TaskRunManager;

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
    private TaskRunManager mRuns;
    private String mRenderedRunId = "";
    private final android.os.Handler mRunHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable mPollRun = new Runnable() {
        public void run() { renderRun(); mRunHandler.postDelayed(this, 400); }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_shell);
        mRuns = TaskRunManager.get(this);
        if (savedInstanceState != null) mRenderedRunId = savedInstanceState.getString("rendered_run_id", "");

        mEtCommand = findViewById(R.id.et_command);
        mBtnRun = findViewById(R.id.btn_run);
        mBtnClear = findViewById(R.id.btn_clear);
        mTvOutput = findViewById(R.id.tv_output);
        mSvOutput = findViewById(R.id.sv_output);

        // Independent of execution/cancellation: even a busy or quarantined owner can be inspected.
        findViewById(R.id.btn_isolation_diagnostics).setOnClickListener(v ->
                appCompatImmersiveBuilder().setTitle("作业与设置诊断（只读）")
                        .setMessage(mRuns.diagnosticSummary()
                                + "\n\n设置隔离诊断请在显示设置页查看失败提示。"
                                + "\n此处仅查看作业状态，不能解除隔离，也不会重放作业。")
                        .setPositiveButton("关闭", null).show());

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
        outState.putString(STATE_OUTPUT, mSessionLog.substring(Math.max(0, mSessionLog.length() - 8192)));
        outState.putString("rendered_run_id", mRenderedRunId);
        outState.putString(STATE_COMMAND, mEtCommand.getText().toString());
    }

    /* ================================ 执行命令 ================================ */

    /** 取输入框里的命令并执行（后台线程）。 */
    private void runCommand() {
        TaskRunManager.Snapshot running = mRuns.snapshot("shell");
        if (running != null && running.active) { mRuns.cancel(running.runId); renderRun(); return; }
        if (mRuns.isBusy()) {
            Toast.makeText(this, "作业运行中、恢复中或状态 UNKNOWN，未启动新命令", Toast.LENGTH_SHORT).show();
            return;
        }
        final String command = mEtCommand.getText().toString().trim();
        if (TextUtils.isEmpty(command)) {
            Toast.makeText(this, "请输入命令，例如 id", Toast.LENGTH_SHORT).show();
            return;
        }

        // 收起软键盘，避免挡住输出区
        hideKeyboard();
        if (!mRuns.submit("shell", () -> BootTaskExecutor.execResult(
                command, BootTaskExecutor.DEFAULT_TIMEOUT_MS).toDisplayText(), null))
            Toast.makeText(this, "已有应用级作业，本次未启动", Toast.LENGTH_SHORT).show();
        renderRun();
    }

    @Override protected void onStart() {
        super.onStart(); mRunHandler.post(mPollRun);
    }
    @Override protected void onStop() {
        mRunHandler.removeCallbacks(mPollRun); super.onStop();
    }
    private void renderRun() {
        TaskRunManager.Snapshot job=mRuns.snapshot("shell");
        boolean own=job!=null && job.active;
        mBtnRun.setEnabled(own || !mRuns.isBusy());
        String label=own ? ("CANCEL_REQUESTED".equals(job.state) ? "正在取消…" : "取消执行")
                : mRuns.isQuarantined() ? "状态 UNKNOWN" : mRuns.isBusy() ? "其他作业/恢复中…" : "执行";
        if (!label.contentEquals(mBtnRun.getText())) mBtnRun.setText(label);
        if (job!=null && !job.active && !job.runId.equals(mRenderedRunId)) {
            mRenderedRunId=job.runId;
            appendOutput("[runId="+job.runId+" · "+job.state+"]\n"+job.output+"\n\n");
        }
    }

    /** 把新输出追加到会话文本并滚到底部。 */
    private void appendOutput(String text) {
        mSessionLog.append(text);
        if (mSessionLog.length() > 65536) mSessionLog.delete(0, mSessionLog.length() - 65536);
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
