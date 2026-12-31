package com.aion.assistant.ui;

import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import com.aion.assistant.R;
import com.aion.assistant.store.AppInfo;
import com.aion.assistant.store.AppInstaller;
import com.aion.assistant.store.StoreRepository;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 本地商店页（StoreActivity）。
 *
 * <p>把已有的 {@link StoreRepository}（内置离线清单 res/raw/apps.json（当前留空））和
 * {@link AppInstaller}（PackageInstaller 会话安装）接到界面上，纯原生实现、不引第三方库。</p>
 *
 * <p>界面（横屏车机，iOS 风格，沿用 activity_apps.xml 的视觉语言）：</p>
 * <ul>
 *   <li>顶部：「‹ 返回」+ 大标题「本地商店」+ 数量胶囊（如「共 N 款」）；</li>
 *   <li>搜索框：按应用名称过滤（纯内存过滤，数据量极小，无需异步/防抖）；</li>
 *   <li>ListView：每项显示 应用名 + 版本 + URL 域名标签（解析不出域名时显示「内置」）；</li>
 *   <li>点击条目 → AlertDialog 详情（名称 / 版本 / 描述或「无描述」/ 下载地址）
 *       +「下载安装」按钮 → AppInstaller.installFromUrl → Toast 提示成功或失败。</li>
 * </ul>
 *
 * <p>线程模型：读取内置清单（openRawResource + JSON 解析）放在后台线程，
 * 结果用主线程 Handler post 回 UI 刷新，和 AppsActivity 的做法一致。
 * 安装回调本身已在主线程（AppInstaller 内部用主线程 Handler / 系统广播），
 * 这里仍然统一 post 一次，避免未来改动引入线程问题。</p>
 *
 * <p>安装锁（mInstallingName）带 90 秒超时：postDelayed 定时巡检 + onResume 巡检，
 * 回调丢失时自动解锁并 Toast 提示，不会把页面永久锁死在「正在安装…」（审查 P2-14）。</p>
 *
 * <p>注意：本类只依赖 store 包的公开 API（getInstance / loadApps / getXxx /
 * installFromUrl / openUnknownSourcesSettings），不修改任何已有文件。</p>
 */
public class StoreActivity extends ImmersiveBaseActivity {

    /**
     * 安装锁超时时间（毫秒）。超过这么久还没收到 AppInstaller 的安装回调
     * （广播没来 / 系统把会话丢了 / 安装界面被用户划掉等），就认为回调已经丢失，
     * 自动把锁解开，避免页面永久卡在「正在安装…」点不动别的应用（审查 P2-14）。
     */
    private static final long INSTALL_TIMEOUT_MS = 90L * 1000L;

    /** 主线程 Handler：后台线程算完后 post 回来刷新 UI。 */
    private final Handler mUiHandler = new Handler(Looper.getMainLooper());

    /** 全量数据：内置清单里的全部应用（后台加载完成后填充）。 */
    private final List<AppInfo> mAllApps = new ArrayList<>();

    /** 当前展示的数据：搜索过滤后的子集（Adapter 持有同一个 List 引用）。 */
    private final List<AppInfo> mShownApps = new ArrayList<>();

    /** 商店数据仓库（单例，内部只持有 applicationContext）。 */
    private StoreRepository mRepository;

    /** APK 安装器（无状态，可复用）。 */
    private AppInstaller mInstaller;

    /** 当前搜索关键字（已 trim，空串表示不过滤）。 */
    private String mKeyword = "";

    /** 清单是否仍在后台加载中（用于空列表提示的判断）。 */
    private boolean mLoading = true;

    /** 正在安装的应用名（非 null 表示有一次下载/安装进行中，用来防止重复点击）。 */
    private String mInstallingName;

    /** 本次安装开始的时间戳（SystemClock.elapsedRealtime，单调时钟，不受改系统时间影响）。 */
    private long mInstallStartTime;

    /**
     * 安装代次编号：每发起一次安装就 +1。
     * 这样上一次超时解锁后、旧的迟到回调才回来时，不会误清掉新一次安装的锁（P2-14）。
     */
    private int mInstallSeq;

