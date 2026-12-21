package com.aion.assistant.ui;

import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.CompoundButton;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.widget.SwitchCompat;
import androidx.core.content.ContextCompat;

import com.aion.assistant.R;
import com.aion.assistant.autostart.AutoStartManager;

import java.util.ArrayList;
import java.util.List;

/**
 * 「开机自启管理 / 桌面图标隐藏」页。
 *
 * <p>界面结构（横屏车机 iOS 风格）：顶部 ‹ 返回 + 大标题「开机自启管理」+ 应用数量胶囊 +
 * 「一键恢复」按钮；下面一行分段控件切换两个 Tab：</p>
 * <ul>
 *   <li><b>开机自启</b>：每个应用一行（应用名 + 「N 个开机接收器 · 当前状态」+ 包名），
 *       右侧一个开关。关 = 把该应用名下所有 BOOT_COMPLETED / LOCKED_BOOT_COMPLETED /
 *       USER_UNLOCKED / QUICKBOOT_POWERON 接收器置 DISABLED（开机不再拉起它）；
 *       开 = 恢复原始状态（通常是 DEFAULT）。</li>
 *   <li><b>桌面图标</b>：每个有 LAUNCHER 入口的第三方应用一行，开关关 = 把它的 LAUNCHER activity
 *       置 DISABLED（从桌面消失），开 = 恢复（通常是 DEFAULT）。</li>
 * </ul>
 *
 * <p>逻辑全在 {@link AutoStartManager} 里，本类只做：后台线程调用 → 主线程 Toast + 刷新列表。
 * 每次操作后都会 <b>重新扫描一遍</b>（读回真实状态），所以开关显示的一定是系统里的真实值，
 * 不会出现「界面点了但实际没生效」的假象。</p>
 *
 * <p>安全：关键系统应用（桌面 / 设置 / 电话 / 输入法…）在 {@link AutoStartManager} 的枚举阶段
 * 就不会出现在列表里；关闭「系统应用」的开机自启前还会多弹一个 ⚠ 二次确认框。</p>
 */
public class AutoStartActivity extends ImmersiveBaseActivity {

    /** 主线程 Handler：后台线程算完 / 操作完 post 回 UI */
    private final Handler uiHandler = new Handler(Looper.getMainLooper());

    /** 开机自启分组（后台扫描结果，Adapter 直接读这里） */
    private final List<AutoStartManager.Group> bootGroups = new ArrayList<>();

    /** 桌面图标分组（后台扫描结果） */
    private final List<AutoStartManager.Group> launcherGroups = new ArrayList<>();

    /** 当前 Tab：{@link AutoStartManager#KIND_BOOT} 或 {@link AutoStartManager#KIND_LAUNCHER} */
    private int currentTab = AutoStartManager.KIND_BOOT;

    /** 是否有后台操作正在跑（防止连点开关重入） */
    private boolean working = false;

    /** 快照里记录的组件数（= 本页碰过的组件总数，「一键恢复」按钮据此决定要不要确认） */
    private int snapshotCount = 0;

    /** 当前真正被改动的组件数（顶部副标题显示） */
    private int modifiedCount = 0;

    private ListView lvAutoStart;
    private TextView tvSubtitle;
    private TextView tvCount;
    private TextView tvRestore;
    private TextView tvTabBoot;
    private TextView tvTabLauncher;
    private TextView tvLoading;
    private TextView tvEmpty;

