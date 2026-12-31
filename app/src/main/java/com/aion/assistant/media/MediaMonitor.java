package com.aion.assistant.media;

import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Context;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Build;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 媒体会话读取工具（全静态，无状态）。
 *
 * <p>核心链路：</p>
 * <pre>
 * MediaSessionManager.getActiveSessions(通知监听组件) → List&lt;MediaController&gt;
 *      → controller.getMetadata()  → MediaMetadata（标题 / 歌手 / 专辑）
 *      → controller.getPlaybackState() → PlaybackState（是否正在播放）
 *      → 组装成 {@link MediaInfo}
 * </pre>
 *
 * <p><b>权限说明</b>：{@code getActiveSessions()} 要求调用方满足下面任意一条，否则抛
 * {@code SecurityException}：</p>
 * <ul>
 *   <li>持有 {@code android.permission.MEDIA_CONTENT_CONTROL}（由签名或特权身份授予，并非仅取决于 UID1000）；</li>
 *   <li>或者被用户授予了「通知使用权」，且把 {@link MediaMonitorService} 的组件名传给系统做校验。</li>
 * </ul>
 *
 * <p>所以这里做两条路：<b>先传本应用的通知监听组件</b>（用户授权后走这条，也是标准做法）；
 * 被拒就<b>回退传 null</b>（system uid / 持 MEDIA_CONTENT_CONTROL 时可用）。
 * 两条都失败（没权限 / 系统裁剪）时统一返回 {@code null}，由界面提示去授权。</p>
 *
 * <p>线程：{@link #getActiveSessions} 与 {@link #getNowPlaying} 会跨进程访问系统服务，
 * 建议在后台线程调用（{@code MediaActivity} 就是这么做的）。</p>
 */
public final class MediaMonitor {

    private static final String TAG = "MediaMonitor";

    /** Settings.Secure 里保存「已授权通知监听器列表」的键（API 27 以下用它判断授权） */
    private static final String SETTING_ENABLED_LISTENERS = "enabled_notification_listeners";

    /** 工具类，禁止实例化 */
    private MediaMonitor() {
    }

    /* ================================ 权限判断 ================================ */

    /**
     * 判断本 App 是否已获得「通知使用权」。
     *
     * <p>API 27+ 用系统 API {@code NotificationManager.isNotificationListenerAccessGranted}；
     * API 24~26 回退到读 {@code Settings.Secure.enabled_notification_listeners} 字符串。
     * 两条路都包了 try/catch，任何异常都当作「未授权」处理，不会崩。</p>
     *
     * @param context 任意 Context
     * @return true 表示已授权（可以读取 MediaSession）
     */
    public static boolean isNotificationAccessGranted(Context context) {
        if (context == null) {
            return false;
        }
        Context app = context.getApplicationContext();
        if (app == null) {
            app = context;
        }

        // ---- 路线 1：API 27+ 的官方 API ----
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            try {
                NotificationManager nm =
                        (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) {
                    return nm.isNotificationListenerAccessGranted(
                            MediaMonitorService.getListenerComponent(app));
                }
            } catch (Throwable t) {
                Log.w(TAG, "isNotificationListenerAccessGranted 调用失败，回退 Settings 判断", t);
            }
        }

        // ---- 路线 2：读 Settings.Secure（API 24~26，或上面那条路异常时）----
        return isListenerEnabledInSettings(app);
    }

    /**
     * 读 {@code Settings.Secure.enabled_notification_listeners} 判断本服务是否在已授权列表里。
     *
     * <p>系统存的格式是用 ':' 分隔的组件名，例如
     * {@code com.aion.assistant/com.aion.assistant.media.MediaMonitorService:com.other/.Svc}，
     * 既可能是全类名也可能是缩写（包名 + .类名），所以用 {@link ComponentName#unflattenFromString}
     * 解析后再 equals 比较，别直接做字符串 contains（容易被相似包名骗过）。</p>
     */
    private static boolean isListenerEnabledInSettings(Context context) {
        try {
            String flat = Settings.Secure.getString(
                    context.getContentResolver(), SETTING_ENABLED_LISTENERS);
            if (TextUtils.isEmpty(flat)) {
                return false;
            }
            ComponentName target = MediaMonitorService.getListenerComponent(context);
            String[] items = flat.split(":");
            for (int i = 0; i < items.length; i++) {
                ComponentName cn = ComponentName.unflattenFromString(items[i]);
                if (cn != null && cn.equals(target)) {
                    return true;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "读取 enabled_notification_listeners 失败", t);
        }
        return false;
    }

    /* ================================ 读取会话 ================================ */

    /**
     * 取当前所有活动的媒体会话（{@code MediaSessionManager.getActiveSessions}）。
     *
     * @param context 任意 Context
     * @return 会话列表；<b>无权限 / 系统不支持时返回 null</b>（注意区分「返回 null = 没权限」与
     *         「返回空列表 = 有权限但当前没有 App 在放」）
     */
    public static List<MediaController> getActiveSessions(Context context) {
        if (context == null) {
            return null;
        }
        Context app = context.getApplicationContext();
        if (app == null) {
            app = context;
        }

        final MediaSessionManager manager;
        try {
            manager = (MediaSessionManager) app.getSystemService(Context.MEDIA_SESSION_SERVICE);
        } catch (Throwable t) {
            Log.w(TAG, "取 MediaSessionManager 失败", t);
            return null;
        }
        if (manager == null) {
            return null;
        }

        // ---- 首选：传本应用的通知监听组件名（用户授权通知使用权后，系统按这个组件校验）----
        try {
            List<MediaController> sessions =
                    manager.getActiveSessions(MediaMonitorService.getListenerComponent(app));
            if (sessions != null) {
                return sessions;
            }
        } catch (SecurityException e) {
            Log.w(TAG, "以通知监听组件读取会话被拒（多半是没给通知使用权）", e);
        } catch (Throwable t) {
            Log.w(TAG, "getActiveSessions(listener) 调用异常", t);
        }

        // ---- 回退：传 null（system uid / 持有 MEDIA_CONTENT_CONTROL 时可用）----
        try {
            return manager.getActiveSessions(null);
        } catch (Throwable t) {
            Log.w(TAG, "getActiveSessions(null) 调用失败", t);
        }
        return null;
    }

    /**
     * 取「当前正在播放」的那一条媒体信息（{@link #readNowPlaying(Context)} 的简化版）。
     *
     * <p><b>注意</b>：本方法只返回 {@code MediaInfo}，调用方没法区分「无权限/读取失败」和
     * 「当前没有会话 / 有会话但没元数据」。界面需要给出不同提示时请用
     * {@link #readNowPlaying(Context)}，它会把这几种情况分开告诉你。</p>
     *
     * @param context 任意 Context
     * @return 媒体信息；无权限 / 没有可用会话 / 会话没有元数据时都返回 null
     */
    public static MediaInfo getNowPlaying(Context context) {
        return readNowPlaying(context).getInfo();
    }

    /**
     * 读取当前播放信息，并把「读取失败（无权限 / 异常）」「没有会话」「有会话但没元数据」区分开。
     *
     * <p>返回值永远非 null，调用方看 {@link PlaybackResult#getState()} 分支处理：</p>
     * <ul>
     *   <li>{@link PlaybackResult#STATE_UNAVAILABLE}：{@link #getActiveSessions} 两条路全失败
     *       （没给通知使用权 / 被系统拒绝 / 系统异常）；</li>
     *   <li>{@link PlaybackResult#STATE_NO_SESSION}：读取成功，但当前没有任何活动媒体会话；</li>
     *   <li>{@link PlaybackResult#STATE_NO_METADATA}：有会话，但一条元数据都读不到；</li>
     *   <li>{@link PlaybackResult#STATE_OK}：读到了，{@link PlaybackResult#getInfo()} 非 null。</li>
     * </ul>
     *
     * <p>挑选策略：遍历所有活动会话，<b>优先返回 playbackState == STATE_PLAYING 的</b>；
     * 都不在播放就返回第一条能读到元数据的会话（这样暂停时界面也能显示上一首的歌名）。</p>
     *
     * @param context 任意 Context
     * @return 读取结果，永不为 null
     */
    public static PlaybackResult readNowPlaying(Context context) {
        return readSessions(getActiveSessions(context));
    }

    /** 从一次已取得的活动会话列表读取元数据；不再重复枚举系统会话。 */
    public static PlaybackResult readSessions(List<MediaController> sessions) {
        if (sessions == null) {
            // null 专指「读取失败 / 无权限」，必须和「空列表 = 有权限但没人放」严格区分开
            return PlaybackResult.unavailable();
        }
        if (sessions.isEmpty()) {
            return PlaybackResult.noSession();
        }

        MediaInfo fallback = null;
        boolean[] readFailed = new boolean[1];
        List<String> sources = new ArrayList<String>();
        for (int i = 0; i < sessions.size(); i++) {
            SessionSnapshot snapshot = readSession(sessions.get(i), readFailed);
            sources.add(snapshot.source);
            MediaInfo info = snapshot.info;
            if (info == null) {
                continue;
            }
            if (info.isPlaying()) {
                // 正在播放的直接返回，不用再看后面的
                return PlaybackResult.ok(info, sessions.size());
            }
            if (fallback == null) {
                fallback = info;
            }
        }
        if (fallback != null) {
            return PlaybackResult.ok(fallback, sessions.size());
        }
        // 没有可用结果时，读取异常不能冒充播放器没有提供元数据。
        if (readFailed[0]) {
            return PlaybackResult.unavailable();
        }
        return PlaybackResult.noMetadata(sessions.size(), sources);
    }

    /** 单个媒体会话的一次性快照：来源说明和元数据共用同一次读取，避免状态前后不一致。 */
    private static final class SessionSnapshot {
        final MediaInfo info;
        final String source;

        SessionSnapshot(MediaInfo info, String source) {
            this.info = info;
            this.source = source;
        }
    }

    /**
     * 读取单个会话：包名、会话状态、元数据各只取一次。
     * 来源说明只陈述「会话自报状态」，不把它当成车机实际出声状态。
     */
    private static SessionSnapshot readSession(MediaController controller, boolean[] readFailed) {
        if (controller == null) {
            return new SessionSnapshot(null, "未知来源（会话状态：未知）");
        }

        String pkg = "未知来源";
        String packageName = "";
        try {
            String p = controller.getPackageName();
            if (!TextUtils.isEmpty(p)) {
                pkg = p;
                packageName = p;
            }
        } catch (Throwable t) {
            Log.w(TAG, "getPackageName 失败", t);
        }

        PlaybackState playbackState = null;
        try {
            playbackState = controller.getPlaybackState();
        } catch (Throwable t) {
            Log.w(TAG, "getPlaybackState 失败", t);
        }

        MediaMetadata metadata = null;
        try {
            metadata = controller.getMetadata();
        } catch (Throwable t) {
            if (readFailed != null) {
                readFailed[0] = true;
            }
            Log.w(TAG, "getMetadata 失败", t);
        }

        MediaInfo info = metadata == null
                ? null
                : infoFromMetadata(metadata, playbackState, packageName, readFailed);
        return new SessionSnapshot(info, pkg + "（会话状态：" + stateLabel(playbackState) + "）");
    }

    /** 会话状态只做客观映射；未知状态不输出裸数字，也不推断实际播放情况。 */
    private static String stateLabel(PlaybackState ps) {
        if (ps == null) {
            return "状态未知";
        }
        switch (ps.getState()) {
            case PlaybackState.STATE_PLAYING: return "播放中";
            case PlaybackState.STATE_PAUSED: return "暂停";
            case PlaybackState.STATE_STOPPED: return "停止";
            case PlaybackState.STATE_BUFFERING: return "缓冲中";
            case PlaybackState.STATE_NONE: return "空闲";
            case PlaybackState.STATE_FAST_FORWARDING: return "快进中";
            case PlaybackState.STATE_REWINDING: return "快退中";
            case PlaybackState.STATE_ERROR: return "出错";
            case PlaybackState.STATE_CONNECTING: return "连接中";
            case PlaybackState.STATE_SKIPPING_TO_PREVIOUS: return "跳到上一首";
            case PlaybackState.STATE_SKIPPING_TO_NEXT: return "跳到下一首";
            case PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM: return "跳到队列项";
            default: return "其他状态";
        }
    }

    /**
     * {@link #readNowPlaying(Context)} 的读取结果 —— 专门用来区分「读取失败」和「没有会话」。
     *
     * <p>不可变对象：后台线程创建、主线程读取都安全。</p>
     */
    public static final class PlaybackResult {

        /** 读取失败：无权限（没给通知使用权）/ 被系统拒绝 / 系统异常 —— {@link #getActiveSessions} 返回 null */
        public static final int STATE_UNAVAILABLE = 0;
        /** 读取成功，但当前没有任何活动的媒体会话（没有 App 提供播放会话） */
        public static final int STATE_NO_SESSION = 1;
        /** 有媒体会话，但都读不到元数据（会话没填 MediaMetadata，通常是非播放器的会话） */
        public static final int STATE_NO_METADATA = 2;
        /** 成功拿到媒体信息 */
        public static final int STATE_OK = 3;

        private final int state;
        private final MediaInfo info;
        private final int sessionCount;
        private final List<String> sources;

        private PlaybackResult(int state, MediaInfo info, int sessionCount, List<String> sources) {
            this.state = state;
            this.info = info;
            this.sessionCount = sessionCount;
            this.sources = sources == null
                    ? Collections.<String>emptyList()
                    : Collections.unmodifiableList(new ArrayList<String>(sources));
        }

        static PlaybackResult unavailable() {
            return new PlaybackResult(STATE_UNAVAILABLE, null, 0, null);
        }

        static PlaybackResult noSession() {
            return new PlaybackResult(STATE_NO_SESSION, null, 0, null);
        }

        static PlaybackResult noMetadata(int sessionCount, List<String> sources) {
            return new PlaybackResult(STATE_NO_METADATA, null, sessionCount, sources);
        }

        static PlaybackResult ok(MediaInfo info, int sessionCount) {
            return new PlaybackResult(STATE_OK, info, sessionCount, null);
        }

        /** @return 上面四个 {@code STATE_*} 之一 */
        public int getState() {
            return state;
        }

        /** @return 仅 {@link #STATE_OK} 时非 null，其余情况一律 null */
        public MediaInfo getInfo() {
            return info;
        }

        /** @return 本次读到的活动媒体会话数量（{@link #STATE_UNAVAILABLE} 时为 0） */
        public int getSessionCount() {
            return sessionCount;
        }

        /** @return STATE_NO_METADATA 时各会话的「包名（会话状态：…）」说明，其余情况为空列表 */
        public List<String> getSources() {
            return sources;
        }

        /** @return true 表示读到了媒体信息（等价于 state == STATE_OK） */
        public boolean isOk() {
            return state == STATE_OK;
        }

        @Override
        public String toString() {
            return "PlaybackResult{state=" + state + ", sessionCount=" + sessionCount
                    + ", info=" + info + '}';
        }
    }

    /**
     * 把单个 {@link MediaController} 读成 {@link MediaInfo}。
     *
     * <p>元数据为 null（会话还没准备好，或者根本不是播放器）时返回 null；
     * 元数据存在但某个字段缺失时，用 {@code MediaDescription} 和 DISPLAY_TITLE / ALBUM_ARTIST 兜底。</p>
     *
     * @param controller 媒体控制器，可为 null
     * @return 媒体信息，读不到返回 null
     */
    public static MediaInfo readController(MediaController controller) {
        return readController(controller, null);
    }

    private static MediaInfo readController(MediaController controller, boolean[] readFailed) {
        if (controller == null) {
            return null;
        }

        MediaMetadata metadata = null;
        try {
            metadata = controller.getMetadata();
        } catch (Throwable t) {
            if (readFailed != null) {
                readFailed[0] = true;
            }
            Log.w(TAG, "getMetadata 失败", t);
        }
        if (metadata == null) {
            // 没有元数据的会话对「音乐桥接」没用，直接跳过（避免显示成「未知歌曲」的噪音）
            return null;
        }

        PlaybackState playbackState = null;
        try {
            playbackState = controller.getPlaybackState();
        } catch (Throwable t) {
            Log.w(TAG, "getPlaybackState 失败", t);
        }

        String packageName = "";
        try {
            packageName = controller.getPackageName();
        } catch (Throwable t) {
            Log.w(TAG, "getPackageName 失败", t);
        }

        return infoFromMetadata(metadata, playbackState, packageName, readFailed);
    }

    /**
     * 从已读取的元数据和会话状态构造 MediaInfo；空对象返回 null，不遮蔽后续会话。
     */
    private static MediaInfo infoFromMetadata(MediaMetadata metadata, PlaybackState playbackState,
            String packageName, boolean[] readFailed) {
        String title = text(metadata, readFailed, MediaMetadata.METADATA_KEY_TITLE);
        String artist = text(metadata, readFailed, MediaMetadata.METADATA_KEY_ARTIST);
        String album = text(metadata, readFailed, MediaMetadata.METADATA_KEY_ALBUM);

        // getDescription() 在缺 DISPLAY_TITLE 时会把歌手或专辑提升为标题。
        // 分别取明确的展示字段，保留「无标题」与「有歌手」的区别。
        if (title.isEmpty()) {
            title = text(metadata, readFailed, MediaMetadata.METADATA_KEY_DISPLAY_TITLE);
        }
        if (artist.isEmpty()) {
            artist = text(metadata, readFailed, MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE);
        }
        if (artist.isEmpty()) {
            artist = text(metadata, readFailed, MediaMetadata.METADATA_KEY_ALBUM_ARTIST);
        }
        if (album.isEmpty()) {
            album = text(metadata, readFailed, MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION);
        }

        // 空对象同样不是歌曲；不能让其遮蔽后面真正播放的会话。
        if (title.isEmpty() && artist.isEmpty() && album.isEmpty()) {
            return null;
        }

        boolean playing = playbackState != null
                && playbackState.getState() == PlaybackState.STATE_PLAYING;
        return new MediaInfo(title, artist, album, packageName, playing);
    }

    /* ================================ 内部小工具 ================================ */

    /**
     * 从 MediaMetadata 里取一个文本字段（{@code getText} 是 API 21+ 的非废弃接口）。
     *
     * @return 取不到返回空串，绝不返回 null
     */
    private static String text(MediaMetadata metadata, boolean[] readFailed, String key) {
        if (metadata == null) {
            return "";
        }
        try {
            return charSeq(metadata.getText(key));
        } catch (Throwable t) {
            if (readFailed != null) {
                readFailed[0] = true;
            }
            return "";
        }
    }

    /** CharSequence → 去空白的字符串；null 变空串。 */
    private static String charSeq(CharSequence value) {
        return value == null ? "" : value.toString().trim();
    }
}
