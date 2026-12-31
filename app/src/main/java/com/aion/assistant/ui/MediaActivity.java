package com.aion.assistant.ui;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.aion.assistant.R;
import com.aion.assistant.media.MediaInfo;
import com.aion.assistant.media.MediaMonitor;
import com.aion.assistant.media.MediaMonitorService;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 「媒体监听」界面 —— 看一眼车机现在在放什么歌。
 *
 * <p>界面元素：</p>
 * <ul>
 *   <li>顶部：返回按钮 + 标题「媒体监听」+ 右上角授权状态胶囊；</li>
 *   <li>中间：读到媒体信息就显示卡片（歌曲名 / 歌手 / 专辑 / 来源包名 / 播放状态）；
 *       读不到则按原因显示不同文案 —— 未授权 / 读取失败（无权限或被拒）/ 暂无会话 / 有会话但没元数据；</li>
 *   <li>底部：「刷新」按钮（重新读一次）+「去授权通知使用权」按钮（跳系统设置页，Action 用
 *       {@code Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS}，API 22 起的公开常量）。</li>
 * </ul>
 *
 * <p>业务逻辑全在 {@link MediaMonitor} 里，本类只负责「读 → 显示 → 响应点击」。
 * 读 MediaSession 要跨进程访问系统服务，所以放在后台线程做，读完 post 回主线程更新界面。</p>
 *
 * <p>注意：本界面不做轮询（车机上省电），仅在前台监听会话变化，进入及手动刷新仍可主动读取。</p>
 */
public class MediaActivity extends ImmersiveBaseActivity {

    private static final String TAG = "MediaActivity";

    /** 没有在途请求时的请求序号 */
    private static final int NO_REQUEST = 0;

    // ---- 顶部 ----
    /** 右上角授权状态胶囊：未授权 / 已授权 / 已授权 · 服务已连接 */
    private TextView mTvPermission;
    // ---- 媒体信息卡片 ----
    /** 整张卡片：有媒体信息时 VISIBLE，没有时 GONE */
    private View mLlMediaCard;
    private TextView mTvSongTitle;
    private TextView mTvSongArtist;
    private TextView mTvSongAlbum;
    private TextView mTvPackage;
    private TextView mTvPlayState;
    // ---- 空状态 ----
    private TextView mTvEmpty;
    // ---- 底部按钮 ----
    private Button mBtnRefresh;
    private Button mBtnGrant;

    /** 主线程 Handler：后台线程读完媒体信息后 post 回来更新界面 */
    private final Handler mHandler = new Handler(Looper.getMainLooper());

    /**
     * 请求序号：每发起一次读取就 +1，后台线程的回调只有带着<b>当前</b>序号才允许更新界面。
     *
     * <p>这里刻意不用布尔锁（一个「读取中 true/false」标记）：布尔锁的复位只写在回调里，一旦回调被丢掉
     * （页面切走时 {@code isFinishing()} 提前 return，或 onDestroy 里 removeCallbacks 清掉），
     * 锁就永远为 true、按钮永远卡在「读取中…」。用序号后，旧回调对不上号会被直接丢弃，
     * 界面状态由新请求或 {@link #onResume()} 的复位接管，不存在卡死。</p>
     */
    private int mRequestSeq = NO_REQUEST;
    /** 正在等待回调的请求序号；{@link #NO_REQUEST} 表示当前没有在途请求 */
    private int mPendingSeq = NO_REQUEST;
    private boolean mResumed;
    private boolean mRefreshAgain;
    private SessionObserver mObserver;

    /** MediaController membership is reconciled with the worker's single enumeration. */
    private final class SessionObserver {
        private final MediaSessionManager manager;
        private final MediaSessionManager.OnActiveSessionsChangedListener active = sessions -> changed();
        private final Map<MediaSession.Token, MediaController> controllers = new HashMap<>();
        private boolean listening;
        private boolean closed;
        private final MediaController.Callback callback = new MediaController.Callback() {
            @Override public void onMetadataChanged(MediaMetadata metadata) { changed(); }
            @Override public void onPlaybackStateChanged(PlaybackState state) { changed(); }
            @Override public void onSessionDestroyed() { changed(); }
        };

        SessionObserver(MediaSessionManager manager) { this.manager = manager; }

        void start() {
            if (manager == null) return;
            try {
                manager.addOnActiveSessionsChangedListener(active,
                        MediaMonitorService.getListenerComponent(MediaActivity.this), mHandler);
                listening = true;
            } catch (RuntimeException componentDenied) {
                try {
                    manager.addOnActiveSessionsChangedListener(active, null, mHandler);
                    listening = true;
                } catch (RuntimeException denied) {
                    Log.w(TAG, "监听活动媒体会话失败，保留手动读取", denied);
                }
            }
        }