    /**
     * 安装锁的超时巡检任务（由 mUiHandler.postDelayed 定时触发，也在 onResume 里手动跑一次）。
     * 到点若仍未收到安装回调，就自动解锁并 Toast 提示「可能已超时」。
     */
    private final Runnable mInstallTimeoutChecker = new Runnable() {
        @Override
        public void run() {
            if (checkInstallTimeout()) {
                // 还没到超时时间（说明锁被一次新的安装刷新过）：按剩余时间再挂一次
                long elapsed = SystemClock.elapsedRealtime() - mInstallStartTime;
                mUiHandler.postDelayed(this, Math.max(INSTALL_TIMEOUT_MS - elapsed, 0L));
            }
        }
    };

    private EditText mEtSearch;
    private TextView mTvCount;
    private TextView mTvLoading;
    private TextView mTvEmpty;
    private ListView mLvStore;
    private StoreAdapter mAdapter;

    // ------------------------------------------------------------------
    // 生命周期
    // ------------------------------------------------------------------

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_store);

        mRepository = StoreRepository.getInstance(getApplicationContext());
        mInstaller = new AppInstaller();

        // 返回按钮：直接结束当前页（和 AppsActivity / ToolsActivity 一致）
        findViewById(R.id.tv_back).setOnClickListener(v -> finish());

        mTvCount = findViewById(R.id.tv_count);
        mTvLoading = findViewById(R.id.tv_loading);
        mTvEmpty = findViewById(R.id.tv_empty);
        mEtSearch = findViewById(R.id.et_search);
        mLvStore = findViewById(R.id.lv_store);

        // 列表：Adapter 只负责绑定 View，数据始终是 mShownApps 这个 List 引用
        mAdapter = new StoreAdapter(this, mShownApps);
        mLvStore.setAdapter(mAdapter);
        // 点击条目 → 弹详情对话框
        mLvStore.setOnItemClickListener((parent, view, position, id) -> {
            if (position >= 0 && position < mShownApps.size()) {
                showDetailDialog(mShownApps.get(position));
            }
        });

        // 搜索框：文字变化就即时按名称过滤（每次只遍历当前列表，主线程做完全没问题）
        mEtSearch.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
                // 不需要处理
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                // 不需要处理
            }

            @Override
            public void afterTextChanged(Editable s) {
                applyFilter(s == null ? "" : s.toString());
            }
        });

        // 进入页面就开始后台加载内置清单
        loadApps();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // P2-14：回到页面时巡检一次安装锁。若上一次安装的回调丢了（超过 90 秒没回），
        // 这里会立刻解锁并 Toast 提示，用户不用退出重进也能继续点别的应用；
        // 若还没超时，mInstallTimeoutChecker 会按剩余时间把定时器重新挂上。
        if (mInstallingName != null) {
            mUiHandler.removeCallbacks(mInstallTimeoutChecker);
            mInstallTimeoutChecker.run();
        }
    }

    @Override
    protected void onDestroy() {
        // 移除未执行的 UI 回调，避免 Activity 销毁后仍被 Handler 持有
        mUiHandler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    // ------------------------------------------------------------------
    // 读取内置清单（后台线程）
    // ------------------------------------------------------------------

    /**
     * 后台线程读取内置应用清单，完成后回主线程刷新列表。
     *
     * <p>StoreRepository.loadApps 内部做了缓存（首次 openRawResource + org.json 解析，
     * 之后直接返回缓存），所以这里的耗时主要在第一次进入本页时。</p>
     */
    private void loadApps() {
        mLoading = true;
        mTvLoading.setVisibility(View.VISIBLE);
        mTvEmpty.setVisibility(View.GONE);

        new Thread(() -> {
            List<AppInfo> loaded;
            String error = null;
            try {
                loaded = mRepository.loadApps(getApplicationContext());
            } catch (Throwable t) {
                // 兜底：任何没预料到的异常都变成一次失败提示，不让 App 崩
                loaded = new ArrayList<>();
                error = String.valueOf(t.getMessage());
            }
            final List<AppInfo> finalApps = loaded;
            final String finalError = error;

            mUiHandler.post(() -> {
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                mLoading = false;
                mAllApps.clear();
                if (finalApps != null) {
                    mAllApps.addAll(finalApps);
                }
                mTvLoading.setVisibility(View.GONE);
                if (finalError != null) {
                    Toast.makeText(StoreActivity.this,
                            "读取内置清单失败：" + finalError, Toast.LENGTH_LONG).show();
                }
                // 加载完成后按当前搜索框内容重新过滤一次（防止加载期间用户已输入关键字）
                applyFilter(mEtSearch.getText() == null ? "" : mEtSearch.getText().toString());
            });
        }, "store-loader").start();
    }

    // ------------------------------------------------------------------
    // 搜索过滤
    // ------------------------------------------------------------------

    /**
     * 按应用名称过滤：忽略大小写、子串匹配，关键字为空时显示全部。
     *
     * <p>注：内置清单里 category 全是空字符串，所以没有用
     * StoreRepository.filterByCategory（那样只会得到空列表）。</p>
     */
    private void applyFilter(String keyword) {
        mKeyword = keyword == null ? "" : keyword.trim();
        final String lower = mKeyword.toLowerCase(Locale.ROOT);

        mShownApps.clear();
        if (lower.isEmpty()) {
            mShownApps.addAll(mAllApps);
        } else {
            for (int i = 0; i < mAllApps.size(); i++) {
                AppInfo info = mAllApps.get(i);
                String name = info.getName() == null ? "" : info.getName();
                if (name.toLowerCase(Locale.ROOT).contains(lower)) {
                    mShownApps.add(info);
                }
            }
        }

        mAdapter.notifyDataSetChanged();
        updateCountText();

        boolean reserved = !mLoading && mAllApps.isEmpty();
        if (mEtSearch != null) {
            mEtSearch.setVisibility(reserved ? View.GONE : View.VISIBLE);
        }

        // 空列表提示：加载中由 tv_loading 负责，加载完且没结果才显示 tv_empty
        if (!mLoading && mShownApps.isEmpty()) {
            mTvEmpty.setText(mAllApps.isEmpty()
                    ? "本地商店 · 1.0 预留模块（暂未接入在线软件源）\n\n本版本仅保留独立安装框架与安全校验能力（HTTPS + SHA-256），不包含任何第三方商店源。"
                    : "没有找到匹配「" + mKeyword + "」的应用");
            mTvEmpty.setVisibility(View.VISIBLE);
        } else {
            mTvEmpty.setVisibility(View.GONE);
        }
    }

    /** 刷新右上角数量胶囊：空清单时显示「1.0 预留」，否则显示款数。 */
    private void updateCountText() {
        if (!mLoading && mAllApps.isEmpty()) {
            mTvCount.setText("1.0 预留");
        } else if (mKeyword.isEmpty()) {
            mTvCount.setText("共 " + mShownApps.size() + " 款");
        } else {
            mTvCount.setText("匹配 " + mShownApps.size() + " 款 · 共 " + mAllApps.size() + " 款");
        }
    }

    // ------------------------------------------------------------------
    // 详情对话框
    // ------------------------------------------------------------------

    /**
     * 应用详情对话框：标题是应用名，正文是 名称 / 版本 / 描述（空则「无描述」）/ 下载地址，
     * 底部按钮「下载安装」→ 调 AppInstaller.installFromUrl，另一个按钮「关闭」。
     */
    private void showDetailDialog(final AppInfo app) {
        if (app == null) {
            return;
        }
        appCompatImmersiveBuilder()
                .setTitle(app.getName() == null || app.getName().isEmpty() ? "应用详情" : app.getName())
                .setMessage(buildDetailText(app))
                .setPositiveButton("下载安装", (dialog, which) -> startInstall(app))
                .setNegativeButton("关闭", null)
                .show();
    }

    /** 拼详情文本：名称 / 版本 /（分类，非空才显示）/ 描述 / 下载地址。 */
    private String buildDetailText(AppInfo app) {
        StringBuilder sb = new StringBuilder();
        sb.append("名称：").append(fallback(app.getName(), "未命名")).append('\n');
        sb.append("版本：").append(fallback(app.getVersion(), "未知")).append('\n');
        // 内置清单里 category 全是空串，只有数据里真的有分类时才显示这一行
        if (!isBlank(app.getCategory())) {
            sb.append("分类：").append(app.getCategory().trim()).append('\n');
        }
        // 内置清单里 description 全是空串，统一兜底显示「无描述」
        sb.append("描述：").append(isBlank(app.getDescription())
                ? "无描述" : app.getDescription().trim()).append('\n');
        // 下载地址可能很长，这里原样给出，AlertDialog 的正文会自动换行
        sb.append("下载地址：").append(isBlank(app.getUrl())
                ? "（无下载地址，属于内置应用）" : app.getUrl().trim());
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // 下载安装
    // ------------------------------------------------------------------

    /**
     * 触发下载安装：AppInstaller 会自己起线程下载 + 走 PackageInstaller 会话安装，
     * 结果通过 InstallCallback 回主线程，这里只负责 Toast 提示。
     */
    private void startInstall(final AppInfo app) {
        // P2-14：先巡检一次——上一次安装的回调如果丢了（超过 90 秒没回），
        // 这里会先把锁解开，避免用户因为一次丢回调永远点不动商店；
        // 若确实还在安装中（未超时），checkInstallTimeout 返回 true，走下面的提示分支。
        if (checkInstallTimeout()) {
            // 同一时间只允许一次安装流程，避免重复点击产生多个下载线程
            Toast.makeText(this, "正在安装「" + mInstallingName + "」，请稍候…",
                    Toast.LENGTH_SHORT).show();
            return;
        }

        mInstallingName = app.getName();
        mInstallStartTime = SystemClock.elapsedRealtime();
        final int seq = ++mInstallSeq;
        // P2-14：挂一个 90 秒的超时巡检，到点还没收到回调就自动解锁 + Toast 提示
        mUiHandler.removeCallbacks(mInstallTimeoutChecker);
        mUiHandler.postDelayed(mInstallTimeoutChecker, INSTALL_TIMEOUT_MS);
        Toast.makeText(this, "开始下载「" + app.getName() + "」…", Toast.LENGTH_SHORT).show();

        mInstaller.installFromUrl(this, app, new AppInstaller.InstallCallback() {
            @Override
            public void onSuccess(final AppInfo installed) {
                // 回调可能来自广播接收器，统一 post 到主线程再操作 UI
                mUiHandler.post(() -> {
                    // 只有「当前这一次」安装的回调才清锁：迟到的旧回调不影响新一次安装（P2-14）
                    if (seq == mInstallSeq) {
                        clearInstallLock();
                    }
                    if (isFinishing() || isDestroyed()) {
                        return;
                    }
                    String name = installed == null ? app.getName() : installed.getName();
                    Toast.makeText(StoreActivity.this, "安装成功：" + name, Toast.LENGTH_LONG).show();
                });
            }

            @Override
            public void onFailure(final AppInfo failed, final String message) {
                mUiHandler.post(() -> {
                    if (seq == mInstallSeq) {
                        clearInstallLock();
                    }
                    if (isFinishing() || isDestroyed()) {
                        return;
                    }
                    Toast.makeText(StoreActivity.this,
                            "安装失败：" + (message == null ? "未知错误" : message),
                            Toast.LENGTH_LONG).show();
                    // 未开启「安装未知来源应用」时，给一个直达系统设置页的引导
                    if (message != null && message.contains("未知来源")) {
                        promptUnknownSourcesSettings();
                    }
                });
            }
        });
    }

    /**
     * P2-14：安装锁超时巡检。
     *
     * <p>返回 true 表示仍处于「安装中」（锁还在、且未超时）；
     * 返回 false 表示当前没有安装锁，或者锁已经超时被这里解开了。</p>
     */
    private boolean checkInstallTimeout() {
        if (mInstallingName == null) {
            return false;
        }
        final long elapsed = SystemClock.elapsedRealtime() - mInstallStartTime;
        if (elapsed < INSTALL_TIMEOUT_MS) {
            return true;
        }
        // 超时：回调大概率丢了（广播没来 / 会话被系统回收 / 安装界面被划掉），自动解锁
        final String name = mInstallingName;
        clearInstallLock();
        if (!isFinishing() && !isDestroyed()) {
            Toast.makeText(StoreActivity.this,
                    "「" + name + "」安装结果超时未返回，已解除锁定（可能仍在后台安装，可重新选择应用）",
                    Toast.LENGTH_LONG).show();
        }
        return false;
    }

    /** 清掉安装锁：复位应用名 / 时间戳，并撤掉还没触发的超时巡检（P2-14）。 */
    private void clearInstallLock() {
        mInstallingName = null;
        mInstallStartTime = 0L;
        mUiHandler.removeCallbacks(mInstallTimeoutChecker);
    }

    /** 未知来源授权引导：点「去设置」调 AppInstaller.openUnknownSourcesSettings。 */
    private void promptUnknownSourcesSettings() {
        appCompatImmersiveBuilder()
                .setTitle("需要允许安装未知来源应用")
                .setMessage("系统要求先允许本应用安装未知来源应用，是否前往设置页开启？")
                .setPositiveButton("去设置", (dialog, which) -> {
                    try {
                        mInstaller.openUnknownSourcesSettings(StoreActivity.this);
                    } catch (Exception e) {
                        Toast.makeText(StoreActivity.this,
                                "无法打开设置页：" + e.getMessage(), Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ------------------------------------------------------------------
    // 小工具
    // ------------------------------------------------------------------

    /** 字符串是否为空（null 或全空白）。 */
    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    /** 空值兜底。 */
    private static String fallback(String value, String def) {
        return isBlank(value) ? def : value.trim();
    }

    /**
     * 条目上的来源标签：取 URL 的主机名（去掉 www. 前缀，让标签更短），
     * 解析不出主机名（没有 url / 本地路径）时退化为「内置」。
     */
    private static String shortSource(AppInfo app) {
        String url = app.getUrl();
        if (isBlank(url)) {
            return "内置";
        }
        String host = null;
        try {
            host = Uri.parse(url.trim()).getHost();
        } catch (Exception ignored) {
            // Uri 解析失败按「内置」处理
        }
        if (isBlank(host)) {
            return "内置";
        }
        if (host.startsWith("www.")) {
            host = host.substring(4);
        }
        return host;
    }

    // ------------------------------------------------------------------
    // 列表适配器
    // ------------------------------------------------------------------

    /**
     * 商店列表适配器：数据是 Activity 里那个 mShownApps，Adapter 只负责绑定 View。
     * 用 ViewHolder 缓存子控件，滑动时不重复 findViewById。
     */
    private static class StoreAdapter extends BaseAdapter {

        private final LayoutInflater mInflater;
        private final List<AppInfo> mData;

        StoreAdapter(Context context, List<AppInfo> data) {
            mInflater = LayoutInflater.from(context);
            mData = data;
        }

        @Override
        public int getCount() {
            return mData.size();
        }

        @Override
        public Object getItem(int position) {
            return mData.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            ViewHolder holder;
            if (convertView == null) {
                convertView = mInflater.inflate(R.layout.item_store, parent, false);
                holder = new ViewHolder(convertView);
                convertView.setTag(holder);
            } else {
                holder = (ViewHolder) convertView.getTag();
            }

            AppInfo app = mData.get(position);
            // 第一行：应用名
            holder.name.setText(fallback(app.getName(), "未命名"));
            // 第一行右侧：URL 域名 / 「内置」标签
            holder.source.setText(shortSource(app));
            // 第二行：版本
            holder.version.setText("版本 " + fallback(app.getVersion(), "未知"));
            // 第二行附加：分类（内置数据里为空，非空时才显示）
            if (isBlank(app.getCategory())) {
                holder.category.setVisibility(View.GONE);
            } else {
                holder.category.setText(app.getCategory().trim());
                holder.category.setVisibility(View.VISIBLE);
            }
            return convertView;
        }

        /** item_store.xml 里各个 TextView 的引用。 */
        private static class ViewHolder {
            final TextView name;
            final TextView source;
            final TextView version;
            final TextView category;

            ViewHolder(View root) {
                name = root.findViewById(R.id.tv_store_name);
                source = root.findViewById(R.id.tv_store_source);
                version = root.findViewById(R.id.tv_store_version);
                category = root.findViewById(R.id.tv_store_category);
            }
        }
    }
}
