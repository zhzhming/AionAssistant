package com.aion.assistant.media;

import android.content.ComponentName;
import android.content.Context;
import android.service.notification.NotificationListenerService;
import android.util.Log;

/**
 * 通知监听服务（{@link NotificationListenerService}）—— 本模块的「钥匙」。
 *
 * <p>它本身不做任何通知处理（空实现），存在的意义有两个：</p>
 * <ol>
 *   <li><b>拿「通知使用权」</b>：用户在 系统设置 → 通知使用权 里给本 App 打开开关后，
 *       系统才会把 {@code MediaSessionManager.getActiveSessions()} 的读取权交给本 App；</li>
 *   <li><b>作为 activeSessions 的 listener 组件</b>：{@code MediaSessionManager.getActiveSessions(ComponentName)}
 *       需要传一个「已被授权的通知监听服务组件名」，这里就是 {@link #getListenerComponent(Context)}。</li>
 * </ol>
 *
 * <p>注意：本类不持有任何上下文/静态 Context，只维护一个「是否已连上系统」的静态标记，
 * 不会造成内存泄漏。系统在授权后会自动绑定本服务（进程被杀后也会重新拉起）。</p>
 *
 * <p>清单里必须这样声明（由总监统一加到 AndroidManifest.xml）：</p>
 * <pre>
 * &lt;service android:name=".media.MediaMonitorService"
 *          android:exported="false"
 *          android:permission="android.permission.BIND_NOTIFICATION_LISTENER_SERVICE"&gt;
 *     &lt;intent-filter&gt;
 *         &lt;action android:name="android.service.notification.NotificationListenerService" /&gt;
 *     &lt;/intent-filter&gt;
 * &lt;/service&gt;
 * </pre>
 */
public class MediaMonitorService extends NotificationListenerService {

    private static final String TAG = "MediaMonitorService";

    /** 是否已成功连上系统通知服务（onListenerConnected 置 true，onListenerDisconnected 置 false） */
    private static volatile boolean sConnected = false;

    /* ================================ 静态工具 ================================ */

    /**
     * 取本服务的组件名（包名 + 类全名）。
     *
     * <p>注意方法名不能叫 {@code getComponentName}，否则会和 {@code Service#getComponentName()} 混淆。</p>
     *
     * @param context 任意 Context（内部只用 getPackageName，不会持有引用）
     * @return 通知监听服务的 ComponentName
     */
    public static ComponentName getListenerComponent(Context context) {
        return new ComponentName(context.getPackageName(), MediaMonitorService.class.getName());
    }

    /**
     * @return true 表示本服务当前已连上系统（一般等价于「已授权且服务活着」）
     */
    public static boolean isConnected() {
        return sConnected;
    }

    /**
     * 请求系统重新绑定本监听服务。
     *
     * <p>使用场景：用户在系统设置里刚打开「通知使用权」开关，系统有时不会立刻绑定，
     * 调一下这个可以让服务尽快连上（未授权时调用无副作用）。</p>
     *
     * @param context 任意 Context
     */
    public static void requestRebind(Context context) {
        if (context == null) {
            return;
        }
        try {
            // API 24+ 的静态方法：让 NotificationManagerService 重新 bind 这个监听组件
            NotificationListenerService.requestRebind(getListenerComponent(context));
        } catch (Throwable t) {
            // 未授权 / ROM 裁剪过该方法时可能抛异常，不影响主流程
            Log.w(TAG, "requestRebind 失败（未授权时可忽略）", t);
        }
    }

    /* ================================ 生命周期 ================================ */

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        sConnected = true;
        Log.i(TAG, "通知监听已连接，可以读取 MediaSession 了");
    }

    @Override
    public void onListenerDisconnected() {
        sConnected = false;
        Log.i(TAG, "通知监听已断开");
        super.onListenerDisconnected();
    }

    /*
     * 说明：onNotificationPosted / onNotificationRemoved 故意不重写。
     * 父类里这两个回调本来就是空实现，本服务只需要「通知使用权」+ 作为 listener 组件，
     * 不做任何通知内容处理（既省电也不碰用户隐私）。
     * 后续做音乐桥接时，如果要从通知里补字段（比如某些 App 的 MediaStyle 通知），
     * 再在这里重写 onNotificationPosted 即可。
     */
}
