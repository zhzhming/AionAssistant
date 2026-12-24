package com.aion.assistant.ui;

import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.aion.assistant.R;
import com.aion.assistant.boottask.TaskRunManager;
import com.aion.assistant.tools.SystemTools;

/**
 * 「系统工具」页面 —— 车机调优用的工具集合。
 *
 * 四张核心卡片（外加一张只读的设备信息卡片）：
 * 1. 内存：实时显示已用 / 总量 / 使用率 + 「清理后台」按钮（统计清理了几个进程）
 * 2. 动画速度：显示系统三档动画倍率，一键设为 0x / 0.5x / 1x / 1.5x
 * 3. 自动旋转：显示当前开关状态，按钮切换
 * 4. 屏幕信息：分辨率 / 密度 / 逻辑尺寸
 * 5. 设备信息：Build 字段（只读）
 *
 * 所有业务逻辑都在 {@link SystemTools} 里，本类只负责「读 → 显示 → 响应点击」。
 */
public class ToolsActivity extends ImmersiveBaseActivity {
    private TaskRunManager mRuns;
    private String mShownCleanup="";
    private final android.os.Handler cleanupHandler=new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable cleanupPoll=new Runnable() {
        public void run() { renderCleanup(); cleanupHandler.postDelayed(this,500); }
    };

    /** 内存 / 进程数的自动刷新周期（毫秒） */
    private static final long REFRESH_INTERVAL_MS = 2000L;
    /** 清理后台后延迟再刷一次（killBackgroundProcesses 是异步的，立刻读可能还没回收完） */
    private static final long CLEAN_REFRESH_DELAY_MS = 800L;

    // ---- 内存卡片 ----
    private TextView tvMemoryPercent;
    private TextView tvMemoryDetail;
    private TextView tvProcessCount;
    private ProgressBar pbMemory;

    // ---- 动画速度卡片 ----
    private TextView tvScaleWindow;
    private TextView tvScaleTransition;
    private TextView tvScaleAnimator;

    // ---- 旋转卡片 ----
    private TextView tvRotateState;
    private TextView btnRotateToggle;

    // ---- 屏幕 / 设备信息卡片 ----
    private TextView tvScreenInfo;
    private TextView tvDeviceInfo;

    /** 主线程 Handler：用于周期性刷新内存 */
    private final Handler handler = new Handler(Looper.getMainLooper());

    /** 周期刷新任务：每 2 秒重读一次内存与进程数（只在页面可见时运行） */
    private final Runnable periodicRefresh = new Runnable() {
        @Override
        public void run() {
            refreshMemory();
            handler.postDelayed(this, REFRESH_INTERVAL_MS);
        }
    };

    /** 清理后台后的一次性延迟刷新 */
    private final Runnable delayedMemoryRefresh = new Runnable() {
        @Override
        public void run() {
            refreshMemory();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_tools);
        mRuns=TaskRunManager.get(this);
        if (savedInstanceState!=null) mShownCleanup=savedInstanceState.getString("shown_cleanup", "");

        bindViews();
        bindListeners();

        // 首帧先把静态信息（屏幕 / 设备 / 动画 / 旋转）填上，内存交给 onResume 的刷新
        refreshAnimationScales();
        refreshRotation();
        refreshScreenInfo();
        refreshDeviceInfo();
    }

    @Override
    protected void onResume() {
        super.onResume();
        cleanupHandler.post(cleanupPoll);
        // 回到页面时全量刷新一次（用户在别处改了动画/旋转也能立刻反映出来）
        refreshAll();
        // 启动周期刷新
        handler.removeCallbacks(periodicRefresh);
        handler.postDelayed(periodicRefresh, REFRESH_INTERVAL_MS);
    }

