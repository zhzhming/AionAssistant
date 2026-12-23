package com.aion.assistant.ui;

import android.content.Context;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.aion.assistant.R;
import com.aion.assistant.apps.AppManager;
import com.aion.assistant.apps.InstalledApp;

import java.util.ArrayList;
import java.util.List;

/**
 * 应用管理页。
 *
 * <p>横屏车机 iOS 风格：顶部返回 + 大标题「应用管理」+ 应用数量；正文是一个 ListView，
 * 每项显示应用名 / 版本 / 包名 / 系统应用标记 / APK 大小。点击某一项弹详情对话框，
 * 里面列出包名、版本名/版本号、安装与更新时间、APK 大小、权限前若干条，
 * 底部是操作按钮：强制停止 / 清除数据 / 停用（启用）/ 卸载（仅非系统应用）。</p>
 *
 * <p>安全护栏（防止误操作把车机搞崩）：</p>
 * <ul>
 *   <li>关键系统应用（{@link AppManager#isCriticalSystemPackage(String)}）：强制停止 / 清除数据 /
 *       停用启用 / 卸载 四个按钮全部置灰，点击只弹「关键系统应用，已禁止操作」，不执行任何操作；</li>
 *   <li>其它系统应用（isSystemApp 但不在关键名单）：停用/启用、清除数据 前多一个 ⚠ 二次确认框
 *       「系统应用，操作可能影响车机稳定，确定继续？」；卸载按钮本来就不给系统应用；</li>
 *   <li>用户应用：保持原有行为（清除数据 / 卸载二次确认，强制停止、停用启用一步到位）。</li>
 * </ul>
 *
 * <p>耗时工作（扫描应用列表、执行操作）全部丢后台线程，结果用主线程 Handler 回到 UI。</p>
 */
public class AppsActivity extends ImmersiveBaseActivity {

    /** 详情对话框里最多列出多少条权限，多了只显示数量 */
    private static final int MAX_PERMISSION_LINES = 10;

    /** 主线程 Handler：后台线程算完后 post 回来刷新 UI */
    private final Handler uiHandler = new Handler(Looper.getMainLooper());

    /** 列表数据源（Adapter 持有同一个 List 引用，改内容后 notifyDataSetChanged 即可） */
    private final List<InstalledApp> apps = new ArrayList<>();

