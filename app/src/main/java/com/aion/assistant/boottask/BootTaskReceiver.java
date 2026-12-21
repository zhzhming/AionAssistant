package com.aion.assistant.boottask;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import android.util.Log;

import java.util.List;

/**
 * 开机任务触发器：收到开机类广播后，执行「已启用」的开机任务。
 *
 * <p>监听三个广播（与 manifest 里的 intent-filter 对应）：</p>
 * <ul>
 *   <li>{@code android.intent.action.BOOT_COMPLETED} —— 开机完成（最常用的时机）</li>
 *   <li>{@code android.intent.action.LOCKED_BOOT_COMPLETED} —— 直接启动阶段完成
 *       （需要 receiver 声明 android:directBootAware="true" 才会收到）</li>
 *   <li>{@code android.intent.action.USER_UNLOCKED} —— 用户解锁</li>
 * </ul>
 *
 * <p>三条机制要点：</p>
 * <ol>
 *   <li><b>去重</b>：上述广播在同一次开机里往往几秒内先后到达，如果不去重，
 *       同一批命令会被执行 2~3 次。这里用「开机场次标识」
 *       （wall clock - elapsedRealtime，同一次开机内基本恒定）判断本次开机是否已经跑过，
 *       再加一个 10 秒的时间窗兜底。</li>
 *   <li><b>不阻塞主线程</b>：{@code onReceive} 只有约 10 秒就 ANR，
 *       所以用 {@link #goAsync()} 拿 PendingResult 延长生命周期，把真正的执行放到后台线程，
 *       执行完必须 {@code finish()}，否则系统会认为广播没处理完。</li>
 *   <li><b>异常兜底</b>：广播里抛异常会直接让进程崩溃（开机阶段崩溃尤其难看），
 *       因此整段执行逻辑包在 try/catch 里，失败信息写进「上次执行日志」供界面查看。</li>
 * </ol>
 *
 * <p>注意：本类只负责「触发」，命令怎么执行、超时怎么处理都在 {@link BootTaskExecutor}；
 * 任务数据在 {@link BootTaskStore}（SharedPreferences），Activity 与广播共用同一份数据。</p>
 */
public class BootTaskReceiver extends BroadcastReceiver {

    private static final String TAG = "BootTaskReceiver";

    /**
     * 「同一次开机」的判定容差：开机后系统时间可能被 NTP 校正几秒，
     * 所以不要求场次标识完全相等，相差 30 秒以内都算同一次开机。
     */
    private static final long BOOT_SESSION_TOLERANCE_MS = 30_000L;

    /** 兜底去重窗口：同一次开机内 10 秒内重复到达的广播只执行一次 */
    private static final long DEDUPE_WINDOW_MS = 10_000L;

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) {
            return;
        }
        final String action = intent.getAction();
        if (!isTriggerAction(action)) {
            // 不是我们关心的广播（理论上 manifest 已过滤，这里再挡一层）
            return;
        }

        final Context appContext = context.getApplicationContext();
        final BootTaskStore store = BootTaskStore.getInstance(appContext);

        // ---------- ① 去重：同一次开机只执行一轮 ----------
        long now = System.currentTimeMillis();
        long bootId = now - SystemClock.elapsedRealtime(); // 本次开机的「场次标识」
        long lastBootId = store.getLastBootId();
        boolean sameBootSession = lastBootId != Long.MIN_VALUE
                && Math.abs(bootId - lastBootId) <= BOOT_SESSION_TOLERANCE_MS;
        long lastTrigger = store.getLastTriggerTime();
        boolean tooSoon = lastTrigger > 0 && (now - lastTrigger) < DEDUPE_WINDOW_MS;
        if (sameBootSession || tooSoon) {
            Log.i(TAG, "本次开机已执行过开机任务，跳过广播：" + action);
            return;
        }

        // ---------- ② 取「已启用」的任务 ----------
        final List<BootTask> tasks = store.getEnabledTasks();
        if (tasks.isEmpty()) {
            Log.i(TAG, "没有启用的开机任务，跳过广播：" + action);
            return;
        }

        // 先把「已触发」记下来，防止广播重入 / 多个广播并发时重复执行
        store.setLastBootId(bootId);
        store.setLastTriggerTime(now);

        // ---------- ③ goAsync + 后台线程执行 ----------
        final PendingResult pendingResult = goAsync();
        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                String log;
                try {
                    Log.i(TAG, "开始执行开机任务，共 " + tasks.size() + " 个；触发广播：" + action);
                    log = BootTaskExecutor.executeTasks(
                            tasks, action, BootTaskExecutor.BOOT_TASK_TIMEOUT_MS);
                    Log.i(TAG, "开机任务执行完毕");
                } catch (Throwable t) {
                    // 兜底：任何异常都不能让广播进程崩溃
                    Log.e(TAG, "执行开机任务出错", t);
                    log = "执行开机任务出错：" + t.getClass().getSimpleName()
                            + (t.getMessage() == null ? "" : "（" + t.getMessage() + "）");
                } finally {
                    // 无论成功失败都要 finish()，否则系统会认为广播一直没处理完
                    try {
                        pendingResult.finish();
                    } catch (Exception ignored) {
                        // 忽略重复 finish 之类的异常
                    }
                }
                // 把本次执行日志存下来，界面「上次执行」可以看到
                try {
                    store.saveLastRunLog(log);
                } catch (Exception e) {
                    Log.w(TAG, "保存执行日志失败: " + e.getMessage());
                }
            }
        }, "boot-task-runner");
        worker.setDaemon(true);
        worker.start();
    }

    /** 判断是不是开机类广播。 */
    private static boolean isTriggerAction(String action) {
        return Intent.ACTION_BOOT_COMPLETED.equals(action)
                || Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(action)
                || Intent.ACTION_USER_UNLOCKED.equals(action);
    }
}