    @Override
    protected void onPause() {
        cleanupHandler.removeCallbacks(cleanupPoll);
        super.onPause();
        // 页面不可见时停掉所有回调，避免后台空转和内存泄漏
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
        tvMemoryPercent = findViewById(R.id.tv_memory_percent);
        tvMemoryDetail = findViewById(R.id.tv_memory_detail);
        tvProcessCount = findViewById(R.id.tv_process_count);
        pbMemory = findViewById(R.id.pb_memory);

        tvScaleWindow = findViewById(R.id.tv_scale_window);
        tvScaleTransition = findViewById(R.id.tv_scale_transition);
        tvScaleAnimator = findViewById(R.id.tv_scale_animator);

        tvRotateState = findViewById(R.id.tv_rotate_state);
        btnRotateToggle = findViewById(R.id.btn_rotate_toggle);

        tvScreenInfo = findViewById(R.id.tv_screen_info);
        tvDeviceInfo = findViewById(R.id.tv_device_info);
    }

    private void bindListeners() {
        // 返回
        findViewById(R.id.tv_back).setOnClickListener(v -> finish());

        // 清后台已并入「应用管理 → 后台管理」，移除重复入口（12-24 UI 去重）
        findViewById(R.id.btn_clean).setVisibility(android.view.View.GONE);

        // 动画倍率：0x / 0.5x / 1x / 1.5x（三档一起改）
        findViewById(R.id.btn_anim_off).setOnClickListener(v -> applyAnimationScale(0f));
        findViewById(R.id.btn_anim_05).setOnClickListener(v -> applyAnimationScale(0.5f));
        findViewById(R.id.btn_anim_1).setOnClickListener(v -> applyAnimationScale(1.0f));
        findViewById(R.id.btn_anim_15).setOnClickListener(v -> applyAnimationScale(1.5f));

        // 自动旋转开关切换
        btnRotateToggle.setOnClickListener(v -> onRotateToggleClicked());
    }

    // =====================================================================
    // 刷新逻辑
    // =====================================================================

    /** 全量刷新。 */
    private void refreshAll() {
        refreshMemory();
        refreshAnimationScales();
        refreshRotation();
        refreshScreenInfo();
        refreshDeviceInfo();
    }

    /** 内存 + 运行进程数：每次都实时向系统查询。 */
    private void refreshMemory() {
        SystemTools.MemorySnapshot memory = SystemTools.readMemory(this);

        tvMemoryPercent.setText(memory.usedPercent + "%");
        pbMemory.setProgress(memory.usedPercent);
        tvMemoryDetail.setText("已用 " + SystemTools.formatBytes(memory.usedMem)
                + " / 总量 " + SystemTools.formatBytes(memory.totalMem)
                + "，可用 " + SystemTools.formatBytes(memory.availMem)
                + (memory.lowMemory ? "（系统低内存）" : ""));

        int processCount = SystemTools.countRunningProcesses(this);
        tvProcessCount.setText("运行进程：" + processCount + " 个");
    }

    /** 三档系统动画倍率：读回真实值显示，避免「看着改了其实没改」。 */
    private void refreshAnimationScales() {
        tvScaleWindow.setText(SystemTools.formatScale(SystemTools.readWindowAnimationScale(this)));
        tvScaleTransition.setText(SystemTools.formatScale(SystemTools.readTransitionAnimationScale(this)));
        tvScaleAnimator.setText(SystemTools.formatScale(SystemTools.readAnimatorDurationScale(this)));
    }

    /** 自动旋转开关状态 + 按钮文案。 */
    private void refreshRotation() {
        boolean enabled = SystemTools.isAutoRotateEnabled(this);
        tvRotateState.setText(enabled ? "自动旋转：已开启" : "自动旋转：已关闭（锁定当前方向）");
        btnRotateToggle.setText(enabled ? "关闭自动旋转" : "开启自动旋转");
    }

