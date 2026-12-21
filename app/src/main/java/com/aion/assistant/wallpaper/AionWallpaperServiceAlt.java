package com.aion.assistant.wallpaper;

/**
 * 主壁纸服务的空子类。
 *
 * <p>用途：当系统当前壁纸已经是 {@link AionWallpaperService} 时，再 attach 自己不会触发
 * 重新 bind（onSurfaceCreated 不回调 → 画面不刷新）。切换到这个「另一个组件名」后
 * WallpaperManagerService 会解绑旧服务并 bind 新服务，强制重绘。
 * Manifest 必须把它声明为独立的 &lt;service&gt;，权限 / intent-filter / meta-data 与主服务一致。</p>
 */
public class AionWallpaperServiceAlt extends AionWallpaperService {
    // 空子类：刻意不覆盖任何方法，行为完全继承 AionWallpaperService
}
