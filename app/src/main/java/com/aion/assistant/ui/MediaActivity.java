package com.aion.assistant.ui;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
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

/**
 * 「媒体监听」界面 —— 看一眼车机现在在放什么歌。
 *
 * <p>界面元素：</p>
 * <ul>
 *   <li>顶部：返回按钮 + 标题「媒体监听」+ 右上角授权状态胶囊；</li>
 *   <li>中间：读到媒体信息就显示卡片（歌曲名 / 歌手 / 专辑 / 来源包名 / 播放状态），
 *       读不到就显示空状态文案（「暂无播放」或「未获得通知使用权」）；</li>
 *   <li>底部：「刷新」按钮（重新读一次）+「去授权通知使用权」按钮（跳系统设置页）。</li>
 * </ul>
 *
 * <p>业务逻辑全在 {@link MediaMonitor} 里，本类只负责「读 → 显示 → 响应点击」。
 * 读 MediaSession 要跨进程访问系统服务，所以放在后台线程做，读完 post 回主线程更新界面。</p>
 *
 * <p>注意：本界面不做轮询（车机上省电），只在进入页面 / 从系统设置返回（onResume）和点「刷新」时读一次。</p>
 */
public class MediaActivity extends AppCompatActivity {

    private static final String TAG = "MediaActivity";

    /**
     * 「通知使用权」系统设置页的 Action。
     * 这个常量在 {@code android.provider.Settings} 里没有公开字段（是隐藏常量），所以直接写字符串。
     */
    private static final String ACTION_NOTIFICATION_LISTENER_SETTINGS =
            "android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS";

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

    /** 是否正在读取中（防止连点「刷新」重复起线程） */
    private boolean mRefreshing = false;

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
        // 每次回到界面都重读一次：用户可能刚从系统设置里授权完返回
        refresh();
    }

    @Override
    protected void onDestroy() {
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
     */
    private void refresh() {
        if (mRefreshing) {
            return;
        }

        final boolean granted = MediaMonitor.isNotificationAccessGranted(this);
        updatePermissionView(granted);

        if (!granted) {
            // 没授权：不用起线程，直接显示引导文案
            showEmpty("未获得通知使用权\n\n"
                    + "点下方「去授权通知使用权」，在系统列表里找到「Aion Assistant」并打开开关，"
                    + "然后返回本页即可。");
            return;
        }

        // 已授权但服务还没连上（刚授权完的瞬间很常见）→ 请系统重新绑定一次
        if (!MediaMonitorService.isConnected()) {
            MediaMonitorService.requestRebind(this);
        }

        // 起后台线程读：getActiveSessions 是跨进程调用，别放在主线程
        mRefreshing = true;
        mBtnRefresh.setEnabled(false);
        mBtnRefresh.setText("读取中…");

        final Context appContext = getApplicationContext();
        new Thread(new Runnable() {
            @Override
            public void run() {
                final MediaInfo info = MediaMonitor.getNowPlaying(appContext);
                mHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) {
                            return;
                        }
                        mRefreshing = false;
                        mBtnRefresh.setEnabled(true);
                        mBtnRefresh.setText("刷新");
                        // 授权状态可能在读取过程中被用户改掉，顺手再刷一次胶囊
                        updatePermissionView(MediaMonitor.isNotificationAccessGranted(MediaActivity.this));
                        if (info == null) {
                            showEmpty("暂无播放\n\n"
                                    + "打开任意音乐 App 播放一首歌，再回来点「刷新」。\n"
                                    + "（已授权但读不到：可能是该 App 没有提供 MediaSession 元数据）");
                        } else {
                            showInfo(info);
                        }
                    }
                });
            }
        }, "media-monitor-refresh").start();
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
            // 直接按字符串 Action 起 Intent（该 Action 没有公开常量）
            startActivity(new Intent(ACTION_NOTIFICATION_LISTENER_SETTINGS));
        } catch (ActivityNotFoundException e) {
            Log.w(TAG, "系统没有「通知使用权」设置页，回退到系统设置首页", e);
            try {
                startActivity(new Intent(android.provider.Settings.ACTION_SETTINGS));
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
