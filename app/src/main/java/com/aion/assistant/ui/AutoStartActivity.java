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
 * 「一键恢复」按钮；下面是一块「本页能干什么」白话导语（整块可点，点一下收起 / 展开），
 * 再下面一行分段控件切换两个 Tab：</p>
 * <ul>
 *   <li><b>开机自启</b>：每个应用一行（应用名 + 「开机启动项 ×N · 已启用/已禁用」+ 包名），
 *       右侧一个开关。关 = 把该应用名下所有 BOOT_COMPLETED / LOCKED_BOOT_COMPLETED /
 *       USER_UNLOCKED / QUICKBOOT_POWERON 接收器置 DISABLED（开机不再拉起它）；
 *       开 = 恢复原始状态（通常是 DEFAULT）。</li>
 *   <li><b>桌面图标</b>：每个有 LAUNCHER 入口的第三方应用一行，开关关 = 把它的 LAUNCHER activity
 *       置 DISABLED（从桌面消失），开 = 恢复（通常是 DEFAULT）。</li>
 * </ul>
 *
 * <p><b>文案原则（v0.4.0 用户反馈「完全看不懂」后统一改过）</b>：界面上不出现 receiver / 组件 /
 * 生效 这类术语，一律说人话 ——「开机启动项」「已启用 / 已禁用」「一键恢复」；
 * 每个术语在顶部导语里都有一句白话解释，徽标（用户 / 系统 / 已改）也在导语末尾给了图例，
 * 点某一行弹出的明细对话框开头还会再解释一遍「这些是什么、开关管什么」。</p>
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
    /** 顶部「本页能干什么」导语容器（点一下可收起 / 展开） */
    private View llGuide;
    /** 导语正文（收起时隐藏） */
    private TextView tvGuideText;
    /** 导语右上角的「收起 ▴ / 展开 ▾」小字 */
    private TextView tvGuideToggle;

    /** 导语是否处于收起状态（默认展开；只存内存，重进页面恢复展开，避免用户忘记有说明） */
    private boolean guideCollapsed = false;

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

        // 「本页能干什么」导语：整块可点，点一下收起 / 展开（给列表腾地方）
        llGuide = findViewById(R.id.ll_guide);
        tvGuideText = findViewById(R.id.tv_guide_text);
        tvGuideToggle = findViewById(R.id.tv_guide_toggle);
        llGuide.setOnClickListener(v -> toggleGuide());
        applyGuideState();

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

    // ------------------------------------------------------------------
    // 顶部「本页能干什么」导语
    // ------------------------------------------------------------------

    /** 点导语 → 收起 / 展开（收起后列表能多显示好几行）。 */
    private void toggleGuide() {
        guideCollapsed = !guideCollapsed;
        applyGuideState();
    }

    /** 把导语的收起 / 展开状态刷到界面上。 */
    private void applyGuideState() {
        if (tvGuideText == null || tvGuideToggle == null) {
            return;
        }
        tvGuideText.setVisibility(guideCollapsed ? View.GONE : View.VISIBLE);
        tvGuideToggle.setText(guideCollapsed ? "展开说明 ▾" : "收起说明 ▴");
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
        tvLoading.setText(boot ? "正在查找「会开机自启」的 App…" : "正在查找桌面图标…");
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
                // 不让不可读的条目被汇总为「已改动」；不改变快照或恢复判据。
                modifiedCount = hasUnknown(boots) || hasUnknown(launchers) ? -1 : modified;
                tvLoading.setVisibility(View.GONE);
                adapter.notifyDataSetChanged();
                updateHeader();
            });
        }, "autostart-loader").start();
    }

    private static boolean hasUnknown(List<AutoStartManager.Group> groups) {
        for (AutoStartManager.Group group : groups) {
            if (group.unknownCount() > 0) return true;
        }
        return false;
    }

    /** 顶部信息：数量胶囊 / 副标题（含已改动数）/ 空列表提示 / 「一键恢复」按钮的明暗。 */
    private void updateHeader() {
        final boolean boot = (currentTab == AutoStartManager.KIND_BOOT);
        final int count = currentGroups().size();

        tvCount.setText("共 " + count + " 个应用");

        String subtitle = boot
                ? "关闭自启会强制停止应用"
                : "隐藏图标不会卸载应用";
        if (modifiedCount < 0) {
            subtitle = "部分状态未知 · " + subtitle;
        } else if (modifiedCount > 0) {
            subtitle = subtitle + " · 已改动 " + modifiedCount + " 项";
        }
        tvSubtitle.setText(subtitle);

        // 「一键恢复」：没有可恢复的东西时变淡（点击仍然给提示，不会误操作）
        tvRestore.setAlpha(snapshotCount > 0 ? 1f : 0.45f);

        if (count == 0) {
            tvEmpty.setText(boot
                    ? "没有找到「车机开机时会自动启动」的 App"
                    : "没有找到可以隐藏桌面图标的第三方 App");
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
            confirmDialog("⚠ 这是车机自带 App",
                    "「" + group.label + "」是车机自带的系统 App，关掉它的开机自启"
                            + "可能影响某些车机功能（比如后台服务、蓝牙、导航等）。\n\n"
                            + "确定要关掉吗？（随时可以在本页再打开，或点「一键恢复」）",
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
        confirmDialog("一键恢复",
                "把本页改过的 " + snapshotCount + " 项全部还原成改之前的样子"
                        + "（开关回到原来的开/关状态；其它 App、其它系统设置一律不动）。\n\n确定继续？",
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

    /**
     * 组件明细对话框：先用一段白话说明「这些是什么、开关管什么」，
     * 再列出每个 receiver / activity 当前的 setting、是否生效、原始 setting。
     */
    private void showDetailDialog(final AutoStartManager.Group group) {
        final boolean boot = (group.kind == AutoStartManager.KIND_BOOT);
        final StringBuilder sb = new StringBuilder();

        // ---- 开头：白话解释（用户看不懂术语，这里把话说透） ----
        if (boot) {
            sb.append("开机、唤醒、校时或应用更新时，")
                    .append("应用可自动启动。")
                    .append("关闭后将强制停止应用，仍可手动打开。")
                    .append("恢复自启后，请按提示打开一次。\n");
        } else {
            sb.append("应用可能有多个桌面图标。")
                    .append("隐藏图标不会卸载应用，")
                    .append("其他应用仍可调用它。\n");
        }
        sb.append('\n');

        // ---- 基本信息 ----
        // 这个 App 是干什么的（和列表行第二行同一份文案，词典查不到就按系统/用户 App 兜底）
        sb.append("这个 App：").append(AutoStartManager.noteFor(group.packageName, group.systemApp))
                .append('\n');
        sb.append("包名：").append(group.packageName).append('\n');
        sb.append("类别：").append(boot ? "开机自启（开机启动项）" : "桌面图标").append('\n');
        sb.append("来源：").append(group.systemApp ? "车机自带 App（系统应用）" : "你自己装的 App（用户应用）").append('\n');
        if (boot) {
            sb.append("自启触发项：").append(group.totalCount()).append(" 个（开着 ")
                    .append(group.enabledCount()).append(" / 已关 ")
                    .append(group.disabledCount()).append("）").append('\n');
        } else {
            sb.append("桌面图标：").append(group.totalCount()).append(" 个（显示中 ")
                    .append(group.enabledCount()).append(" / 已隐藏 ")
                    .append(group.disabledCount()).append("）").append('\n');
        }
        if (group.unknownCount() > 0) {
            sb.append("状态未知：").append(group.unknownCount()).append(" 项\n");
        }
        if (group.appEnabled == null) {
            sb.append("应用本身状态未知\n");
        } else if (!group.appEnabled) {
            sb.append("⚠ 这个 App 本身已被停用，下面这些开关就是全开着它也不会跑").append('\n');
        }
        sb.append('\n');

        // ---- 逐个组件 ----
        for (int i = 0; i < group.entries.size(); i++) {
            final AutoStartManager.Entry e = group.entries.get(i);
            sb.append(i + 1).append(". ").append(e.shortClassName()).append('\n');
            sb.append("    现在：").append(AutoStartManager.describeSetting(e.setting))
                    .append(group.appEnabled == null || e.enabled == null ? " → 生效状态未知"
                            : e.enabled ? " → 现在能用" : " → 现在不生效").append('\n');
            if (e.original != AutoStartManager.ORIGINAL_UNKNOWN) {
                sb.append("    原来：").append(AutoStartManager.describeSetting(e.original))
                        .append("（点顶部「一键恢复」会回到这个状态）").append('\n');
            }
        }
        sb.append('\n');

        // ---- 结尾：开关怎么用 ----
        sb.append(boot
                ? "关闭自启可能影响后台服务。"
                        + "请按需设置。"
                : "开启显示图标，关闭则隐藏。");

        appCompatImmersiveBuilder()
                .setTitle(AutoStartManager.titleWithZhName(group.label, group.packageName)
                        + (group.unknownCount() == 0 && group.modified() ? "（已被本页改过）" : ""))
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
            final TextView tvNote = row.findViewById(R.id.tv_item_note);
            final TextView tvSubtitle = row.findViewById(R.id.tv_item_subtitle);
            final TextView tvDetail = row.findViewById(R.id.tv_item_detail);
            final TextView tvBadge = row.findViewById(R.id.tv_item_badge);
            final SwitchCompat swToggle = row.findViewById(R.id.sw_item_toggle);

            // 1) 应用名：命中「常见 App 词典」时带上中文名，例如 Clock → Clock（时钟）
            tvTitle.setText(AutoStartManager.titleWithZhName(group.label, group.packageName));

            // 2) 「这是什么」：词典里的白话说明（深色，最显眼）；查不到就按系统/用户 App 兜底（灰色）
            final boolean known = AutoStartManager.lookupAppNote(group.packageName) != null;
            tvNote.setText(AutoStartManager.noteFor(group.packageName, group.systemApp));
            tvNote.setTextColor(ContextCompat.getColor(AutoStartActivity.this,
                    known ? R.color.ios_text : R.color.ios_subtext));

            // 3) 小字状态：组件数 + 当前状态
            tvSubtitle.setText(buildSubtitle(group));

            // 4) 包名（被本页改过的后面加个标记）
            tvDetail.setText(group.unknownCount() == 0 && group.modified() ? (group.packageName + " · 已改动") : group.packageName);

            // 5) 徽标：已改动（紫）> 系统（橙）> 用户（绿）
            if (group.unknownCount() == 0 && group.modified()) {
                tvBadge.setText("已改");
                tvBadge.setTextColor(ContextCompat.getColor(AutoStartActivity.this, R.color.ios_purple));
            } else if (group.systemApp) {
                tvBadge.setText("系统");
                tvBadge.setTextColor(ContextCompat.getColor(AutoStartActivity.this, R.color.ios_orange));
            } else {
                tvBadge.setText("用户");
                tvBadge.setTextColor(ContextCompat.getColor(AutoStartActivity.this, R.color.ios_green));
            }

            // 6) 开关：先清监听再 setChecked（否则复用行时会误触发上一行的回调），最后挂监听
            swToggle.setOnCheckedChangeListener(null);
            if (group.unknownCount() > 0) {
                swToggle.setVisibility(View.GONE);
                return row;
            }
            swToggle.setVisibility(View.VISIBLE);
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

    /**
     * 组的小字状态文案（不同 Tab 说法不一样）。
     *
     * <p>文案尽量说人话：「开机启动项」= 上面导语里解释过的「开机广播接收器」，
     * 不再出现 receiver / 生效 / 组件 这类术语。</p>
     */
    private String buildSubtitle(AutoStartManager.Group group) {
        if (group.unknownCount() > 0) {
            return "状态未知 " + group.unknownCount() + " / " + group.totalCount() + " 项 · 请重新进入查看";
        }
        final StringBuilder sb = new StringBuilder();
        if (group.kind == AutoStartManager.KIND_BOOT) {
            // 例：开机启动项 ×2 · 已启用 / 开机启动项 ×2 · 部分禁用（关了 1 个） / 开机启动项 ×1 · 已禁用（开机不会自动启动）
            sb.append("自启触发项 ×").append(group.totalCount()).append(" · ");
            if (group.allEnabled()) {
                sb.append("已启用（开机/唤醒/校时会自动启动）");
            } else if (group.partialDisabled()) {
                sb.append("部分禁用（关了 ").append(group.disabledCount()).append(" 个）");
            } else {
                sb.append("已禁用（不会自动启动）");
            }
            if (!group.appEnabled) {
                sb.append(" · App 本身已停用");
            }
        } else {
            // 例：桌面图标 ×1 · 显示中 / 桌面图标 ×1 · 已隐藏（桌面看不到）
            sb.append("桌面图标 ×").append(group.totalCount()).append(" · ")
                    .append(group.allEnabled() ? "显示中" : "已隐藏（桌面看不到）");
            if (!group.appEnabled) {
                sb.append(" · App 本身已停用");
            }
        }
        return sb.toString();
    }
}
