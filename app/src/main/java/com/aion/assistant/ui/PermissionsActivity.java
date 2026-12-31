package com.aion.assistant.ui;

import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.widget.SwitchCompat;
import androidx.core.content.ContextCompat;

import com.aion.assistant.R;
import com.aion.assistant.perms.PermController;

import java.util.ArrayList;
import java.util.List;

/**
 * 权限管理页（iOS 风格，横屏车机）。
 *
 * <p>一个 Activity 里两个状态，顶部返回按钮 / 系统返回键在两者间切换：</p>
 * <ol>
 *   <li><b>应用列表</b>：复用 item_app.xml 的行布局（应用名 / 系统用户标记 / 包名 /
 *       权限数量与已授予数 / 特殊权限数量）。默认只列「有可管理项（危险运行时权限 或
 *       悬浮窗 / 修改系统设置 / 安装未知来源）」的应用，右上角胶囊可切「全部应用」。
 *       点击一项进入该应用的权限详情；</li>
 *   <li><b>权限详情</b>：白卡片里逐行列出
 *       <br>· 运行时危险权限：中文可读名（如「相机」）+ 原始权限名 + SwitchCompat 开关
 *       <br>· AppOps 特殊权限：悬浮窗 / 修改系统设置 / 安装未知来源 + AppOps op 名 + SwitchCompat 开关
 *       <br>拨开关 → 后台线程调 {@link PermController} → 系统读回校验（checkPermission /
 *       AppOps 读回）→ 主线程按**读回的真实状态**回写开关 + Toast 结果。
 *       撤销 / 禁止前弹二次确认框（取消则开关回弹）。</li>
 * </ol>
 *
 * <p><b>安全护栏</b>：关键系统应用（{@link com.aion.assistant.apps.AppManager#isCriticalSystemPackage}）
 * 详情页里所有开关置灰锁定、点整行只弹「已禁止修改权限」，{@link PermController} 内部还会再拦一次。
 * 本页不提供「一键全授权」。</p>
 *
 * <p>所有 PackageManager / AppOps 调用都在后台线程，结果 post 回主线程刷新 UI。</p>
 */
public class PermissionsActivity extends ImmersiveBaseActivity {

    /** 主线程 Handler：后台线程算完后 post 回来刷新 UI */
    private final Handler uiHandler = new Handler(Looper.getMainLooper());

    /** 应用列表数据源（Adapter 持有同一个 List 引用，改内容后 notifyDataSetChanged 即可） */
    private final List<PermController.AppPerms> apps = new ArrayList<>();

    /** 详情页当前每一行（用来按开关实际位置重算统计） */
    private final List<PermRow> currentRows = new ArrayList<>();

    private ListView lvApps;
    private TextView tvLoading;
    private TextView tvCount;
    private TextView tvFilter;
    private TextView tvTitle;
    private TextView tvSubtitle;
    private TextView tvBack;
    private FrameLayout cardList;
    /** 列表页的白话导语卡片（「这个页面能干什么？」，进详情就隐藏） */
    private LinearLayout cardIntro;
    private LinearLayout detailRoot;
    private LinearLayout llPermList;
    private TextView tvPermEmpty;
    private TextView tvDetailLabel;
    private TextView tvDetailPkg;
    private TextView tvDetailStats;
    private TextView tvDetailBadge;
    /** 详情页顶部一句说明（正在看哪个 App、开关怎么用） */
    private TextView tvDetailIntro;

    private AppPermAdapter adapter;

    /** 是否正在显示详情页 */
    private boolean showingDetail = false;
    /** 列表筛选：false = 只列有可管理项的应用；true = 全部已安装应用 */
    private boolean includeAll = false;
    /** 列表是否正在后台扫描（避免筛选连点重复起线程） */
    private boolean scanning = false;
    /** 当前详情页对应的应用；null = 不在详情页 */
    private PermController.AppPerms current;
    private long detailRevision;

    /** 程序化 setChecked 时屏蔽监听（SwitchCompat.setChecked 会触发 OnCheckedChangeListener） */
    private boolean suppressSwitchCallback = false;

