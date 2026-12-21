package com.aion.assistant.media;

/**
 * 「当前播放」媒体信息（只读数据模型）。
 *
 * <p>数据来源：{@link MediaMonitor#getNowPlaying(android.content.Context)} 读取到的
 * {@code MediaSession} 元数据（{@code MediaMetadata}）+ 播放状态（{@code PlaybackState}）。</p>
 *
 * <p>字段对应关系：</p>
 * <ul>
 *   <li>{@code title}      ← {@code MediaMetadata.METADATA_KEY_TITLE}（缺失时退到 DISPLAY_TITLE / MediaDescription）</li>
 *   <li>{@code artist}     ← {@code MediaMetadata.METADATA_KEY_ARTIST}（缺失时退到 ALBUM_ARTIST / MediaDescription）</li>
 *   <li>{@code album}      ← {@code MediaMetadata.METADATA_KEY_ALBUM}（缺失时退到 MediaDescription）</li>
 *   <li>{@code packageName}← {@code MediaController.getPackageName()}，即「哪个 App 在放」</li>
 *   <li>{@code playing}    ← {@code PlaybackState.getState() == STATE_PLAYING}</li>
 * </ul>
 *
 * <p>约定：字符串字段永不为 {@code null}（缺失统一为空串 ""），由界面决定怎么显示占位文案。
 * 本类不可变，构造后线程安全，可以安全地在后台线程创建、主线程读取。</p>
 */
public class MediaInfo {

    /** 歌曲名 */
    private final String title;
    /** 歌手 / 演唱者 */
    private final String artist;
    /** 专辑名 */
    private final String album;
    /** 正在播放的 App 包名（如 com.tencent.qqmusic） */
    private final String packageName;
    /** 是否正在播放（PlaybackState.STATE_PLAYING） */
    private final boolean playing;

    /**
     * 构造一条媒体信息。
     *
     * @param title       歌曲名，null 会被归一化成空串
     * @param artist      歌手，null 会被归一化成空串
     * @param album       专辑，null 会被归一化成空串
     * @param packageName 播放来源包名，null 会被归一化成空串
     * @param playing     是否正在播放
     */
    public MediaInfo(String title, String artist, String album, String packageName, boolean playing) {
        this.title = normalize(title);
        this.artist = normalize(artist);
        this.album = normalize(album);
        this.packageName = normalize(packageName);
        this.playing = playing;
    }

    /** 空值归一化 + 去掉首尾空白（有些 App 会塞进 "\n" 之类的脏数据）。 */
    private static String normalize(String value) {
        return value == null ? "" : value.trim();
    }

    /** @return 歌曲名，可能为空串（表示 App 没给标题） */
    public String getTitle() {
        return title;
    }

    /** @return 歌手，可能为空串 */
    public String getArtist() {
        return artist;
    }

    /** @return 专辑，可能为空串 */
    public String getAlbum() {
        return album;
    }

    /** @return 播放来源 App 的包名，可能为空串 */
    public String getPackageName() {
        return packageName;
    }

    /** @return 是否正在播放（暂停 / 停止 / 缓冲都返回 false） */
    public boolean isPlaying() {
        return playing;
    }

    /**
     * 标题 / 歌手 / 专辑 全为空时认为「没有可用的展示信息」。
     *
     * @return true 表示这条信息没有任何可展示的文字
     */
    public boolean isEmpty() {
        return title.isEmpty() && artist.isEmpty() && album.isEmpty();
    }

    @Override
    public String toString() {
        return "MediaInfo{title='" + title + "', artist='" + artist + "', album='" + album
                + "', packageName='" + packageName + "', playing=" + playing + '}';
    }
}