    private ListView lvApps;
    private TextView tvLoading;
    private TextView tvCount;
    private AppAdapter adapter;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_apps);

        // 返回按钮：直接结束当前页
        findViewById(R.id.tv_back).setOnClickListener(v -> finish());

        tvCount = findViewById(R.id.tv_count);
        tvLoading = findViewById(R.id.tv_loading);
        lvApps = findViewById(R.id.lv_apps);

        adapter = new AppAdapter(this, apps);
        lvApps.setAdapter(adapter);
        // 点击一项 → 弹详情对话框
        lvApps.setOnItemClickListener((parent, view, position, id) -> {
            if (position >= 0 && position < apps.size()) {
                showDetailDialog(apps.get(position));
            }
        });

        // 首次进入就扫描
        loadApps();
    }

    // ------------------------------------------------------------------
    // 读取应用列表（后台线程）
    // ------------------------------------------------------------------

    /**
     * 后台线程扫描已安装应用，完成后回主线程刷新列表。
     * 每次刷新都新起线程：扫描是只读操作，简单场景下不需要队列/去重。
     */
    private void loadApps() {
        // 记录当前滚动位置，刷新后尽量停在原处（操作完重新扫描时体验更好）
        final int keepPosition = lvApps.getFirstVisiblePosition();
        final int keepTop = lvApps.getChildCount() > 0 ? lvApps.getChildAt(0).getTop() : 0;
        final boolean firstLoad = apps.isEmpty();

        tvLoading.setText(firstLoad ? "正在扫描已安装应用…" : "正在刷新…");
        tvLoading.setVisibility(View.VISIBLE);

        new Thread(() -> {
            // 1) 扫描（耗时：要读上百个包的应用名、APK 文件长度）
            final List<InstalledApp> loaded = AppManager.loadInstalledApps(getApplicationContext());
            // 2) 剔除本 App 自己：避免把「强制停止/卸载」用在自己身上把界面干掉
            final String selfPackage = getPackageName();
            final List<InstalledApp> filtered = new ArrayList<>(loaded.size());
            for (int i = 0; i < loaded.size(); i++) {
                InstalledApp item = loaded.get(i);
                if (!selfPackage.equals(item.getPackageName())) {
                    filtered.add(item);
                }
            }
            // 3) 回主线程更新界面
            uiHandler.post(() -> {
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                apps.clear();
                apps.addAll(filtered);
                adapter.notifyDataSetChanged();
                tvLoading.setVisibility(View.GONE);
                tvCount.setText("共 " + apps.size() + " 个应用");
                if (!firstLoad && keepPosition > 0 && keepPosition < apps.size()) {
                    lvApps.setSelectionFromTop(keepPosition, keepTop);
                }
            });
        }, "apps-loader").start();
    }

    // ------------------------------------------------------------------
    // 详情对话框
    // ------------------------------------------------------------------

    /**
     * 详情对话框。
     *
     * <p>AlertDialog 只有 positive/negative/neutral 三个标准按钮位，放不下 4 个操作，
     * 所以用 setView 塞一个自建的内容区（标题栏和关闭按钮仍是 AlertDialog 原生的）。
     * 内容区纯代码拼装，不再额外增加 layout 文件。</p>
     */
    private void showDetailDialog(final InstalledApp app) {
        // ---- 内容区：上面是只读详情文本 ----
        final LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(20), dp(4), dp(20), dp(4));

        final TextView tvDetail = new TextView(this);
        tvDetail.setText(buildDetailText(app));
        tvDetail.setTextSize(15f);
        tvDetail.setTextColor(ContextCompat.getColor(this, R.color.ios_text));
        tvDetail.setLineSpacing(dp(2), 1.0f);
        content.addView(tvDetail, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // 详情文字可能比屏幕高（权限多的应用），套一层 ScrollView
        final ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(true);
        scroll.addView(content, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // ---- 对话框主体：标题 / 内容 / 关闭 ----
        final AlertDialog dialog = appCompatImmersiveBuilder()
                .setTitle(app.getLabel() + "（" + app.getTypeText() + "）")
                .setView(scroll)
                .setNegativeButton("关闭", null)
                .create();

        // ---- 保护策略：关键系统应用（SystemUI / 设置 / 电话 / 桌面 / 输入法…）一律禁止操作 ----
        final boolean critical = AppManager.isCriticalSystemPackage(app.getPackageName());
        if (critical) {
            // 先给一行醒目的说明，告诉用户为什么下面按钮是灰的
            final TextView tvProtected = new TextView(this);
            tvProtected.setText("⚠ 关键系统应用：为避免影响车机稳定，已禁止 强制停止 / 清除数据 / 停用 / 卸载");
            tvProtected.setTextSize(15f);
            tvProtected.setTextColor(ContextCompat.getColor(this, R.color.ios_orange));
            tvProtected.setPadding(0, dp(10), 0, 0);
            content.addView(tvProtected, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        }

        // ---- 操作按钮：等 dialog 建好后再加，按钮回调里才能 dialog.dismiss() ----
        final LinearLayout buttonRow = new LinearLayout(this);
        buttonRow.setOrientation(LinearLayout.HORIZONTAL);
        buttonRow.setPadding(0, dp(14), 0, dp(4));

        // 1) 强制停止（关键系统应用：按钮置灰，点了只提示）
        addActionButton(buttonRow, "强制停止",
                ContextCompat.getColor(this, R.color.ios_blue), critical, v -> {
                    dialog.dismiss();
                    runOperation(() -> AppManager.forceStop(getApplicationContext(), app.getPackageName()));
                });

        // 2) 清除数据：不可撤销，先二次确认；
        //    系统应用（不在关键名单里）确认文案前再加一句 ⚠ 稳定性警告
        addActionButton(buttonRow, "清除数据",
                ContextCompat.getColor(this, R.color.ios_orange), critical, v -> {
                    dialog.dismiss();
                    confirmDialog(app.isSystemApp() ? "⚠ 清除系统应用数据" : "清除数据",
                            withSystemWarning(app,
                                    "将清除「" + app.getLabel() + "」的全部数据（等同恢复出厂设置），不可撤销。"),
                            () -> runOperation(() -> AppManager.clearData(getApplicationContext(), app.getPackageName())));
                });

        // 3) 停用 / 启用：当前已停用就显示「启用」，否则显示「停用」；
        //    系统应用（不在关键名单里）要过 ⚠ 二次确认，用户应用维持原来的一步直操作
        final boolean enable = app.isDisabled();
        addActionButton(buttonRow, enable ? "启用" : "停用",
                ContextCompat.getColor(this, R.color.ios_purple), critical && !enable, v -> {
                    dialog.dismiss();
                    final Runnable action = () -> runOperation(() -> AppManager.setEnabled(
                            getApplicationContext(), app.getPackageName(), enable));
                    if (app.isSystemApp()) {
                        confirmDialog("⚠ " + (enable ? "启用" : "停用") + "系统应用",
                                withSystemWarning(app, "将对「" + app.getLabel() + "」执行"
                                        + (enable ? "启用" : "停用") + "操作。"),
                                action);
                    } else {
                        action.run();
                    }
                });

        // 4) 卸载：系统应用一般卸不掉，干脆不给按钮（关键系统应用都是系统应用，同样没有这个按钮）
        if (!app.isSystemApp()) {
            addActionButton(buttonRow, "卸载", Color.parseColor("#FF3B30"), critical, v -> {
                dialog.dismiss();
                confirmDialog("卸载应用",
                        "确定卸载「" + app.getLabel() + "」？",
                        () -> doUninstall(app));
            });
        }

        content.addView(buttonRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        dialog.show();
        applyImmersiveToWindow(dialog.getWindow());
    }

    /**
     * 确认框文案：系统应用（不在关键保护名单里）要在最前面加一句 ⚠ 稳定性警告；
     * 用户应用原样返回。
     */
    private String withSystemWarning(InstalledApp app, String detail) {
        if (app.isSystemApp()) {
            return "⚠ 系统应用，操作可能影响车机稳定，确定继续？\n\n" + detail;
        }
        return detail;
    }

    /** 详情文本：包名 / 类型 / 版本 / 状态 / 安装时间 / 更新时间 / APK 大小 / 路径 / 权限前若干条。 */
    private String buildDetailText(InstalledApp app) {
        StringBuilder sb = new StringBuilder();
        sb.append("包名：").append(app.getPackageName()).append('\n');
        sb.append("应用类型：").append(app.getTypeText()).append('\n');
        sb.append("版本名：")
                .append(app.getVersionName().isEmpty() ? "未知" : app.getVersionName()).append('\n');
        sb.append("版本号：").append(app.getVersionCode()).append('\n');
        sb.append("当前状态：").append(app.isDisabled() ? "已停用" : "已启用").append('\n');
        sb.append("安装时间：").append(app.getInstallTimeText()).append('\n');
        sb.append("更新时间：").append(app.getUpdateTimeText()).append('\n');
        sb.append("APK 大小：").append(app.getSizeText()).append('\n');
        if (!app.getSourceDir().isEmpty()) {
            sb.append("APK 路径：").append(app.getSourceDir()).append('\n');
        }

        // 权限：只列前 MAX_PERMISSION_LINES 条，剩下的提示数量
        String[] permissions = app.getPermissions();
        sb.append("权限（共 ").append(permissions.length).append(" 项）");
        if (permissions.length == 0) {
            sb.append("：无");
        } else {
            sb.append("：\n");
            int shown = Math.min(permissions.length, MAX_PERMISSION_LINES);
            for (int i = 0; i < shown; i++) {
                sb.append("　· ").append(permissions[i]).append('\n');
            }
            if (permissions.length > shown) {
                sb.append("　… 其余 ").append(permissions.length - shown).append(" 项未显示");
            }
        }
        return sb.toString().trim();
    }

    /**
     * 往按钮行里加一个「胶囊按钮」。
     * 用 TextView + bg_card（白底细边框圆角）做成 iOS 风格按钮，省掉新的 drawable 文件。
     *
     * @param textColor 正常状态下的文字颜色
     * @param blocked   true = 该操作被保护策略禁止（关键系统应用）：按钮置灰并降透明度，
     *                  点击只弹 toast「关键系统应用，已禁止操作」，绝不执行实际操作
     */
    private void addActionButton(LinearLayout row, String text, int textColor, boolean blocked,
                                 View.OnClickListener listener) {
        TextView button = new TextView(this);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(dp(4), 0, dp(4), 0);
        button.setLayoutParams(lp);
        button.setBackgroundResource(R.drawable.bg_card);
        button.setText(text);
        button.setTextSize(16f);
        button.setGravity(Gravity.CENTER);
        button.setPadding(dp(4), dp(10), dp(4), dp(10));
        button.setClickable(true);
        button.setFocusable(true);
        if (blocked) {
            // 置灰 + 半透明；点击只给提示，不执行操作（AppManager 那边还有第二道拦截）
            button.setTextColor(ContextCompat.getColor(this, R.color.ios_subtext));
            button.setAlpha(0.55f);
            button.setOnClickListener(v -> Toast.makeText(AppsActivity.this,
                    AppManager.BLOCKED_MESSAGE, Toast.LENGTH_SHORT).show());
        } else {
            button.setTextColor(textColor);
            button.setOnClickListener(listener);
        }
        row.addView(button);
    }

    /** 不可撤销操作的二次确认对话框。 */
    private void confirmDialog(String title, String message, final Runnable onConfirm) {
        appCompatImmersiveBuilder()
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton("确定", (dialog, which) -> onConfirm.run())
                .setNegativeButton("取消", null)
                .show();
    }

    // ------------------------------------------------------------------
    // 执行操作
    // ------------------------------------------------------------------

    /** 后台任务的最小接口：跑一个操作、拿回结果。 */
    private interface Operation {
        AppManager.OpResult run();
    }

    /**
     * 在后台线程执行一个操作，然后回主线程 Toast 提示并重新扫描列表
     * （停用/卸载/清数据都会改变列表里显示的内容）。
     */
    private void runOperation(final Operation operation) {
        new Thread(() -> {
            AppManager.OpResult result;
            try {
                result = operation.run();
            } catch (Throwable t) {
                // 兜底：任何没预料到的异常都变成一次失败提示，不让 App 崩
                result = AppManager.OpResult.fail("操作异常：" + t);
            }
            final AppManager.OpResult finalResult = result;
            uiHandler.post(() -> {
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                Toast.makeText(AppsActivity.this, finalResult.message, Toast.LENGTH_SHORT).show();
                loadApps();
            });
        }, "apps-operation").start();
    }

    /** 卸载：PackageInstaller 的结果是异步回传的，所以单独走回调（回调已在主线程）。 */
    private void doUninstall(final InstalledApp app) {
        AppManager.uninstall(this, app.getPackageName(), result -> {
            if (isFinishing() || isDestroyed()) {
                return;
            }
            Toast.makeText(AppsActivity.this, result.message, Toast.LENGTH_SHORT).show();
            loadApps();
        });
    }

    /** dp 转像素的小工具。 */
    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    // ------------------------------------------------------------------
    // 列表适配器
    // ------------------------------------------------------------------

    /**
     * 应用列表适配器：数据是 Activity 里那个 List，Adapter 只负责绑定 View。
     * 用 ViewHolder 缓存子控件，滑动时不重复 findViewById。
     */
    private static class AppAdapter extends BaseAdapter {
        private final Context context;
        private final LayoutInflater inflater;
        private final List<InstalledApp> data;

        AppAdapter(Context context, List<InstalledApp> data) {
            this.context = context;
            this.inflater = LayoutInflater.from(context);
            this.data = data;
        }

        @Override
        public int getCount() {
            return data.size();
        }

        @Override
        public Object getItem(int position) {
            return data.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            ViewHolder holder;
            if (convertView == null) {
                convertView = inflater.inflate(R.layout.item_app, parent, false);
                holder = new ViewHolder(convertView);
                convertView.setTag(holder);
            } else {
                holder = (ViewHolder) convertView.getTag();
            }

            InstalledApp app = data.get(position);
            // 应用名
            holder.label.setText(app.getLabel());
            // 系统 / 用户 标记（系统应用橙色，用户应用绿色）
            holder.badge.setText(app.isSystemApp() ? "系统" : "用户");
            holder.badge.setTextColor(ContextCompat.getColor(context,
                    app.isSystemApp() ? R.color.ios_orange : R.color.ios_green));
            // 包名（小字）
            holder.pkg.setText(app.getPackageName());
            // 版本 + 大小
            holder.version.setText("版本 " + app.getVersionText());
            holder.size.setText(app.getSizeText());
            // 已停用标记：只有停用时才显示
            if (app.isDisabled()) {
                holder.state.setVisibility(View.VISIBLE);
            } else {
                holder.state.setVisibility(View.GONE);
            }
            return convertView;
        }

        /** item_app.xml 里各个 TextView 的引用。 */
        private static class ViewHolder {
            final TextView label;
            final TextView badge;
            final TextView pkg;
            final TextView version;
            final TextView size;
            final TextView state;

            ViewHolder(View itemView) {
                label = itemView.findViewById(R.id.tv_app_label);
                badge = itemView.findViewById(R.id.tv_app_badge);
                pkg = itemView.findViewById(R.id.tv_app_pkg);
                version = itemView.findViewById(R.id.tv_app_version);
                size = itemView.findViewById(R.id.tv_app_size);
                state = itemView.findViewById(R.id.tv_app_state);
            }
        }
    }
}