    /** 列表默认副标题 */
    private static final String LIST_SUBTITLE = "按 App 单独允许 / 禁止它的权限，点开关就生效";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_permissions);

        // 返回按钮：详情 → 回列表；列表 → 关页面（onBackPressed 同一套逻辑）
        tvBack = findViewById(R.id.tv_back);
        tvBack.setOnClickListener(v -> handleBack());

        tvTitle = findViewById(R.id.tv_title);
        tvSubtitle = findViewById(R.id.tv_subtitle);
        tvCount = findViewById(R.id.tv_count);
        tvFilter = findViewById(R.id.tv_filter);
        cardList = findViewById(R.id.card_list);
        lvApps = findViewById(R.id.lv_apps);
        tvLoading = findViewById(R.id.tv_loading);
        detailRoot = findViewById(R.id.detail_root);
        llPermList = findViewById(R.id.ll_perm_list);
        tvPermEmpty = findViewById(R.id.tv_perm_empty);
        tvDetailLabel = findViewById(R.id.tv_detail_label);
        tvDetailPkg = findViewById(R.id.tv_detail_pkg);
        tvDetailStats = findViewById(R.id.tv_detail_stats);
        tvDetailBadge = findViewById(R.id.tv_detail_badge);
        tvDetailIntro = findViewById(R.id.tv_detail_intro);
        cardIntro = findViewById(R.id.card_intro);

        // 「这个页面能干什么？」导语：从 XML 里摘出来挂成 ListView 的头部
        // （跟着列表一起滚；屏幕矮时不会把列表挤没）
        ViewGroup introParent = (ViewGroup) cardIntro.getParent();
        if (introParent != null) {
            introParent.removeView(cardIntro);          // 先从原来的位置摘掉
        }
        cardIntro.setBackgroundResource(android.R.color.transparent);   // 本来就在白色卡片里，别再套一层白底
        cardIntro.setElevation(0f);
        // ListView 的 header 必须是 AbsListView.LayoutParams，否则 setupChild 强转会崩
        cardIntro.setLayoutParams(new AbsListView.LayoutParams(
                AbsListView.LayoutParams.MATCH_PARENT, AbsListView.LayoutParams.WRAP_CONTENT));

        // 列表
        adapter = new AppPermAdapter(this, apps);
        lvApps.addHeaderView(cardIntro, null, false);   // false = 头部不可点
        lvApps.setAdapter(adapter);
        lvApps.setOnItemClickListener((parent, view, position, id) -> {
            // 有 1 个 header，点击下标要减掉头部数量才是 apps 的下标
            final int dataPos = position - lvApps.getHeaderViewsCount();
            if (dataPos >= 0 && dataPos < apps.size()) {
                openDetail(apps.get(dataPos));
            }
        });

        // 筛选胶囊：仅含权限 ↔ 全部应用（改完重新扫描）
        updateFilterText();
        tvFilter.setOnClickListener(v -> {
            includeAll = !includeAll;
            updateFilterText();
            loadApps();
        });

        // 首次进入扫描应用列表
        loadApps();
    }

    /** 顶部「‹ 返回」按钮 / 系统返回键：详情页先退回列表，列表页才真正退出 */
    @Override
    public void onBackPressed() {
        handleBack();
    }

    private void handleBack() {
        if (showingDetail) {
            showListView();
        } else {
            finishingBack();
        }
    }

    /** 结束页面：走系统默认返回（保留 App 的动画/返回栈行为） */
    private void finishingBack() {
        super.onBackPressed();
    }

    // ------------------------------------------------------------------
    // ① 应用列表
    // ------------------------------------------------------------------

    /** 后台线程扫描应用，完成后回主线程刷新列表 */
    private void loadApps() {
        if (scanning) {
            return;
        }
        scanning = true;
        tvLoading.setText("正在扫描已安装应用…");
        tvLoading.setVisibility(View.VISIBLE);
        tvCount.setText("扫描中…");

        final int wantIncludeAll = includeAll ? 1 : 0;
        new Thread(() -> {
            final List<PermController.AppPerms> loaded =
                    PermController.loadApps(getApplicationContext(), wantIncludeAll == 1);
            uiHandler.post(() -> {
                scanning = false;
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                // 扫描期间用户切了筛选 → 用新条件重扫一次
                if ((includeAll ? 1 : 0) != wantIncludeAll) {
                    loadApps();
                    return;
                }
                apps.clear();
                apps.addAll(loaded);
                adapter.notifyDataSetChanged();
                tvLoading.setText(loaded.isEmpty()
                        ? (includeAll ? "没有找到已安装应用" : "没有找到含权限的应用，可切「全部应用」查看")
                        : "");
                tvLoading.setVisibility(loaded.isEmpty() ? View.VISIBLE : View.GONE);
                tvCount.setText(apps.size() + " 个应用");
            });
        }, "perms-load-apps").start();
    }

    private void updateFilterText() {
        tvFilter.setText(includeAll ? "筛选：全部应用" : "筛选：仅含权限");
    }

    /**
     * 从详情退回列表。
     * 列表数据可能是进详情前的旧快照（这期间改过权限），所以回来后重新扫一遍。
     */
    private void showListView() {
        showingDetail = false;
        current = null;
        currentRows.clear();
        llPermList.removeAllViews();

        detailRoot.setVisibility(View.GONE);
        cardList.setVisibility(View.VISIBLE);
        tvFilter.setVisibility(View.VISIBLE);
        tvTitle.setText("权限管理");
        tvSubtitle.setText(LIST_SUBTITLE);
        tvCount.setText(apps.isEmpty() ? "扫描中…" : apps.size() + " 个应用");

        loadApps();
    }

    // ------------------------------------------------------------------
    // ② 权限详情
    // ------------------------------------------------------------------

    /**
     * 打开某应用的权限详情。
     * 先用列表里的快照立刻渲染（秒开），再后台读一遍实时状态覆盖。
     */
    private void openDetail(final PermController.AppPerms app) {
        final long revision = ++detailRevision;
        current = app;
        showingDetail = true;

        // 顶部标题换成应用名（带中文名，如「Clock（时钟）」）+ 白话说明 + 包名
        tvTitle.setText(app.getDisplayName());
        tvSubtitle.setText(app.explain + " · " + app.packageName);
        tvDetailLabel.setText(app.getDisplayName());
        tvDetailPkg.setText(app.packageName);
        updateBadge(app);

        cardList.setVisibility(View.GONE);
        detailRoot.setVisibility(View.VISIBLE);
        tvFilter.setVisibility(View.GONE);
        setDetailIntro(app);

        // 先按快照渲染
        renderPermRows(app);

        // 后台读实时状态，读完覆盖快照
        final String pkg = app.packageName;
        new Thread(() -> {
            final PermController.AppPerms fresh =
                    PermController.loadAppDetail(getApplicationContext(), pkg);
            uiHandler.post(() -> {
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                if (!showingDetail || revision != detailRevision || current == null || !pkg.equals(current.packageName)) {
                    return;   // 已经切走 / 退出详情了
                }
                if (fresh == null) {
                    toast("应用权限状态未知，无法读取详情：" + pkg, true);
                    showListView();
                    return;
                }
                current = fresh;
                tvTitle.setText(fresh.getDisplayName());
                tvSubtitle.setText(fresh.explain + " · " + fresh.packageName);
                tvDetailLabel.setText(fresh.getDisplayName());
                tvDetailPkg.setText(fresh.packageName);
                setDetailIntro(fresh);
                updateBadge(fresh);
                renderPermRows(fresh);
            });
        }, "perms-detail").start();
    }

    /** 详情页顶部那句白话说明：这个 App 是干嘛的 + 开关怎么用 + 每行写了什么 */
    private void setDetailIntro(PermController.AppPerms app) {
        tvDetailIntro.setText("「" + app.getDisplayName() + "」是" + app.explain + "。"
                + "开关表示显式允许；其余模式以行内标注为准。状态未知时请重新进入详情。"
                + "请先查看各项权限的用途和影响。");
    }

    /** 应用信息卡右侧的 系统 / 用户 / 关键 标记 */
    private void updateBadge(PermController.AppPerms app) {
        if (app.critical) {
            tvDetailBadge.setText("关键系统应用 · 已锁定");
            tvDetailBadge.setTextColor(ContextCompat.getColor(this, R.color.ios_red));
        } else if (app.systemApp) {
            tvDetailBadge.setText("系统应用");
            tvDetailBadge.setTextColor(ContextCompat.getColor(this, R.color.ios_orange));
        } else {
            tvDetailBadge.setText("用户应用");
            tvDetailBadge.setTextColor(ContextCompat.getColor(this, R.color.ios_green));
        }
    }

    /** 渲染详情里的全部权限行（两类分组 + 行 + 统计） */
    private void renderPermRows(final PermController.AppPerms app) {
        llPermList.removeAllViews();
        currentRows.clear();

        // ---- 分组 1：运行时危险权限 ----
        addSectionHeader("① 危险权限");
        if (app.runtime.isEmpty()) {
            addHintRow("未申请危险权限。");
        } else {
            for (int i = 0; i < app.runtime.size(); i++) {
                addPermRow(app.runtime.get(i), app);
            }
        }

        // ---- 分组 2：AppOps 特殊权限 ----
        addSectionHeader("② 特殊权限");
        if (app.ops.isEmpty()) {
            addHintRow("未申请特殊权限。");
        } else {
            for (int i = 0; i < app.ops.size(); i++) {
                addPermRow(app.ops.get(i), app);
            }
        }

        if (app.critical) {
            addHintRow("🔒 关键应用权限已锁定，"
                    + "修改可能导致车机异常或无法启动。");
        }

        // 空态提示
        tvPermEmpty.setVisibility(app.isEmpty() ? View.VISIBLE : View.GONE);

        // 统计（按当前快照）
        refreshStats();
    }

    /** 分组标题行（小字灰色，加粗） */
    private void addSectionHeader(String text) {
        TextView header = new TextView(this);
        header.setText(text);
        header.setTextSize(14f);
        header.setTextColor(ContextCompat.getColor(this, R.color.ios_subtext));
        header.setPadding(dp(20), dp(14), dp(20), dp(4));
        llPermList.addView(header);
    }

    /** 占位提示行（无权限 / 关键系统应用提示） */
    private void addHintRow(String text) {
        TextView hint = new TextView(this);
        hint.setText(text);
        hint.setTextSize(15f);
        hint.setTextColor(ContextCompat.getColor(this, R.color.ios_subtext));
        hint.setPadding(dp(20), dp(10), dp(20), dp(10));
        llPermList.addView(hint);
    }

    /** 一个权限行：中文名 + 原始权限名/AppOps 说明 + SwitchCompat 开关 */
    private void addPermRow(final PermController.PermItem item, final PermController.AppPerms app) {
        View row = LayoutInflater.from(this).inflate(R.layout.item_perm, llPermList, false);
        final TextView name = row.findViewById(R.id.tv_perm_name);
        final TextView detail = row.findViewById(R.id.tv_perm_detail);
        final SwitchCompat sw = row.findViewById(R.id.sw_perm);

        final TextView explain = row.findViewById(R.id.tv_perm_explain);

        final PermRow permRow = new PermRow(item, name, sw);
        detail.setText(item.detail);
        // 白话解释：这项权限能干嘛 + 禁止后会怎样（看不懂权限名也能看这句）
        explain.setText(item.explain);
        bindState(permRow, item.state);

        if (app.critical) {
            // 关键系统应用：开关置灰锁定，点整行只弹提示，绝不执行操作
            sw.setEnabled(false);
            sw.setAlpha(0.4f);
            name.setTextColor(ContextCompat.getColor(this, R.color.ios_subtext));
            explain.setTextColor(ContextCompat.getColor(this, R.color.ios_subtext));
            row.setClickable(true);
            row.setOnClickListener(v -> toast(PermController.BLOCKED_MESSAGE, false));
        } else {
            sw.setOnCheckedChangeListener((buttonView, isChecked) -> {
                if (suppressSwitchCallback) {
                    return;
                }
                onSwitchChanged(permRow, isChecked, app);
            });
        }

        currentRows.add(permRow);
        llPermList.addView(row);
        addDivider();
    }

    /** 行间细分隔线（0.5dp 的 ios_divider 色） */
    private void addDivider() {
        View divider = new View(this);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, dp(0.5f)));
        lp.setMargins(dp(20), 0, 0, 0);
        divider.setLayoutParams(lp);
        divider.setBackgroundColor(ContextCompat.getColor(this, R.color.ios_divider));
        llPermList.addView(divider);
    }

    /**
     * 程序化改开关状态：先屏蔽监听，避免 setChecked 反过来又触发一次「用户拨开关」。
     */
    private void setSwitchQuietly(SwitchCompat sw, boolean checked) {
        suppressSwitchCallback = true;
        try {
            sw.setChecked(checked);
        } finally {
            suppressSwitchCallback = false;
        }
    }

    private void bindState(PermRow row, PermController.State state) {
        row.state = state;
        row.name.setText((state.label.isEmpty() ? "" : "【" + state.label + "】") + row.item.title);
        if (state == PermController.State.UNKNOWN) {
            row.sw.setVisibility(View.GONE);
            return;
        }
        setSwitchQuietly(row.sw, state == PermController.State.ON);
        row.sw.setVisibility(View.VISIBLE);
    }

    /** 只统计读回值，不使用开关的临时位置。 */
    private void refreshStats() {
        int rtTotal = 0, rtOn = 0, opTotal = 0, opOn = 0, unknown = 0;
        for (int i = 0; i < currentRows.size(); i++) {
            PermRow row = currentRows.get(i);
            boolean on = row.state == PermController.State.ON;
            if (row.state == PermController.State.UNKNOWN) unknown++;
            if (row.item.appOp) {
                opTotal++;
                if (on) {
                    opOn++;
                }
            } else {
                rtTotal++;
                if (on) {
                    rtOn++;
                }
            }
        }
        // 统计用白话：已允许几项 / 共几项（危险权限、特殊权限各多少）
        String prefix = unknown == 0 ? "" : "未知 " + unknown + " · ";
        tvDetailStats.setText(prefix + "已允许 " + (rtOn + opOn) + " / " + (rtTotal + opTotal) + " 项"
                + "（危险权限 " + rtOn + "/" + rtTotal + "，特殊权限 " + opOn + "/" + opTotal + "）");
        tvCount.setText(prefix + "已允许 " + (rtOn + opOn) + " / " + (rtTotal + opTotal));
    }

    // ------------------------------------------------------------------
    // 开关操作
    // ------------------------------------------------------------------

    /**
     * 用户拨动了一个开关（监听已过滤程序化 setChecked）。
     *
     * @param want 用户希望的新状态（true = 开 / 授予 / 允许）
     */
    private void onSwitchChanged(final PermRow row, final boolean want, final PermController.AppPerms app) {
        // 确认框打开期间也不能让先前的后台刷新替换回填目标。
        detailRevision++;
        final PermController.PermItem item = row.item;
        if (want) {
            // 授予 / 允许：直接执行（没有破坏性）
            applyChange(row, true, app);
            return;
        }
        // 撤销 / 禁止：二次确认，取消则把开关弹回「开」
        appCompatImmersiveBuilder()
                .setTitle("要禁止「" + item.title + "」吗？")
                .setMessage(app.label + "（" + app.packageName + "）\n\n"
                        + item.explain + "\n\n点「确定」立即禁止；之后随时可以再打开。")
                .setPositiveButton("确定", (dialog, which) -> applyChange(row, false, app))
                .setNegativeButton("取消", (dialog, which) -> bindState(row, row.state))
                .setOnCancelListener(dialog -> bindState(row, row.state))
                .show();
    }

    /** 在后台线程执行写操作，回主线程按读回的真实状态回写开关 + Toast 结果 */
    private void applyChange(final PermRow row, final boolean enable, final PermController.AppPerms app) {
        final long request = ++row.request;
        final String pkg = app.packageName;
        final Context appCtx = getApplicationContext();
        new Thread(() -> {
            PermController.Result outcome;
            try {
                outcome = PermController.setEnabled(appCtx, pkg, row.item, enable);
            } catch (Throwable t) {
                // 兜底：任何没预料到的异常都变成一次失败提示，不让 App 崩
                outcome = PermController.Result.fail("操作异常：" + t, PermController.State.UNKNOWN, false);
            }
            final PermController.Result result = outcome;
            uiHandler.post(() -> {
                if (isFinishing() || isDestroyed() || !currentRows.contains(row) || request != row.request) {
                    return;
                }
                bindState(row, result.state);
                refreshStats();
                toast(result.message, !result.ok);
            });
        }, "perms-toggle").start();
    }

    // ------------------------------------------------------------------
    // 小工具
    // ------------------------------------------------------------------

    private void toast(String message, boolean longDuration) {
        if (message == null || message.isEmpty() || isFinishing() || isDestroyed()) {
            return;
        }
        Toast.makeText(this, message, longDuration ? Toast.LENGTH_LONG : Toast.LENGTH_SHORT).show();
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    /** 详情页一行的引用（item + 开关），统计用 */
    private static final class PermRow {
        final PermController.PermItem item;
        final SwitchCompat sw;
        final TextView name;
        PermController.State state;
        long request;

        PermRow(PermController.PermItem item, TextView name, SwitchCompat sw) {
            this.name = name;
            this.item = item;
            this.sw = sw;
        }
    }

    // ------------------------------------------------------------------
    // 列表适配器（复用 item_app.xml）
    // ------------------------------------------------------------------

    /**
     * 应用列表适配器：数据是 Activity 里那个 List，Adapter 只负责绑定 View。
     * 用 ViewHolder 缓存子控件，滑动时不重复 findViewById。
     */
    private static class AppPermAdapter extends BaseAdapter {
        private final Context context;
        private final LayoutInflater inflater;
        private final List<PermController.AppPerms> data;

        AppPermAdapter(Context context, List<PermController.AppPerms> data) {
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

            PermController.AppPerms app = data.get(position);
            // 应用名
            holder.label.setText(app.label);
            // 关键系统应用（红）/ 系统应用（橙）/ 用户应用（绿）
            if (app.critical) {
                holder.badge.setText("关键");
                holder.badge.setTextColor(ContextCompat.getColor(context, R.color.ios_red));
            } else if (app.systemApp) {
                holder.badge.setText("系统");
                holder.badge.setTextColor(ContextCompat.getColor(context, R.color.ios_orange));
            } else {
                holder.badge.setText("用户");
                holder.badge.setTextColor(ContextCompat.getColor(context, R.color.ios_green));
            }
            // 包名
            // 第二行：中文名 + 这个 App 是干嘛的 + 包名
            // 例：Clock（时钟）· 车机自带闹钟 / 时钟 · com.android.deskclock
            // 字典里没有的：车机自带应用 / 你自己装的 App
            holder.pkg.setEllipsize(TextUtils.TruncateAt.END);   // item_app.xml 原来是 middle，会把中间的说明切掉
            holder.pkg.setText(app.getDisplayName() + " · " + app.explain + " · " + app.packageName);
            // 权限数量 / 已授予数
            holder.version.setText(app.runtimeSummary());
            // 特殊权限（AppOps）数量 / 已允许数
            if (app.opTotal > 0) {
                holder.size.setText(app.opSummary());
            } else {
                holder.size.setText("");
            }
            // 关键系统应用：右侧打「禁止修改」标记（item_app.xml 里那格默认文案是「已停用」）
            holder.state.setText("禁止修改");
            holder.state.setVisibility(app.critical ? View.VISIBLE : View.GONE);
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
