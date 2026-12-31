package com.aion.assistant.ui;

import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import com.aion.assistant.tools.NetworkReader;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import com.aion.assistant.R;
import com.aion.assistant.display.DisplayController;
import com.aion.assistant.tools.SystemTools;

/**
 * 「系统工具」页面 —— 车机调优用的工具集合。
 *
 * 卡片：网络诊断、内存、动画速度、屏幕信息。
 * 「清理后台」并入 应用管理→后台管理；自动旋转并入 系统控制→屏幕旋转方向；
 * 设备信息并入 概览设备卡。
 *
 * 系统信息由 SystemTools 和 NetworkReader 提供，本类只负责「读 → 显示 → 响应点击」。
 */
public class ToolsActivity extends ImmersiveBaseActivity {
    /** 内存 / 进程数的自动刷新周期（毫秒） */
    private static final long REFRESH_INTERVAL_MS = 2000L;

    // ---- 内存卡片 ----
    private TextView tvMemoryPercent;
    private TextView tvMemoryDetail;
    private TextView tvProcessCount;
    private ProgressBar pbMemory;

    // ---- 动画速度卡片 ----
    private TextView tvScaleWindow;
    private TextView tvScaleTransition;
    private TextView tvScaleAnimator;

    // ---- 屏幕信息卡片 ----
    private TextView tvScreenInfo;

    /** 主线程 Handler：用于周期性刷新内存 */
    private final Handler handler = new Handler(Looper.getMainLooper());

