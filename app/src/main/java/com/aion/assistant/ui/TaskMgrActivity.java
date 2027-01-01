package com.aion.assistant.ui;

import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;

import com.aion.assistant.R;
import com.aion.assistant.boottask.TaskRunManager;
import com.aion.assistant.taskmgr.TaskManager;

import java.util.ArrayList;
import java.util.List;

/**
 * 后台管理页：列出正在运行的 App，支持勾选后一键清理，白名单核心服务自动保护。
 *
 * <p>进入页面即刷新；清理前二次确认，清理后 Toast「已清理 N 个 App」并刷新列表。
 * 业务全部在 {@link TaskManager} 里，本类只负责显示和交互。</p>
 */
public class TaskMgrActivity extends ImmersiveBaseActivity {

    /** 主线程 Handler：后台线程读完进程后回主线程刷新 */
    private final Handler uiHandler = new Handler(Looper.getMainLooper());

    private final List<TaskManager.RunningApp> apps = new ArrayList<>();
    private ListView lvRunning;
    private TextView tvCount;
    private TextView tvLoading;
    private AppAdapter adapter;
    private TaskRunManager mRuns;
    private String mShownCleanup="";
    /** 上一次已弹过的清理作业（跨 Activity 实例保留，避免退出重进重复弹窗）。 */
    private static String sLastShownCleanup = "";
    private final android.os.Handler cleanupHandler=new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable cleanupPoll=new Runnable() {
        public void run() { renderCleanup(); cleanupHandler.postDelayed(this,500); }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_taskmgr);
        mRuns=TaskRunManager.get(this);
        if (savedInstanceState!=null) mShownCleanup=savedInstanceState.getString("shown_cleanup", "");
        if (mShownCleanup.isEmpty()) mShownCleanup = sLastShownCleanup;
        if (mShownCleanup.isEmpty()) {
            String persisted = getSharedPreferences("aion_taskmgr_ui_v1", MODE_PRIVATE).getString("shown_cleanup", "");
            if (persisted != null && !persisted.isEmpty()) {
                mShownCleanup = persisted;
                sLastShownCleanup = persisted;
            }
        }

        findViewById(R.id.tv_back).setOnClickListener(v -> finish());
        findViewById(R.id.btn_clean).setOnClickListener(v -> onCleanClicked());

        tvCount = findViewById(R.id.tv_count);
        tvLoading = findViewById(R.id.tv_loading);
        lvRunning = findViewById(R.id.lv_running);
        adapter = new AppAdapter();
        lvRunning.setAdapter(adapter);

