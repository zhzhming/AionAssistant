package com.aion.assistant.ui;

import android.graphics.Typeface;
import android.os.Bundle;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.SwitchCompat;
import androidx.core.content.ContextCompat;

import com.aion.assistant.R;
import com.aion.assistant.boottask.BootTask;
import com.aion.assistant.boottask.BootTaskExecutor;
import com.aion.assistant.boottask.BootTaskStore;
import com.aion.assistant.boottask.TaskRunManager;

import java.util.List;

/**
 * 「开机任务」界面。
 *
 * <p>功能：</p>
 * <ul>
 *   <li>列出全部开机任务：名称 + 命令摘要 + 启用开关；</li>
 *   <li>「添加任务」→ 对话框输入名称与命令；</li>
 *   <li>点任务行 → 编辑 / 删除；</li>
 *   <li>“立即执行” → 立刻把「已启用」的任务跑一遍（结果以日志对话框展示）；</li>
 *   <li>“上次执行” 一栏 → 查看上一次开机 / 手动执行的完整日志。</li>
 * </ul>
 *
 * <p>所有数据都走 {@link BootTaskStore}（SharedPreferences），与 {@code BootTaskReceiver} 共用同一份；
 * 命令执行走 {@link BootTaskExecutor}，在后台线程里跑，绝不阻塞界面线程。</p>
 *
 * <p>说明：任务行是代码动态构建的（没有单独的 item 布局文件），
 * 所以本模块只需要 activity_boot_task.xml 一个布局。</p>
 */
public class BootTaskActivity extends ImmersiveBaseActivity {

    private static final String TAG = "BootTaskActivity";

    private BootTaskStore mStore;
    /** 任务列表容器（ScrollView 里面的 LinearLayout） */
    private LinearLayout mLlTaskList;
    /** 顶部统计：共 N 项 · 已启用 M 项 */
    private TextView mTvCount;
    /** 上次执行入口（点击看日志） */
    private TextView mTvLastRun;
    /** 立即执行按钮 */
    private Button mBtnRunNow;
    /** 是否正在手动执行（防止连点重复执行） */
    private TaskRunManager mRuns;
    private String mRenderedRunId = "";
    private final android.os.Handler mRunHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable mPollRun = new Runnable() {
        public void run() { renderRun(); mRunHandler.postDelayed(this,400); }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_boot_task);

        mStore = BootTaskStore.getInstance(this);
        mRuns = TaskRunManager.get(this);
        if (savedInstanceState != null) mRenderedRunId = savedInstanceState.getString("rendered_run_id", "");