    // One worker; schedule the next poll only after the previous result is rendered.
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 10,
            TimeUnit.SECONDS, new LinkedBlockingQueue<>());
    private int generation;
    private boolean visible;
    private TextView network, check;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_tools);

        bindViews();
        bindListeners();

        // 首帧先把静态信息（屏幕 / 动画）填上，内存交给 onResume 的刷新
        refreshAnimationScales();
        refreshScreenInfo();
    }

    @Override
    protected void onResume() {
        super.onResume();
        visible = true;
        check.setEnabled(true);
        refreshNetwork();
        refreshAll();
    }

    @Override
    protected void onPause() {
        visible = false;
        generation++;
        worker.getQueue().clear();
        super.onPause();
        // 页面不可见时停掉所有回调，避免后台空转和内存泄漏
        handler.removeCallbacksAndMessages(null);
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        worker.shutdownNow();
        super.onDestroy();
    }

    // =====================================================================
    // 初始化
    // =====================================================================

    private void bindViews() {
        network = findViewById(R.id.network_report);
        check = findViewById(R.id.network_check);
        check.setOnClickListener(v -> refreshNetwork());
        tvMemoryPercent = findViewById(R.id.tv_memory_percent);
        tvMemoryDetail = findViewById(R.id.tv_memory_detail);
        tvProcessCount = findViewById(R.id.tv_process_count);
        pbMemory = findViewById(R.id.pb_memory);

        tvScaleWindow = findViewById(R.id.tv_scale_window);
        tvScaleTransition = findViewById(R.id.tv_scale_transition);
        tvScaleAnimator = findViewById(R.id.tv_scale_animator);

        tvScreenInfo = findViewById(R.id.tv_screen_info);
    }

    private void bindListeners() {
        // 返回
        findViewById(R.id.tv_back).setOnClickListener(v -> finish());

        // 动画倍率：0x / 0.5x / 1x / 1.5x（三档一起改）
        findViewById(R.id.btn_anim_off).setOnClickListener(v -> applyAnimationScale(0f));
        findViewById(R.id.btn_anim_05).setOnClickListener(v -> applyAnimationScale(0.5f));
        findViewById(R.id.btn_anim_1).setOnClickListener(v -> applyAnimationScale(1.0f));
        findViewById(R.id.btn_anim_15).setOnClickListener(v -> applyAnimationScale(1.5f));
    }

    // =====================================================================
    // 刷新逻辑
    // =====================================================================

    /** 全量刷新。 */
    private void refreshAll() {
        refreshMemory();
        refreshAnimationScales();
        refreshScreenInfo();
    }

    private void refreshNetwork() {
        if (!visible || !check.isEnabled()) return;
        final int token = generation;
        check.setEnabled(false);
        network.setText("正在读取网络设置…");
        worker.execute(() -> {
            String result = NetworkReader.read(getApplicationContext());
            handler.post(() -> {
                if (!visible || token != generation) return;
                network.setText(result);
                check.setEnabled(true);
            });
        });
    }

    private void refreshMemory() {
        if (!visible) return;
        final int token = generation;
        worker.execute(() -> {
            SystemTools.MemorySnapshot snapshot = null;
            int count = -1;
            try { snapshot = SystemTools.readMemory(getApplicationContext()); }
            catch (RuntimeException ignored) { /* Leave unavailable, not zero. */ }
            try { count = SystemTools.countRunningProcesses(getApplicationContext()); }
            catch (RuntimeException ignored) { /* Keep memory result. */ }
            final SystemTools.MemorySnapshot memory = snapshot;
            final int processes = count;
            handler.post(() -> {
                if (!visible || token != generation) return;
                tvProcessCount.setText(processes < 0 ? "进程数未知" : "可见进程：" + processes + " 个");
                renderMemory(memory);
                handler.postDelayed(this::refreshMemory, REFRESH_INTERVAL_MS);
            });
        });
    }

    private void renderMemory(SystemTools.MemorySnapshot memory) {
        if (memory == null || memory.totalMem <= 0) {
            tvMemoryPercent.setText("—");
            tvMemoryDetail.setText("内存信息暂不可用");
            pbMemory.setProgress(0);
            return;
        }
        tvMemoryPercent.setText(memory.usedPercent + "%");
        pbMemory.setProgress(memory.usedPercent);
        tvMemoryDetail.setText("已用 " + SystemTools.formatBytes(memory.usedMem)
                + " / 总量 " + SystemTools.formatBytes(memory.totalMem)
                + "，可用 " + SystemTools.formatBytes(memory.availMem)
                + (memory.lowMemory ? "（系统低内存）" : ""));
    }

    /** 三档系统动画倍率：读回真实值显示，避免「看着改了其实没改」。 */
    private void refreshAnimationScales() {
        tvScaleWindow.setText(SystemTools.formatScale(SystemTools.readWindowAnimationScale(this)));
        tvScaleTransition.setText(SystemTools.formatScale(SystemTools.readTransitionAnimationScale(this)));
        tvScaleAnimator.setText(SystemTools.formatScale(SystemTools.readAnimatorDurationScale(this)));
    }

    /** 屏幕分辨率 / 密度 / 逻辑尺寸。 */
    private void refreshScreenInfo() {
        SystemTools.ScreenInfo screen = SystemTools.readScreenInfo(this);
        tvScreenInfo.setText("分辨率：" + screen.widthPx + " × " + screen.heightPx + " px"
                + "\n密度：" + screen.densityDpi + " dpi（缩放 " + SystemTools.formatNumber(screen.density) + "x）"
                + "\n逻辑尺寸：" + screen.widthDp + " × " + screen.heightDp + " dp"
                + "\n字体缩放：" + SystemTools.formatNumber(screen.scaledDensity) + "x");
    }

    // =====================================================================
    // 点击处理
    // =====================================================================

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
        final int token = generation;
        SystemTools.setAllAnimationScales(this, scale, success -> {
            if (!visible || token != generation || isFinishing() || isDestroyed()) return;
            if (success) {
                Toast.makeText(this, "系统动画已设为 " + SystemTools.formatScale(scale),
                        Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(this, DisplayController.settingsFailureMessage(this,
                        "设置失败，请检查系统安全设置权限"), Toast.LENGTH_LONG).show();
            }
            // 读回真实值，避免「看着改了其实没改」
            refreshAnimationScales();
        });
    }

}