    /** 屏幕分辨率 / 密度 / 逻辑尺寸。 */
    private void refreshScreenInfo() {
        SystemTools.ScreenInfo screen = SystemTools.readScreenInfo(this);
        tvScreenInfo.setText("分辨率：" + screen.widthPx + " × " + screen.heightPx + " px"
                + "\n密度：" + screen.densityDpi + " dpi（缩放 " + SystemTools.formatNumber(screen.density) + "x）"
                + "\n逻辑尺寸：" + screen.widthDp + " × " + screen.heightDp + " dp"
                + "\n字体缩放：" + SystemTools.formatNumber(screen.scaledDensity) + "x");
    }

    /** 设备信息（Build 字段，只读）。 */
    private void refreshDeviceInfo() {
        SystemTools.DeviceInfo device = SystemTools.readDeviceInfo();
        tvDeviceInfo.setText("厂商 / 型号：" + device.manufacturer + " " + device.model
                + "\n品牌：" + device.brand + "　设备代号：" + device.device
                + "\nAndroid 版本：" + device.androidVersion + "（SDK " + device.sdkInt + "）"
                + "\nCPU 架构：" + device.abi);
    }

    // =====================================================================
    // 点击处理
    // =====================================================================

    /** 「清理后台」：遍历非系统进程逐个 killBackgroundProcesses，并 Toast 清理数量。 */
    private void onCleanClicked() {
        final android.content.Context app=getApplicationContext();
        if (!mRuns.submit("cleanup",()->SystemTools.cleanBackgroundProcessesReport(app),null))
            Toast.makeText(this,"应用级作业忙或状态 UNKNOWN，未提交清理",Toast.LENGTH_SHORT).show();
        renderCleanup();
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out); out.putString("shown_cleanup",mShownCleanup);
    }
    private void renderCleanup() {
        findViewById(R.id.btn_clean).setEnabled(!mRuns.isBusy());
        TaskRunManager.Snapshot job=mRuns.snapshot("cleanup");
        if (job!=null && !job.active && !job.runId.equals(mShownCleanup)) {
            mShownCleanup=job.runId;
            appCompatImmersiveBuilder().setTitle("清理作业 "+job.state)
                    .setMessage("runId="+job.runId+"\n"+job.output).setPositiveButton("关闭",null).show();
        }
    }

    /**
     * 把三档动画倍率统一设为 scale，然后读回刷新显示。
     *
     * 注意（P2-09）：写设置走的是回调式 API ——
     * - 正常情况（Java 直写 Settings.Global 成功）：回调在当前调用里同步返回，体验和以前一样；
     * - 个别 ROM 拦了直写、需要走 shell 兜底：命令在 SystemTools 的后台线程 fork + 等待，
     *   完成后经主线程 Handler 回调到这里，主线程全程不阻塞。
     * 所以 Toast 和读回刷新都放进回调里做。
     */
    private void applyAnimationScale(final float scale) {
        SystemTools.setAllAnimationScales(this, scale, success -> {
            if (success) {
                Toast.makeText(this, "系统动画已设为 " + SystemTools.formatScale(scale),
                        Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(this, "设置失败（缺少 WRITE_SECURE_SETTINGS 权限？）",
                        Toast.LENGTH_SHORT).show();
            }
            // 读回真实值，避免「看着改了其实没改」
            refreshAnimationScales();
        });
    }

    /**
     * 切换自动旋转开关。
     * 目标状态在点击瞬间算好；结果由回调告知（可能同步，也可能在 shell 兜底结束后
     * 由主线程回调），最后统一读回刷新界面 —— 失败时按钮文案会回到真实状态。
     */
    private void onRotateToggleClicked() {
        final boolean target = !SystemTools.isAutoRotateEnabled(this);
        SystemTools.setAutoRotateEnabled(this, target, success -> {
            if (success) {
                Toast.makeText(this, target ? "已开启自动旋转" : "已关闭自动旋转",
                        Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(this, "设置失败（权限不足？）", Toast.LENGTH_SHORT).show();
            }
            refreshRotation();
        });
    }
}