        // 顶部返回
        View btnBack = findViewById(R.id.tv_back);
        btnBack.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });

        mLlTaskList = findViewById(R.id.ll_task_list);
        mTvCount = findViewById(R.id.tv_count);
        mTvLastRun = findViewById(R.id.tv_last_run);
        mBtnRunNow = findViewById(R.id.btn_run_now);

        // 添加任务
        View btnAdd = findViewById(R.id.btn_add);
        btnAdd.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showEditDialog(null);
            }
        });

        // 立即执行（把已启用的任务跑一遍）
        mBtnRunNow.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                runEnabledTasksNow();
            }
        });

        // 上次执行日志
        mTvLastRun.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showLastRunLogDialog();
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 每次回到界面都重新读一遍（任务可能在别的界面/广播里被改过）
        refreshList();
    }

    /* ================================ 列表刷新 ================================ */

    /** 重新构建任务列表 + 刷新统计 + 刷新上次执行入口。 */
    private void refreshList() {
        List<BootTask> tasks = mStore.getAllTasks();
        mLlTaskList.removeAllViews();

        if (tasks.isEmpty()) {
            mLlTaskList.addView(buildEmptyView());
        } else {
            for (int i = 0; i < tasks.size(); i++) {
                mLlTaskList.addView(buildRow(tasks.get(i)));
            }
        }
        updateCount(tasks);
        refreshLastRun();
    }

    /** 更新顶部「共 N 项 · 已启用 M 项」。 */
    private void updateCount(List<BootTask> tasks) {
        int total = tasks == null ? 0 : tasks.size();
        int enabled = 0;
        if (tasks != null) {
            for (BootTask task : tasks) {
                if (task.isEnabled() && !task.isCommandEmpty()) {
                    enabled++;
                }
            }
        }
        mTvCount.setText("共 " + total + " 项 · 已启用 " + enabled + " 项");
    }

    /** 更新「上次执行」一栏。 */
    private void refreshLastRun() {
        String log = mStore.getLastRunLog();
        long time = mStore.getLastRunTime();
        if (TextUtils.isEmpty(log)) {
            mTvLastRun.setText("上次执行：暂无记录");
        } else {
            mTvLastRun.setText("上次执行：" + BootTaskExecutor.formatTime(time) + " · 点此查看日志");
        }
    }

    /** 列表为空时的占位提示。 */
    private View buildEmptyView() {
        TextView tv = new TextView(this);
        tv.setText("暂无开机任务。点击「添加任务」新建。\n"
                + "命令可能影响车机运行，"
                + "请仅添加可信命令。");
        tv.setTextColor(getColorCompat(R.color.ios_subtext));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        tv.setLineSpacing(dp(4), 1f);
        tv.setGravity(Gravity.CENTER);
        int pad = dp(28);
        tv.setPadding(pad, pad, pad, pad);
        tv.setBackgroundResource(R.drawable.bg_card);
        tv.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return tv;
    }

    /**
     * 构建一行任务：{名称 + 命令摘要} + 启用开关。
     * 点击整行 → 打开编辑对话框（可编辑/删除）。
     */
    private View buildRow(final BootTask task) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackgroundResource(R.drawable.bg_card);
        int pad = dp(16);
        row.setPadding(pad, dp(12), pad, dp(12));
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.bottomMargin = dp(10);
        row.setLayoutParams(rowLp);

        // ---- 左侧：名称 + 命令摘要 ----
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setLayoutParams(new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView tvName = new TextView(this);
        tvName.setText(task.getName());
        tvName.setTextColor(getColorCompat(R.color.ios_text));
        tvName.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        tvName.setTypeface(Typeface.DEFAULT_BOLD);
        tvName.setSingleLine(true);
        tvName.setEllipsize(TextUtils.TruncateAt.END);

        TextView tvCommand = new TextView(this);
        tvCommand.setText(task.commandSummary(80));
        tvCommand.setTextColor(getColorCompat(R.color.ios_subtext));
        tvCommand.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        tvCommand.setTypeface(Typeface.MONOSPACE);
        tvCommand.setMaxLines(2);
        tvCommand.setEllipsize(TextUtils.TruncateAt.END);
        tvCommand.setPadding(0, dp(4), 0, 0);

        texts.addView(tvName);
        texts.addView(tvCommand);
        row.addView(texts);

        // ---- 右侧：启用开关 ----
        SwitchCompat switchView = new PillSwitch(this);
        switchView.setSwitchMinWidth(dp(112));
        switchView.setMinHeight(dp(56));
        switchView.setTrackResource(R.drawable.switch_track_big);
        switchView.setThumbResource(R.drawable.switch_thumb_big);
        switchView.setChecked(task.isEnabled());
        switchView.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        // 注意：先 setChecked 再设监听，避免初始化时触发一次无谓的写库
        switchView.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(android.widget.CompoundButton buttonView, boolean isChecked) {
                mStore.setTaskEnabled(task.getId(), isChecked);
                // 只刷新统计，不重建整行（避免正在回调的开关被移除）
                updateCount(mStore.getAllTasks());
                refreshLastRun();
            }
        });
        row.addView(switchView);

        // 点击行 → 编辑 / 删除
        row.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showEditDialog(task);
            }
        });
        return row;
    }

    /* ================================ 添加 / 编辑 / 删除 ================================ */

    /**
     * 添加或编辑任务的对话框。
     *
     * @param existing 传 null 表示「添加」；传已有任务表示「编辑」（多一个「删除」按钮）
     */
    private void showEditDialog(final BootTask existing) {
        final boolean isEdit = existing != null;

        // ---- 对话框内容：名称 + 命令 两个输入框（动态构建，不再额外占用布局文件） ----
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        container.setPadding(pad, dp(8), pad, 0);

        final EditText etName = new EditText(this);
        etName.setHint("任务名称，例如：保持屏幕常亮");
        etName.setSingleLine(true);
        etName.setInputType(InputType.TYPE_CLASS_TEXT);
        etName.setTextColor(getColorCompat(R.color.ios_text));
        etName.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        if (isEdit) {
            etName.setText(existing.getName());
        }

        final EditText etCommand = new EditText(this);
        etCommand.setHint("Shell 命令，例如：svc power stayon true");
        etCommand.setTypeface(Typeface.MONOSPACE);
        etCommand.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        etCommand.setTextColor(getColorCompat(R.color.ios_text));
        etCommand.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        etCommand.setGravity(Gravity.TOP | Gravity.START);
        etCommand.setMinLines(3);
        etCommand.setMaxLines(6);
        if (isEdit) {
            etCommand.setText(existing.getCommand());
        }

        container.addView(buildDialogLabel("名称"));
        container.addView(etName);
        container.addView(buildDialogLabel("Shell 命令（多条用 ; 或 && 连接）"));
        container.addView(etCommand);

        AlertDialog.Builder builder = appCompatImmersiveBuilder()
                .setTitle(isEdit ? "编辑开机任务" : "添加开机任务")
                .setView(container)
                // 先传 null，show() 之后自己接管点击事件，这样才能做「命令不能为空」的校验（不通过就不关闭对话框）
                .setPositiveButton(isEdit ? "保存" : "添加", null)
                .setNegativeButton("取消", null);
        if (isEdit) {
            builder.setNeutralButton("删除", null);
        }
        final AlertDialog dialog = builder.create();
        dialog.show();
        applyImmersiveToWindow(dialog.getWindow());

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String name = etName.getText().toString().trim();
                String command = etCommand.getText().toString().trim();
                if (command.isEmpty()) {
                    Toast.makeText(BootTaskActivity.this, "命令不能为空", Toast.LENGTH_SHORT).show();
                    return;
                }
                if (name.isEmpty()) {
                    name = "未命名任务";
                }
                if (isEdit) {
                    existing.setName(name);
                    existing.setCommand(command);
                    mStore.updateTask(existing);
                } else {
                    mStore.addTask(name, command);
                }
                dialog.dismiss();
                refreshList();
            }
        });

        if (isEdit) {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    dialog.dismiss();
                    confirmDelete(existing);
                }
            });
        }
    }

    /** 删除前的二次确认。 */
    private void confirmDelete(final BootTask task) {
        appCompatImmersiveBuilder()
                .setTitle("删除任务")
                .setMessage("确定要删除「" + task.getName() + "」吗？")
                .setPositiveButton("删除", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface dialog, int which) {
                        mStore.deleteTask(task.getId());
                        refreshList();
                        Toast.makeText(BootTaskActivity.this, "已删除", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 对话框里的小标题文本。 */
    private TextView buildDialogLabel(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(getColorCompat(R.color.ios_subtext));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tv.setPadding(0, dp(10), 0, dp(2));
        return tv;
    }

    /* ================================ 执行 ================================ */

    /**
     * 立即执行：把「已启用」的任务按顺序跑一遍。
     * 命令执行是阻塞操作，必须放到后台线程；执行完回到主线程弹日志。
     */
    private void runEnabledTasksNow() {
        TaskRunManager.Snapshot running=mRuns.snapshot("batch");
        if (running!=null && running.active) { mRuns.cancel(running.runId); renderRun(); return; }
        if (mRuns.isQuarantined() && !BootTaskExecutor.isShellQuarantined()) {
            appCompatImmersiveBuilder()
                    .setTitle("解除异常锁定")
                    .setMessage("检测到上次任务因断电或异常中断进入保护锁定状态（旧任务不会自动重跑）。\n\n是否解除锁定并恢复正常使用？")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("解除锁定", new android.content.DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(android.content.DialogInterface dialog, int which) {
                            boolean ok = mRuns.resetQuarantine();
                            Toast.makeText(BootTaskActivity.this,
                                    ok ? "已解除锁定，可再次点击立即执行" : "当前仍有未结束进程，请重启车机后再试",
                                    Toast.LENGTH_SHORT).show();
                            renderRun();
                        }
                    })
                    .show();
            return;
        }
        if (mRuns.isBusy()) {
            Toast.makeText(this, "作业运行中、恢复中或状态未知，未启动新批次", Toast.LENGTH_SHORT).show();
            return;
        }
        final List<BootTask> tasks = mStore.getEnabledTasks();
        if (tasks.isEmpty()) {
            Toast.makeText(this, "没有已启用的任务（先把任务右侧的开关打开）", Toast.LENGTH_SHORT).show();
            return;
        }

        final BootTaskStore store=mStore; // Never capture this Activity in the owner worker.
        if (!mRuns.submit("batch", () -> {
            String log=BootTaskExecutor.executeTasks(tasks,"手动立即执行",BootTaskExecutor.BOOT_TASK_TIMEOUT_MS);
            store.saveLastRunLog(log);
            return log;
        }, null)) Toast.makeText(this,"已有任务，本次未启动",Toast.LENGTH_SHORT).show();
        renderRun();
    }

    @Override protected void onStart() { super.onStart(); mRunHandler.post(mPollRun); }
    @Override protected void onStop() { mRunHandler.removeCallbacks(mPollRun); super.onStop(); }
    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out); out.putString("rendered_run_id",mRenderedRunId);
    }
    private void renderRun() {
        TaskRunManager.Snapshot job=mRuns.snapshot("batch");
        boolean own=job!=null && job.active;
        boolean resettable=mRuns.isQuarantined() && !BootTaskExecutor.isShellQuarantined();
        mBtnRunNow.setEnabled(own || resettable || !mRuns.isBusy());
        String text=own ? ("CANCEL_REQUESTED".equals(job.state)?"正在取消…":"取消本批次")
                : resettable?"解除锁定":mRuns.isQuarantined()?"状态未知":mRuns.isBusy()?"其他作业/恢复中…":"立即执行";
        if (!text.contentEquals(mBtnRunNow.getText())) mBtnRunNow.setText(text);
        if (job!=null && !job.active && !job.runId.equals(mRenderedRunId)) {
            mRenderedRunId=job.runId; refreshLastRun();
            showLogDialog("作业 "+job.state,"runId="+job.runId+"\n"+job.output);
        }
    }

    /** 查看上一次的执行日志。 */
    private void showLastRunLogDialog() {
        String log = mStore.getLastRunLog();
        if (TextUtils.isEmpty(log)) {
            Toast.makeText(this, "还没有执行记录", Toast.LENGTH_SHORT).show();
            return;
        }
        showLogDialog("上次执行日志", log);
    }

    /** 用可滚动的等宽文本对话框展示日志。 */
    private void showLogDialog(String title, String content) {
        TextView tv = new TextView(this);
        tv.setText(content);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tv.setTextColor(getColorCompat(R.color.ios_text));
        tv.setTextIsSelectable(true);
        int pad = dp(20);
        tv.setPadding(pad, dp(8), pad, 0);

        ScrollView scrollView = new ScrollView(this);
        scrollView.addView(tv);

        appCompatImmersiveBuilder()
                .setTitle(title)
                .setView(scrollView)
                .setPositiveButton("关闭", null)
                .show();
    }

    /* ================================ 小工具 ================================ */

    /** dp → px。 */
    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    /** 统一用 ContextCompat 取色（getResources().getColor 已废弃）。 */
    private int getColorCompat(int colorRes) {
        return ContextCompat.getColor(this, colorRes);
    }
}