    private GroupAdapter adapter;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_autostart);

        // 返回按钮：直接结束当前页
        findViewById(R.id.tv_back).setOnClickListener(v -> finish());

        tvSubtitle = findViewById(R.id.tv_subtitle);
        tvCount = findViewById(R.id.tv_count);
        tvRestore = findViewById(R.id.tv_restore);
        tvTabBoot = findViewById(R.id.tv_tab_boot);
        tvTabLauncher = findViewById(R.id.tv_tab_launcher);
        tvLoading = findViewById(R.id.tv_loading);
        tvEmpty = findViewById(R.id.tv_empty);
        lvAutoStart = findViewById(R.id.lv_autostart);

        // Tab 切换
        tvTabBoot.setOnClickListener(v -> switchTab(AutoStartManager.KIND_BOOT));
        tvTabLauncher.setOnClickListener(v -> switchTab(AutoStartManager.KIND_LAUNCHER));

        // 一键恢复
        tvRestore.setOnClickListener(v -> confirmRestore());

        adapter = new GroupAdapter();
        lvAutoStart.setAdapter(adapter);
        // 点一行 → 弹出该应用的组件明细（每个 receiver / activity 的当前状态、原始状态）
        lvAutoStart.setOnItemClickListener((parent, view, position, id) -> {
            final List<AutoStartManager.Group> list = currentGroups();
            if (position >= 0 && position < list.size()) {
                showDetailDialog(list.get(position));
            }
        });

        switchTab(AutoStartManager.KIND_BOOT);
        reload();
    }

    // ------------------------------------------------------------------
    // Tab / 列表刷新
    // ------------------------------------------------------------------

    /** 当前 Tab 对应的数据源。 */
    private List<AutoStartManager.Group> currentGroups() {
        return currentTab == AutoStartManager.KIND_BOOT ? bootGroups : launcherGroups;
    }

    /** 切换 Tab：改高亮 + 重绑列表 + 刷新顶部文案，不重新扫描（两份数据都在内存里）。 */
    private void switchTab(int tab) {
        currentTab = tab;
        final boolean boot = (tab == AutoStartManager.KIND_BOOT);
        // 选中的 Tab：白底卡片 + iOS 蓝；未选中：透明（露出页面背景）+ 灰字
        tvTabBoot.setBackgroundResource(boot ? R.drawable.bg_card : 0);
        tvTabLauncher.setBackgroundResource(boot ? 0 : R.drawable.bg_card);
        tvTabBoot.setTextColor(ContextCompat.getColor(this, boot ? R.color.ios_blue : R.color.ios_subtext));
        tvTabLauncher.setTextColor(ContextCompat.getColor(this, boot ? R.color.ios_subtext : R.color.ios_blue));
        tvLoading.setText(boot ? "正在扫描开机广播接收器…" : "正在扫描桌面入口…");
        if (adapter != null) {
            adapter.notifyDataSetChanged();
            updateHeader();
        }
    }

    /**
     * 后台重新扫描两个 Tab 的数据，完成后回主线程刷新界面。
     * 扫描是耗时操作（要遍历上百个包），操作完也走这里，保证界面显示的是系统里的真实状态。
     */
    private void reload() {
        final Context appContext = getApplicationContext();
        tvLoading.setVisibility(View.VISIBLE);
        tvEmpty.setVisibility(View.GONE);

        new Thread(() -> {
            final List<AutoStartManager.Group> boots = AutoStartManager.loadBootGroups(appContext);
            final List<AutoStartManager.Group> launchers = AutoStartManager.loadLauncherGroups(appContext);
            final int snapshots = AutoStartManager.getSnapshotCount(appContext);
            final int modified = AutoStartManager.getModifiedComponentCount(appContext);
            uiHandler.post(() -> {
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                bootGroups.clear();
                bootGroups.addAll(boots);
                launcherGroups.clear();
                launcherGroups.addAll(launchers);
                snapshotCount = snapshots;
                modifiedCount = modified;
                tvLoading.setVisibility(View.GONE);
                adapter.notifyDataSetChanged();
                updateHeader();
            });
        }, "autostart-loader").start();
    }

    /** 顶部信息：数量胶囊 / 副标题（含已改动数）/ 空列表提示 / 「一键恢复」按钮的明暗。 */
    private void updateHeader() {
        final boolean boot = (currentTab == AutoStartManager.KIND_BOOT);
        final int count = currentGroups().size();

        tvCount.setText("共 " + count + " 个应用");

        String subtitle = boot
                ? "开机广播接收器 · 关闭后该应用不会随车机启动"
                : "桌面图标隐藏 · 关闭后图标从桌面消失";
        if (modifiedCount > 0) {
            subtitle = subtitle + " · 已改动 " + modifiedCount + " 项";
        }
        tvSubtitle.setText(subtitle);

        // 「一键恢复」：没有可恢复的东西时变淡（点击仍然给提示，不会误操作）
        tvRestore.setAlpha(snapshotCount > 0 ? 1f : 0.45f);

        if (count == 0) {
            tvEmpty.setText(boot ? "没有找到带开机广播的应用" : "没有可隐藏图标的第三方应用");
            tvEmpty.setVisibility(View.VISIBLE);
        } else {
            tvEmpty.setVisibility(View.GONE);
        }
    }

    // ------------------------------------------------------------------
    // 开关操作
    // ------------------------------------------------------------------

    /**
     * 用户拨动开关。
     *
     * @param group   所在分组
     * @param checked 用户操作后开关的新状态（true = 允许自启 / 图标显示）
     */
    private void onToggle(final AutoStartManager.Group group, final boolean checked) {
        if (group == null) {
            return;
        }
        if (working) {
            // 上一个操作还没跑完：提示一下并把开关拨回真实状态
            Toast.makeText(this, "正在处理上一个操作，请稍候…", Toast.LENGTH_SHORT).show();
            adapter.notifyDataSetChanged();
            return;
        }
        // 关闭「系统应用」的开机自启：多一道 ⚠ 二次确认（车机上有些系统服务很关键）
        if (!checked && group.systemApp) {
            confirmDialog("⚠ 关闭系统应用自启",
                    "「" + group.label + "」是系统应用，关闭它的开机广播可能影响车机功能。\n\n确定继续？",
                    () -> doToggle(group, false),
                    () -> adapter.notifyDataSetChanged());
            return;
        }
        doToggle(group, checked);
    }

    /** 真正去后台执行「开 / 关」，完成后 Toast + 重新扫描（读回校验）。 */
    private void doToggle(final AutoStartManager.Group group, final boolean checked) {
        working = true;
        final Context appContext = getApplicationContext();
        new Thread(() -> {
            AutoStartManager.OpResult result;
            try {
                result = AutoStartManager.setGroupEnabled(appContext, group, checked);
            } catch (Throwable t) {
                // 兜底：任何没预料到的异常都变成一次失败提示，不让 App 崩
                result = AutoStartManager.OpResult.fail("操作异常：" + t);
            }
            final AutoStartManager.OpResult finalResult = result;
            uiHandler.post(() -> {
                working = false;
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                Toast.makeText(AutoStartActivity.this, finalResult.message,
                        finalResult.ok ? Toast.LENGTH_SHORT : Toast.LENGTH_LONG).show();
                reload();
            });
        }, "autostart-toggle").start();
    }

    // ------------------------------------------------------------------
    // 一键恢复
    // ------------------------------------------------------------------

    /** 「一键恢复」入口：先二次确认（不可撤销感很强，实际是恢复到最初状态）。 */
    private void confirmRestore() {
        if (working) {
            Toast.makeText(this, "正在处理上一个操作，请稍候…", Toast.LENGTH_SHORT).show();
            return;
        }
        if (snapshotCount <= 0) {
            Toast.makeText(this, "本页还没有改动过任何组件", Toast.LENGTH_SHORT).show();
            return;
        }
        confirmDialog("一键恢复全部原始状态",
                "将把本页改动过的 " + snapshotCount + " 个组件恢复成操作前的原始状态"
                        + "（其它应用、其它设置一律不动）。\n\n确定继续？",
                this::doRestore,
                null);
    }

    /** 后台执行恢复，完成后 Toast + 重新扫描。 */
    private void doRestore() {
        working = true;
        final Context appContext = getApplicationContext();
        new Thread(() -> {
            AutoStartManager.OpResult result;
            try {
                result = AutoStartManager.restoreAll(appContext);
            } catch (Throwable t) {
                result = AutoStartManager.OpResult.fail("恢复异常：" + t);
            }
            final AutoStartManager.OpResult finalResult = result;
            uiHandler.post(() -> {
                working = false;
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                Toast.makeText(AutoStartActivity.this, finalResult.message,
                        finalResult.ok ? Toast.LENGTH_SHORT : Toast.LENGTH_LONG).show();
                reload();
            });
        }, "autostart-restore").start();
    }

    // ------------------------------------------------------------------
    // 详情对话框
    // ------------------------------------------------------------------

    /** 组件明细对话框：每个 receiver / activity 当前的 setting、是否生效、原始 setting。 */
    private void showDetailDialog(final AutoStartManager.Group group) {
        final boolean boot = (group.kind == AutoStartManager.KIND_BOOT);
        final StringBuilder sb = new StringBuilder();
        sb.append("包名：").append(group.packageName).append('\n');
        sb.append("类型：").append(boot ? "开机自启（广播接收器）" : "桌面图标（LAUNCHER 入口）").append('\n');
        sb.append("应用类型：").append(group.systemApp ? "系统应用" : "用户应用").append('\n');
        sb.append("组件数：").append(group.totalCount())
                .append("（生效 ").append(group.enabledCount())
                .append(" / 不生效 ").append(group.disabledCount()).append("）").append('\n');
        if (!group.appEnabled) {
            sb.append("⚠ 该应用本身已被停用，组件开着也不会生效").append('\n');
        }
        sb.append('\n');
        for (int i = 0; i < group.entries.size(); i++) {
            final AutoStartManager.Entry e = group.entries.get(i);
            sb.append("· ").append(e.shortClassName()).append('\n');
            sb.append("    当前：").append(AutoStartManager.describeSetting(e.setting))
                    .append(e.enabled ? "（生效中）" : "（不生效）").append('\n');
            if (e.original != AutoStartManager.ORIGINAL_UNKNOWN) {
                sb.append("    原始：").append(AutoStartManager.describeSetting(e.original)).append('\n');
            }
        }
        sb.append('\n');
        sb.append(boot
                ? "开关打开 = 允许该应用随车机启动；关闭 = 屏蔽它的开机广播（开机后不会被拉起）。"
                : "开关打开 = 桌面显示图标；关闭 = 隐藏图标（应用本身仍可被其它应用/服务调用）。");

        appCompatImmersiveBuilder()
                .setTitle(group.label + (group.modified() ? "（已改动）" : ""))
                .setMessage(sb.toString().trim())
                .setNegativeButton("关闭", null)
                .show();
    }

    // ------------------------------------------------------------------
    // 小工具
    // ------------------------------------------------------------------

    /**
     * 二次确认对话框。
     *
     * @param onConfirm  点「确定」要做的事
     * @param onCancel   点「取消 / 关闭」要做的事（可为 null；拨开关被取消时用来把开关拨回去）
     */
    private void confirmDialog(String title, String message, final Runnable onConfirm,
                               final Runnable onCancel) {
        appCompatImmersiveBuilder()
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton("确定", (dialog, which) -> {
                    if (onConfirm != null) {
                        onConfirm.run();
                    }
                })
                .setNegativeButton("取消", (dialog, which) -> {
                    if (onCancel != null) {
                        onCancel.run();
                    }
                })
                .setOnCancelListener(dialog -> {
                    if (onCancel != null) {
                        onCancel.run();
                    }
                })
                .show();
    }

    // ------------------------------------------------------------------
    // 列表 Adapter（两个 Tab 共用一套 item 布局）
    // ------------------------------------------------------------------

    /**
     * 分组列表 Adapter。
     *
     * <p>两个 Tab 的行长得一样（应用名 / 状态小字 / 包名 / 徽标 / 开关），所以只用一个
     * item 布局 {@code item_autostart.xml}，数据源按 {@link #currentGroups()} 动态取。</p>
     */
    private final class GroupAdapter extends BaseAdapter {

        @Override
        public int getCount() {
            return currentGroups().size();
        }

        @Override
        public Object getItem(int position) {
            return currentGroups().get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            View row = convertView;
            if (row == null) {
                row = LayoutInflater.from(AutoStartActivity.this)
                        .inflate(R.layout.item_autostart, parent, false);
            }
            final AutoStartManager.Group group = currentGroups().get(position);

            final TextView tvTitle = row.findViewById(R.id.tv_item_title);
            final TextView tvSubtitle = row.findViewById(R.id.tv_item_subtitle);
            final TextView tvDetail = row.findViewById(R.id.tv_item_detail);
            final TextView tvBadge = row.findViewById(R.id.tv_item_badge);
            final SwitchCompat swToggle = row.findViewById(R.id.sw_item_toggle);

            // 1) 应用名
            tvTitle.setText(group.label);

            // 2) 小字状态：组件数 + 当前状态
            tvSubtitle.setText(buildSubtitle(group));

            // 3) 包名（被本页改过的后面加个标记）
            tvDetail.setText(group.modified() ? (group.packageName + " · 已改动") : group.packageName);

            // 4) 徽标：已改动（紫）> 系统（橙）> 用户（绿）
            if (group.modified()) {
                tvBadge.setText("已改");
                tvBadge.setTextColor(ContextCompat.getColor(AutoStartActivity.this, R.color.ios_purple));
            } else if (group.systemApp) {
                tvBadge.setText("系统");
                tvBadge.setTextColor(ContextCompat.getColor(AutoStartActivity.this, R.color.ios_orange));
            } else {
                tvBadge.setText("用户");
                tvBadge.setTextColor(ContextCompat.getColor(AutoStartActivity.this, R.color.ios_green));
            }

            // 5) 开关：先清监听再 setChecked（否则复用行时会误触发上一行的回调），最后挂监听
            swToggle.setOnCheckedChangeListener(null);
            swToggle.setChecked(group.allEnabled());
            swToggle.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
                @Override
                public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                    onToggle(group, isChecked);
                }
            });

            return row;
        }
    }

    /** 组的小字状态文案（不同 Tab 说法不一样）。 */
    private String buildSubtitle(AutoStartManager.Group group) {
        final StringBuilder sb = new StringBuilder();
        if (group.kind == AutoStartManager.KIND_BOOT) {
            sb.append(group.totalCount()).append(" 个开机接收器 · ");
            if (group.allEnabled()) {
                sb.append("全部生效");
            } else if (group.partialDisabled()) {
                sb.append("部分禁用（生效 ").append(group.enabledCount())
                        .append("/").append(group.totalCount()).append("）");
            } else {
                sb.append("已全部禁用");
            }
            if (!group.appEnabled) {
                sb.append(" · 应用本身已停用");
            }
        } else {
            sb.append(group.totalCount()).append(" 个桌面入口 · ")
                    .append(group.allEnabled() ? "图标显示中" : "图标已隐藏");
            if (!group.appEnabled) {
                sb.append(" · 应用本身已停用");
            }
        }
        return sb.toString();
    }
}
