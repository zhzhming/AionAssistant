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
 * <p>监听解锁后开机与升级广播（与 manifest 里的 intent-filter 一致；应用偏好位于凭据加密 CE 区，不监听 LOCKED_BOOT_COMPLETED）：</p>
 * <ul>
 *   <li>{@code android.intent.action.BOOT_COMPLETED} —— 开机完成（最常用的时机）</li>
 *   <li>{@code android.intent.action.QUICKBOOT_POWERON} / {@code com.htc.intent.action.QUICKBOOT_POWERON} —— 车机快启唤醒</li>
 *   <li>{@code android.intent.action.USER_UNLOCKED} —— 用户存储解锁</li>
 * </ul>
 *
 * <p>四条机制要点：</p>
 * <ol>
 *   <li><b>去重</b>：上述广播在同一次开机里往往几秒内先后到达，如果不去重，
 *       同一批命令会被执行 2~3 次。这里用「开机场次标识」
 *       （kernel boot_id；不可读时用系统 boot_count）原子领取并同步落盘；
 *       同一 boot 的在途或完成记录都不自动重放。</li>
 *   <li><b>不阻塞主线程</b>：{@code onReceive} 只有约 10 秒就 ANR，
 *       所以用 {@link #goAsync()} 拿 PendingResult 延长生命周期，把真正的执行放到后台线程，
 *       执行完必须 {@code finish()}，否则系统会认为广播没处理完。</li>
 *   <li><b>有时间上限</b>：{@code goAsync()} 的存活窗口大约 60 秒（超时判 ANR 直接杀进程），
 *       所以整批任务给了 {@link BootTaskExecutor#TOTAL_BUDGET_MS} 的总时长预算，
 *       到点就收手、剩余任务标记「跳过（超总时长）」，绝不拖到被系统杀掉。</li>
 *   <li><b>异常兜底 + 先落盘后 finish</b>：广播里抛异常会直接让进程崩溃（开机阶段崩溃尤其难看），
 *       因此整段执行逻辑包在 try/catch 里；并且日志必须在 {@code finish()} <b>之前</b>写进
 *       SharedPreferences —— finish() 之后系统随时可能回收本进程，放在后面日志很可能丢。</li>
 * </ol>
 *
 * <p>注意：本类只负责「触发」，命令怎么执行、超时怎么处理都在 {@link BootTaskExecutor}；
 * 任务数据在 {@link BootTaskStore}（SharedPreferences），Activity 与广播共用同一份数据。</p>
 */
public class BootTaskReceiver extends BroadcastReceiver {

    private static final String TAG = "BootTaskReceiver";
    private static final String ACTION_QUICKBOOT = "android.intent.action.QUICKBOOT_POWERON";
    private static final String ACTION_HTC_QUICKBOOT = "com.htc.intent.action.QUICKBOOT_POWERON";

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

        // Obtain the async lifetime before any disk IO; claiming/commit stays off main.
        final PendingResult pendingResult = goAsync();
        try {
        Thread dispatcher = new Thread(() -> {
            try {
                final TaskRunManager runs=TaskRunManager.get(appContext);
                if (!runs.awaitReady(2000) || !runs.submit("boot", () -> {
                    String runId=null, log=null;
                    boolean completed=false;
                    try {
                        List<BootTask> tasks=store.getEnabledTasks();
                        if (tasks.isEmpty()) return "没有已启用的开机任务";
                        runId=store.claimBootRun(readBootIdentity(appContext),SystemClock.elapsedRealtime());
                        if (runId==null) return "同 boot 已领取或身份/持久化 UNKNOWN；未启动命令";
                        if (!store.markBootRunStarted(runId))
                            return log="RUNNING 未能持久化，未启动命令";
                        log=BootTaskExecutor.executeTasks(tasks,action,
                                BootTaskExecutor.BOOT_TASK_TIMEOUT_MS,BootTaskExecutor.TOTAL_BUDGET_MS);
                        completed=!Thread.currentThread().isInterrupted() && !BootTaskExecutor.isShellQuarantined();
                        return log;
                    } finally {
                        if (runId!=null && !store.finishBootRun(runId,log,completed))
                            throw new IllegalStateException("最终 boot 状态未落盘；不自动重放");
                    }
                }, pendingResult::finish)) {
                    Log.i(TAG,"应用级作业忙/恢复失败/UNKNOWN，本次广播未启动命令");
                    pendingResult.finish();
                }
            } catch(Throwable failure) {
                Log.e(TAG,"分派开机作业失败",failure); pendingResult.finish();
            }
        },"boot-task-dispatch");
        dispatcher.setDaemon(true);
        dispatcher.start();
        } catch(Throwable failure) { pendingResult.finish(); Log.e(TAG,"初始化或启动分派失败",failure); }
    }

    /** Keep BOTH available sources, so fallback -> kernel recovery is not a new boot. */
    public static String readBootIdentity(Context context) {
        String kernel = null;
        try (java.io.BufferedReader reader = new java.io.BufferedReader(
                new java.io.FileReader("/proc/sys/kernel/random/boot_id"))) {
            String value = reader.readLine();
            if (value != null && value.matches("[0-9a-fA-F-]{36}")) kernel = "kernel:" + value;
        } catch (Exception unavailable) { }
        String count = null;
        try {
            if (context != null && context.getContentResolver() != null) {
                int value = android.provider.Settings.Global.getInt(context.getContentResolver(), "boot_count");
                if (value >= 0) count = "count:" + value;
            }
        } catch (Exception unavailable) { }
        if (kernel == null) return count;
        return count == null ? kernel : kernel + "|" + count;
    }

    /** Definite new boot only when at least one shared source strictly changed and none matched. */
    public static boolean isConfirmedNewBoot(String previous, String current) {
        if (previous == null || previous.isEmpty() || current == null || current.isEmpty()) return false;
        if (previous.equals(current)) return false;
        String prevKernel = extractToken(previous, "kernel:");
        String currKernel = extractToken(current, "kernel:");
        String prevCount = extractToken(previous, "count:");
        String currCount = extractToken(current, "count:");
        if (prevKernel != null && currKernel != null && prevKernel.equals(currKernel)) return false;
        if (prevCount != null && currCount != null && prevCount.equals(currCount)) return false;
        return (prevKernel != null && currKernel != null) || (prevCount != null && currCount != null);
    }

    private static String extractToken(String identity, String prefix) {
        for (String part : identity.split("\\|")) {
            if (part.startsWith(prefix) && part.length() > prefix.length()) return part;
        }
        return null;
    }

    /** 判断是不是解锁后开机类广播。 */
    private static boolean isTriggerAction(String action) {
        return Intent.ACTION_BOOT_COMPLETED.equals(action)
                || Intent.ACTION_USER_UNLOCKED.equals(action)
                || ACTION_QUICKBOOT.equals(action)
                || ACTION_HTC_QUICKBOOT.equals(action);
    }
}