        loadApps();
    }

    @Override protected void onStart() { super.onStart(); cleanupHandler.post(cleanupPoll); }
    @Override protected void onStop() { cleanupHandler.removeCallbacks(cleanupPoll); super.onStop(); }
    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out); out.putString("shown_cleanup",mShownCleanup);
    }
    private void renderCleanup() {
        boolean quarantined = mRuns.isQuarantined();
        boolean canReset = quarantined && mRuns.activeKind().isEmpty()
                && !com.aion.assistant.boottask.BootTaskExecutor.isShellQuarantined();
        View cleanBtn = findViewById(R.id.btn_clean);
        cleanBtn.setEnabled(!mRuns.isBusy() || canReset);
        if (cleanBtn instanceof TextView) {
            ((TextView) cleanBtn).setText(canReset ? "解除锁定" : "一键清理");
        }
        TaskRunManager.Snapshot job=mRuns.snapshot("cleanup");
        if (job!=null && !job.active && !job.runId.equals(mShownCleanup)) {
            mShownCleanup=job.runId;
            sLastShownCleanup=job.runId;
            getSharedPreferences("aion_taskmgr_ui_v1", MODE_PRIVATE).edit().putString("shown_cleanup", job.runId).apply();
            String title = "FINISHED".equals(job.state) ? "清理完成"
                    : "CANCELLED".equals(job.state) ? "清理已取消"
                    : "清理状态异常";
            appCompatImmersiveBuilder().setTitle(title)
                    .setMessage(job.output == null || job.output.isEmpty() ? "本次清理已完成。" : job.output)
                    .setPositiveButton("关闭",null).show();
            loadApps();
        }
    }

    /** 后台线程读进程，回主线程刷新列表。 */
    private void loadApps() {
        tvLoading.setText("正在读取运行中的 App…");
        tvLoading.setVisibility(View.VISIBLE);
        new Thread(() -> {
            final List<TaskManager.RunningApp> loaded = TaskManager.listRunningApps(getApplicationContext());
            uiHandler.post(() -> {
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                apps.clear();
                apps.addAll(loaded);
                adapter.notifyDataSetChanged();
                tvLoading.setVisibility(View.GONE);
                int cleanable = 0;
                for (TaskManager.RunningApp app : apps) {
                    if (!app.protectedApp) {
                        cleanable++;
                    }
                }
                tvCount.setText("运行中：" + apps.size() + " 个，可清理：" + cleanable + " 个");
            });
        }, "taskmgr-loader").start();
    }

    /** 清理前二次确认。 */
    private void onCleanClicked() {
        if (mRuns.isQuarantined() && mRuns.activeKind().isEmpty()
                && !com.aion.assistant.boottask.BootTaskExecutor.isShellQuarantined()) {
            appCompatImmersiveBuilder()
                    .setTitle("上次作业异常中断")
                    .setMessage("上次清理或命令在执行中被意外打断，当前已暂停新任务（不会自动重跑旧任务）。\n\n确认解除锁定后即可重新使用后台清理。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("解除锁定", (dialog, which) -> {
                        boolean ok = mRuns.resetQuarantine();
                        Toast.makeText(this, ok ? "已解除锁定，可重新清理" : "当前仍无法解除锁定，建议重启车机",
                                Toast.LENGTH_SHORT).show();
                        renderCleanup();
                    })
                    .show();
            return;
        }
        if (mRuns.isBusy()) return;
        final List<String> selected = new ArrayList<>();
        for (TaskManager.RunningApp app : apps) {
            if (app.selected && !app.protectedApp) {
                selected.add(app.packageName);
            }
        }
        if (selected.isEmpty()) {
            Toast.makeText(this, "没有勾选可清理的 App", Toast.LENGTH_SHORT).show();
            return;
        }
        appCompatImmersiveBuilder()
                .setTitle("确认清理")
                .setMessage("这会强制停止选中的 App，车机核心服务已自动保护，不会清理。")
                .setNegativeButton("取消", null)
                .setPositiveButton("确定清理", (dialog, which) -> {
                    final android.content.Context app=getApplicationContext();
                    if (!mRuns.submit("cleanup",()->TaskManager.cleanPackagesReport(app,selected,true),null))
                        Toast.makeText(this,"有任务尚未结束或状态不明，本次未清理",Toast.LENGTH_SHORT).show();
                    renderCleanup();
                })
                .show();
    }

    /** 列表项：应用名 / 包名 / 内存 / 状态 / 保护标记 + 勾选框。 */
    private class AppAdapter extends BaseAdapter {

        @Override
        public int getCount() {
            return apps.size();
        }

        @Override
        public Object getItem(int position) {
            return apps.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            View row = convertView;
            ViewHolder holder;
            if (row == null) {
                LinearLayout container = new LinearLayout(TaskMgrActivity.this);
                container.setOrientation(LinearLayout.HORIZONTAL);
                int pad = Math.round(12 * getResources().getDisplayMetrics().density);
                container.setPadding(pad, pad, pad, pad);

                TextView info = new TextView(TaskMgrActivity.this);
                info.setTextSize(17f);
                info.setTextColor(getResources().getColor(R.color.ios_text));
                LinearLayout.LayoutParams infoParams = new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                container.addView(info, infoParams);

                CheckBox checkBox = new CheckBox(TaskMgrActivity.this);
                container.addView(checkBox, new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

                row = container;
                holder = new ViewHolder(info, checkBox);
                row.setTag(holder);
            } else {
                holder = (ViewHolder) row.getTag();
            }

            final TaskManager.RunningApp app = apps.get(position);
            holder.info.setText(app.label + "（" + app.packageName + "）\n"
                    + app.importanceText() + "　" + app.memoryText()
                    + (app.protectedApp ? "　🔒 核心服务，已保护" : ""));
            holder.info.setTextColor(getResources().getColor(
                    app.protectedApp ? R.color.ios_subtext : R.color.ios_text));

            holder.check.setOnCheckedChangeListener(null);
            holder.check.setChecked(app.selected);
            holder.check.setEnabled(!app.protectedApp);
            holder.check.setOnCheckedChangeListener((CompoundButton buttonView, boolean isChecked) -> {
                app.selected = isChecked;
            });
            return row;
        }

        private final class ViewHolder {
            final TextView info;
            final CheckBox check;

            ViewHolder(TextView info, CheckBox check) {
                this.info = info;
                this.check = check;
            }
        }
    }
}