        private void changed() {
            if (mObserver != this || !mResumed || isFinishing() || isDestroyed()) return;
            if (mPendingSeq == NO_REQUEST) refresh();
            else mRefreshAgain = true;
        }

        synchronized void reconcile(List<MediaController> sessions) {
            if (closed) return;
            Set<MediaSession.Token> current = new HashSet<>();
            if (sessions != null) for (MediaController controller : sessions) {
                if (controller == null) continue;
                try {
                    MediaSession.Token token = controller.getSessionToken();
                    if (current.add(token) && !controllers.containsKey(token)) {
                        controller.registerCallback(callback, mHandler);
                        controllers.put(token, controller);
                    }
                } catch (RuntimeException error) {
                    Log.w(TAG, "监听单个媒体会话失败", error);
                }
            }
            Iterator<Map.Entry<MediaSession.Token, MediaController>> it = controllers.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<MediaSession.Token, MediaController> entry = it.next();
                if (!current.contains(entry.getKey())) {
                    unregister(entry.getValue());
                    it.remove();
                }
            }
        }

        private void unregister(MediaController controller) {
            try {
                controller.unregisterCallback(callback);
            } catch (RuntimeException error) {
                Log.w(TAG, "移除媒体会话监听失败", error);
            }
        }

        synchronized void close() {
            closed = true;
            if (listening) {
                try {
                    manager.removeOnActiveSessionsChangedListener(active);
                } catch (RuntimeException error) {
                    Log.w(TAG, "移除活动媒体会话监听失败", error);
                }
                listening = false;
            }
            for (MediaController controller : controllers.values()) unregister(controller);
            controllers.clear();
        }
    }

    private void stopObserving() {
        SessionObserver old = mObserver;
        mObserver = null;
        if (old != null) old.close();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_media);

        bindViews();
        bindListeners();
        // 首次进入的读取交给 onResume（onCreate 之后必定走 onResume，避免重复读一次）
    }

    @Override
    protected void onResume() {
        super.onResume();
        mResumed = true;
        // 上一轮读取如果在页面切走时被打断（回调被 removeCallbacks 清掉 / 被 isFinishing 拦掉），
        // 这里无条件复位「读取中」状态，保证按钮永远是可点的「刷新」，不会卡死
        resetRefreshState();
        // 每次回到界面都重读一次：用户可能刚从系统设置里授权完返回
        refresh();
    }

    @Override
    protected void onPause() {
        mResumed = false;
        stopObserving();
        // Binder 已在途时不能强制中止，但旧结果不得再回写视图。
        mPendingSeq = NO_REQUEST;
        mHandler.removeCallbacksAndMessages(null);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        mResumed = false;
        stopObserving();
        mPendingSeq = NO_REQUEST;
        // 清掉还没执行完的回调，避免界面销毁后还去碰 View
        mHandler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    // =====================================================================
    // 初始化
    // =====================================================================

    private void bindViews() {
        mTvPermission = findViewById(R.id.tv_permission);
        mLlMediaCard = findViewById(R.id.ll_media_card);
        mTvSongTitle = findViewById(R.id.tv_song_title);
        mTvSongArtist = findViewById(R.id.tv_song_artist);
        mTvSongAlbum = findViewById(R.id.tv_song_album);
        mTvPackage = findViewById(R.id.tv_package);
        mTvPlayState = findViewById(R.id.tv_play_state);
        mTvEmpty = findViewById(R.id.tv_empty);
        mBtnRefresh = findViewById(R.id.btn_refresh);
        mBtnGrant = findViewById(R.id.btn_grant);
    }

    private void bindListeners() {
        // 返回
        View btnBack = findViewById(R.id.tv_back);
        btnBack.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });

        // 刷新
        mBtnRefresh.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                refresh();
            }
        });

        // 去授权通知使用权
        mBtnGrant.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openNotificationAccessSettings();
            }
        });
    }

    // =====================================================================
    // 读取 + 刷新界面
    // =====================================================================

    /**
     * 刷新：先看有没有「通知使用权」，有就后台读一次 MediaSession，没有就直接提示去授权。
     *
     * <p>每次调用都会领一个新的请求序号；只有序号仍然有效的那次回调才允许改界面，
     * 所以无论回调被丢弃、被清掉还是被打断，界面状态都不会卡在「读取中」。</p>
     */
    /** One capability predicate for both entry gating and asynchronous status rendering. */
    private boolean hasMediaAccess() {
        return MediaMonitor.isNotificationAccessGranted(this)
                || checkCallingOrSelfPermission("android.permission.MEDIA_CONTENT_CONTROL")
                   == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    private void refresh() {
        if (!mResumed || isFinishing() || isDestroyed()) return;
        final boolean granted = hasMediaAccess();
        updatePermissionView(granted);

        if (!granted) {
            // 没授权：不用起线程，直接显示引导文案（顺手作废在途请求 + 复位按钮）
            stopObserving();
            resetRefreshState();
            showEmpty("未获得通知使用权\n\n"
                    + "点下方「去授权通知使用权」，在系统列表里找到「Aion Assistant」并打开开关，"
                    + "然后返回本页即可。");
            return;
        }

        // 已有一次读取在途：不重复起线程（此时按钮本来就是禁用的，这里只是兜底）
        if (mPendingSeq != NO_REQUEST) {
            return;
        }

        // 已授权但服务还没连上（刚授权完的瞬间很常见）→ 请系统重新绑定一次
        if (!MediaMonitorService.isConnected()) {
            MediaMonitorService.requestRebind(this);
        }

        if (mObserver == null) {
            MediaSessionManager manager = null;
            try {
                manager = (MediaSessionManager) getSystemService(Context.MEDIA_SESSION_SERVICE);
            } catch (RuntimeException error) {
                Log.w(TAG, "无法取得媒体会话管理器", error);
            }
            mObserver = new SessionObserver(manager);
            mObserver.start();
        }
        final SessionObserver observer = mObserver;

        // 领序号 + 进入「读取中」状态
        final int seq = ++mRequestSeq;
        mPendingSeq = seq;
        setRefreshBusy(true);

        // 起后台线程读：getActiveSessions 是跨进程调用，别放在主线程
        final Context appContext = getApplicationContext();
        new Thread(new Runnable() {
            @Override
            public void run() {
                final List<MediaController> sessions = MediaMonitor.getActiveSessions(appContext);
                // 先订阅，再读元数据；会话不变时不重复注册。
                observer.reconcile(sessions);
                final MediaMonitor.PlaybackResult result = MediaMonitor.readSessions(sessions);
                mHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        // 序号对不上 = 这次结果已经过期（页面切走时复位过 / 又发起了新请求）
                        // → 直接丢弃，并且不要去动按钮状态（那个状态已经归新请求或复位逻辑管了）
                        if (seq != mPendingSeq) {
                            return;
                        }
                        mPendingSeq = NO_REQUEST;
                        if (isFinishing() || isDestroyed()) {
                            // 界面正在销毁：不再碰 View（下次 onResume 会自己复位按钮）
                            return;
                        }
                        setRefreshBusy(false);
                        // 读取完成不代表此刻仍有权限；降权后不得呈现旧成功结果。
                        if (!hasMediaAccess()) {
                            refresh();
                            return;
                        }
                        updatePermissionView(true);
                        if (mRefreshAgain) {
                            mRefreshAgain = false;
                            refresh();
                            return;
                        }
                        showResult(result);
                    }
                });
            }
        }, "media-monitor-refresh").start();
    }

    /**
     * 把刷新按钮切成「读取中」/「可点」两种状态。
     *
     * @param busy true = 读取中（按钮禁用、文案「读取中…」）；false = 可点、文案「刷新」
     */
    private void setRefreshBusy(boolean busy) {
        mBtnRefresh.setEnabled(!busy);
        mBtnRefresh.setText(busy ? "读取中…" : "刷新");
    }

    /**
     * 复位读取状态：作废所有在途请求（{@code mPendingSeq} 归位，旧回调回来后序号对不上会被丢弃），
     * 并把刷新按钮恢复成可点的「刷新」。
     *
     * <p>在 {@link #onResume()} 开头和「未授权」分支里调用，保证按钮不会因为回调被丢掉而卡死。</p>
     */
    private void resetRefreshState() {
        mRefreshAgain = false;
        mPendingSeq = NO_REQUEST;
        setRefreshBusy(false);
    }

    /**
     * 按读取结果的状态分别给出界面反馈（四种状态文案各不相同）。
     *
     * @param result 读取结果，非 null
     */
    private void showResult(MediaMonitor.PlaybackResult result) {
        switch (result.getState()) {
            case MediaMonitor.PlaybackResult.STATE_OK:
                showInfo(result.getInfo());
                break;

            case MediaMonitor.PlaybackResult.STATE_NO_SESSION:
                // 读到了（有权限），但确实没有任何 App 在提供媒体会话
                showEmpty("暂无播放\n\n"
                        + "尚未收到播放信息。\n"
                        + "请先播放音乐，再点「刷新」。");
                break;

            case MediaMonitor.PlaybackResult.STATE_NO_METADATA:
                // 有会话，但对方没填歌曲信息（常见于非播放器的会话）
                StringBuilder message = new StringBuilder();
                message.append("检测到 ").append(result.getSessionCount())
                        .append(" 个媒体会话，系统未返回歌名、歌手或专辑");
                if (!result.getSources().isEmpty()) {
                    message.append("\n\n来源：");
                    for (int i = 0; i < result.getSources().size(); i++) {
                        if (i > 0) {
                            message.append("；");
                        }
                        message.append(result.getSources().get(i));
                    }
                }
                message.append("\n\n以上是各媒体会话自报的来源与会话状态，可能与车机实际出声不一致；"
                        + "CarPlay、蓝牙等外部音源通常不提供曲目信息，请以车载播放器显示为准。");
                showEmpty(message.toString());
                break;

            case MediaMonitor.PlaybackResult.STATE_UNAVAILABLE:
            default:
                // 无权限 / 被系统拒绝 / 读取异常 —— 和「没有会话」是两码事，文案分开
                showEmpty("系统拒绝读取播放信息。\n"
                        + "通知使用权可能尚未生效。"
                        + "请确认已开启「通知使用权」，返回本页重试。");
                break;
        }
    }

    /**
     * 显示媒体信息卡片（隐藏空状态）。
     *
     * @param info 读到的媒体信息，非 null
     */
    private void showInfo(MediaInfo info) {
        mLlMediaCard.setVisibility(View.VISIBLE);
        mTvEmpty.setVisibility(View.GONE);

        mTvSongTitle.setText(TextUtils.isEmpty(info.getTitle()) ? "未知歌曲" : info.getTitle());
        mTvSongArtist.setText(TextUtils.isEmpty(info.getArtist()) ? "未知歌手" : info.getArtist());
        mTvSongAlbum.setText(TextUtils.isEmpty(info.getAlbum()) ? "—" : info.getAlbum());
        mTvPackage.setText(TextUtils.isEmpty(info.getPackageName()) ? "—" : info.getPackageName());
        mTvPlayState.setText(info.isPlaying() ? "正在播放" : "已暂停 / 已停止");
    }

    /**
     * 显示空状态文案（隐藏媒体信息卡片）。
     *
     * @param text 要显示的提示文案
     */
    private void showEmpty(String text) {
        mLlMediaCard.setVisibility(View.GONE);
        mTvEmpty.setVisibility(View.VISIBLE);
        mTvEmpty.setText(text);
    }

    /**
     * 更新右上角的授权状态胶囊。
     *
     * @param granted 是否已获得通知使用权
     */
    private void updatePermissionView(boolean granted) {
        if (granted) {
            boolean connected = MediaMonitorService.isConnected();
            mTvPermission.setText(connected ? "已授权 · 服务已连接" : "已授权");
            mTvPermission.setTextColor(ContextCompat.getColor(this, R.color.ios_green));
        } else {
            mTvPermission.setText("未授权");
            mTvPermission.setTextColor(ContextCompat.getColor(this, R.color.ios_orange));
        }
    }

    // =====================================================================
    // 跳转系统设置
    // =====================================================================

    /**
     * 打开系统的「通知使用权」设置页。
     *
     * <p>部分车机 ROM 可能裁剪了这个页面，所以做了两级兜底：先跳通知使用权页，
     * 跳不过去就退回系统设置首页并提示用户手动找。</p>
     */
    private void openNotificationAccessSettings() {
        try {
            // Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS 是 API 22 起的公开常量，直接用
            startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
        } catch (ActivityNotFoundException e) {
            Log.w(TAG, "系统没有「通知使用权」设置页，回退到系统设置首页", e);
            try {
                startActivity(new Intent(Settings.ACTION_SETTINGS));
                Toast.makeText(this, "没找到「通知使用权」页面，已打开系统设置，请手动查找",
                        Toast.LENGTH_LONG).show();
            } catch (Exception e2) {
                Log.w(TAG, "打开系统设置也失败了", e2);
                Toast.makeText(this, "无法打开系统设置", Toast.LENGTH_LONG).show();
            }
        } catch (SecurityException e) {
            // 某些 ROM 会限制这个 Intent
            Log.w(TAG, "打开通知使用权设置页被拒", e);
            Toast.makeText(this, "系统不允许打开通知使用权设置页", Toast.LENGTH_LONG).show();
        }
    }
}
