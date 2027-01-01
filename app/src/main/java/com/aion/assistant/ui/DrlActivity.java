package com.aion.assistant.ui;

import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.ContextCompat;

import com.aion.assistant.R;
import com.aion.assistant.drl.DrlController;

/**
 * 「日行灯」页面 —— 通过车机 svcarinfo 服务开关日行灯（N-001，v0.5.2 新功能）。
 *
 * 界面三块（仿「显示调优」页的 iOS 卡片风格）：
 *  ① 控制卡片：车机服务连接状态一行 + 当前日行灯状态（开 / 关 / 未知）
 *               + 两个大按钮「开启日行灯」「关闭日行灯」+ 「刷新状态 / 重试连接」
 *  ② 说明卡片：白话导语（这个功能靠什么实现、哪些车型支持、没服务时会怎样）
 *               + 技术细节（transact 3/4、module 0、cmd 30、id 27）
 *
 * 三条规矩（与「显示调优」页一致）：
 *  - 只相信读回来的值：写完一定读回校验，读回什么就显示什么，绝不显示「我以为写进去的值」；
 *  - 车机没有 svcarinfo 服务（绑定失败 / 超时 / 读不到）不崩，只把连接状态显示成
 *    「未连接（车机不支持或服务未启动）」并 Toast 一句白话原因；
 *  - 所有 transact 都在 DrlController 的后台线程里做，本类只负责「读 → 显示 → 响应点击」。
 *
 * 业务逻辑全部在 {@link DrlController}。
 */
public class DrlActivity extends ImmersiveBaseActivity {

    // ---- 控件 ----
    private TextView tvConnState;
    private TextView tvDrlState;
    private TextView tvDrlDetail;
    private TextView btnDrlOn;
    private TextView btnDrlOff;
    private TextView btnDrlRefresh;

    // ---- 界面状态 ----
    /** 车机 svcarinfo 服务是否已连接（跟 DrlController.isConnected() 保持一致） */
    private boolean connected = false;
    /** 正在执行「开 / 关」（防连点） */
    private boolean busy = false;
    /** 页面已销毁：之后到达的回调一律直接返回，避免操作已销毁的 Activity */
    private boolean destroyed = false;
    /** 当前显示出来的日行灯状态 */
    private int currentState = DrlController.STATE_UNKNOWN;
    /** 「未连接」的 Toast 每个页面只提示一次（每次 onResume 都弹会很吵） */
    private boolean bindFailureToastShown = false;
    /** 页面可见时每 2.5 s 静默轮询一次车机真实状态，无需手动点刷新。 */
    private final Handler pollHandler = new Handler(Looper.getMainLooper());
    private final Runnable pollTask = new Runnable() {
        @Override public void run() {
            if (destroyed) return;
            pollHandler.postDelayed(this, 2500L);
            if (!connected || busy || DrlController.isBusy()) return;
            DrlController.readDrlState(new DrlController.Callback() {
                @Override public void onResult(boolean ok, int state, String message) {
                    if (destroyed) return;
                    if (!ok) {
                        if (!DrlController.isConnected()) {
                            connected = false;
                            renderConnState(message);
                            renderButtons();
                        }
                        return;
                    }
                    connected = true;
                    if (state != DrlController.STATE_UNKNOWN && state != currentState) {
                        currentState = state;
                        renderDrlState(state, null);
                    }
                }
            });
        }
    };

    /** 绑定结果回调（DrlController 保证在主线程回调） */
    private final DrlController.Callback bindCallback = new DrlController.Callback() {
        @Override
        public void onResult(boolean ok, int state, String message) {
            if (destroyed) {
                return;
            }
            connected = ok;
            renderConnState(message);
            renderButtons();
            if (ok) {
                // 连上了：马上读一次真实状态
                readState();
            } else {
                // 车机没有这个服务 / 服务没起来：如实显示未连接，不崩
                currentState = DrlController.STATE_UNKNOWN;
                renderDrlState(DrlController.STATE_UNKNOWN, message);
                if (!bindFailureToastShown) {
                    bindFailureToastShown = true;
                    toastLong(message);
                }
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_drl);
        bindViews();
        bindListeners();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (destroyed) {
            return;
        }
        if (DrlController.isConnected()) {
            // 已经连上（从别的页面切回来）：重读一次真实状态
            connected = true;
            renderConnState(DrlController.MSG_CONNECTED);
            renderButtons();
            readState();
        } else {
            // 还没连上（首次进入 / 服务刚被车机拉起来 / 之前断了）：重新绑定
            // DrlController 内部对「正在绑定中」做了去重，不会重复 bindService
            connected = false;
            renderConnState(null);
            renderButtons();
            DrlController.bind(this, bindCallback);
        }
        pollHandler.removeCallbacks(pollTask);
        pollHandler.postDelayed(pollTask, 2500L);
    }

    @Override
    protected void onPause() {
        pollHandler.removeCallbacks(pollTask);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        pollHandler.removeCallbacks(pollTask);
        // 解绑车机服务 + 关掉后台线程（页面没了就别占着连接）
        DrlController.unbind();
        super.onDestroy();
    }

    // =====================================================================
    // 初始化
    // =====================================================================

    private void bindViews() {
        tvConnState = findViewById(R.id.tv_conn_state);
        tvDrlState = findViewById(R.id.tv_drl_state);
        tvDrlDetail = findViewById(R.id.tv_drl_detail);
        btnDrlOn = findViewById(R.id.btn_drl_on);
        btnDrlOff = findViewById(R.id.btn_drl_off);
        btnDrlRefresh = findViewById(R.id.btn_drl_refresh);
    }

    private void bindListeners() {
        findViewById(R.id.tv_back).setOnClickListener(v -> finish());
        btnDrlOn.setOnClickListener(v -> onDrlClicked(true));
        btnDrlOff.setOnClickListener(v -> onDrlClicked(false));
        btnDrlRefresh.setOnClickListener(v -> onRefreshClicked());
    }

    // =====================================================================
    // 点击处理
    // =====================================================================

    /** 「开启日行灯」/「关闭日行灯」 */
    private void onDrlClicked(final boolean on) {
        if (busy) {
            toast("正在操作中，请稍候…");
            return;
        }
        if (!connected || !DrlController.isConnected()) {
            // 没连上就点：不崩，说清楚为什么
            connected = false;
            renderConnState(DrlController.MSG_NOT_CONNECTED);
            renderButtons();
            toastLong(DrlController.MSG_NOT_CONNECTED);
            return;
        }

        busy = true;
        renderButtons();
        tvDrlDetail.setText("正在" + (on ? "开启" : "关闭") + "日行灯…");

        DrlController.setDrl(on, new DrlController.Callback() {
            @Override
            public void onResult(boolean ok, int state, String message) {
                if (destroyed) {
                    return;
                }
                busy = false;
                if (ok) {
                    currentState = state;
                    renderDrlState(state, null);
                } else {
                    // 写失败：可能是服务刚断
                    if (!DrlController.isConnected()) {
                        connected = false;
                        renderConnState(message);
                    }
                    renderDrlState(currentState, message);
                }
                renderButtons();

                // 操作结果一定 Toast 出来；读回值和目标不一致（或读不到）用长 Toast 留够阅读时间
                final boolean matched = ok && state == (on
                        ? DrlController.STATE_ON : DrlController.STATE_OFF);
                if (matched) {
                    toast(message);
                } else {
                    if (state != DrlController.STATE_UNKNOWN) {
                        currentState = state;
                        renderDrlState(state, message);
                    }
                    toastLong(message);
                }
            }
        });
    }

    /** 「刷新状态 / 重试连接」 */
    private void onRefreshClicked() {
        // 手动重试：失败要再提示一次
        bindFailureToastShown = false;
        if (DrlController.isConnected()) {
            connected = true;
            renderConnState(DrlController.MSG_CONNECTED);
            renderButtons();
            tvDrlDetail.setText("正在读取日行灯状态…");
            toast("正在读取日行灯状态…");
            readState();
        } else {
            connected = false;
            renderConnState(null);
            renderButtons();
            tvDrlDetail.setText("正在重新连接车机服务…");
            DrlController.bind(this, bindCallback);
        }
    }

    // =====================================================================
    // 读状态
    // =====================================================================

    /** 读一次真实状态（transact 3），读回什么就显示什么。 */
    private void readState() {
        DrlController.readDrlState(new DrlController.Callback() {
            @Override
            public void onResult(boolean ok, int state, String message) {
                if (destroyed) {
                    return;
                }
                if (!ok) {
                    currentState = DrlController.STATE_UNKNOWN;
                    if (!DrlController.isConnected()) {
                        connected = false;
                        renderConnState(message);
                        renderButtons();
                    }
                    renderDrlState(DrlController.STATE_UNKNOWN, message);
                    return;
                }
                currentState = state;
                renderDrlState(state, null);
            }
        });
    }

    // =====================================================================
    // 界面刷新
    // =====================================================================

    /**
     * 连接状态那一行。
     *
     * @param message null = 正在连接中；非 null 且未连接 = 失败原因（界面统一显示「未连接」）
     */
    private void renderConnState(String message) {
        if (connected) {
            tvConnState.setText("已连接");
            tvConnState.setTextColor(color(R.color.ios_green));
        } else if (message == null) {
            tvConnState.setText("连接中…");
            tvConnState.setTextColor(color(R.color.ios_subtext));
        } else {
            tvConnState.setText("未连接（车机不支持或服务未启动）");
            tvConnState.setTextColor(color(R.color.ios_orange));
        }
    }

    /** 当前状态那一行 + 详情行。 */
    private void renderDrlState(int state, String detail) {
        tvDrlState.setText("日行灯：" + DrlController.describeState(state));
        if (state == DrlController.STATE_ON) {
            tvDrlState.setTextColor(color(R.color.ios_green));
        } else if (state == DrlController.STATE_OFF) {
            tvDrlState.setTextColor(ThemeManager.palette(this).text);
        } else {
            tvDrlState.setTextColor(color(R.color.ios_subtext));
        }

        if (detail != null && !detail.isEmpty()) {
            tvDrlDetail.setText(detail);
        } else if (state == DrlController.STATE_UNKNOWN) {
            tvDrlDetail.setText("状态未知：车机没有回传（还没连上 / 车型不支持）");
        } else {
            tvDrlDetail.setText(state == DrlController.STATE_ON ? "车机已确认开启" : "车机已确认关闭");
        }
    }

    /** 按钮可用态：没连上 / 正在操作时淡一点（仍可点，点了会说明原因，比点不动好）。 */
    private void renderButtons() {
        final boolean canTap = connected && !busy;
        final float alpha = canTap ? 1f : 0.45f;
        btnDrlOn.setAlpha(alpha);
        btnDrlOff.setAlpha(alpha);
        btnDrlRefresh.setAlpha(busy ? 0.45f : 1f);
    }

    // =====================================================================
    // 界面小工具
    // =====================================================================

    /** 取颜色资源（用 ContextCompat，避免过时 API）。 */
    private int color(int colorRes) {
        return ContextCompat.getColor(this, colorRes);
    }

    /** 短 Toast。 */
    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    /** 长 Toast（失败 / 读回不一致这类信息要留够阅读时间）。 */
    private void toastLong(String message) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }
}
