package com.aion.assistant.boottask;

import android.os.Build;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Shell 命令执行器：开机任务模块和 Shell 终端共用。
 *
 * <p>实现要点（全部是 Android Framework 原生 API，无第三方库）：</p>
 * <ol>
 *   <li><b>执行</b>：{@code Runtime.getRuntime().exec(new String[]{"/system/bin/sh","-c",cmd})}，
 *       由系统 sh 解释命令，因此管道、重定向、{@code ;}、{@code &&} 等 Shell 语法都能用；</li>
 *   <li><b>输出合并</b>：stdout 与 stderr 各起一个后台读线程，写进同一个 StringBuffer，
 *       所以错误信息不会丢，界面看到的就是终端里看到的内容；</li>
 *   <li><b>超时保护</b>：看门狗线程到点还没结束就 destroy() 掉进程，
 *       避免 {@code ping}、{@code logcat} 这类不退出命令把开机任务或界面永久挂住；</li>
 *   <li><b>总时长预算</b>：{@link #executeTasks} 除了单条超时，还给整批任务设了
 *       {@value #TOTAL_BUDGET_MS} ms 的总预算（开机广播走 goAsync()，系统给后台广播的存活窗口约 60 秒，
 *       多条卡死任务叠加起来会被判 ANR 直接杀进程）。预算用尽时当前命令被强制结束，
 *       剩余任务标记「跳过（超总时长）」并立刻返回，保证日志能落盘、finish() 能及时调用；</li>
 *   <li><b>防内存爆</b>：输出超过 {@value #MAX_OUTPUT_CHARS} 字符后丢弃后续内容，
 *       但仍然继续读管道（不读的话子进程写满管道会被阻塞）；</li>
 *   <li>本类所有 {@code exec*} / {@code executeTasks} 方法都是<b>阻塞</b>的，
 *       必须在后台线程调用，不要在主线程直接调用（代码里会打一条警告日志）。</li>
 * </ol>
 */
public final class BootTaskExecutor {

    private static final String TAG = "BootTaskExecutor";

    /** 系统 Shell 路径 */
    private static final String SHELL_PATH = "/system/bin/sh";
    /** 单次输出上限（字符数） */
    private static final int MAX_OUTPUT_CHARS = 64 * 1024;
    /** 进程正常结束后，等待读线程收尾的最长时间（毫秒），避免孤儿进程占着管道把读线程卡死 */
    private static final long DRAIN_JOIN_TIMEOUT_MS = 2000L;
    /**
     * 进程「被强杀」后等待读线程收尾的时间（毫秒）。
     * 被杀的 sh 可能留下孤儿孙进程（例如 sleep）继续占着管道，读线程要等到 EOF 才退出，
     * 若也等 2×2 秒，「超时 / 总预算」就形同虚设（实测预算 800 ms 的用例会拖到 4.8 秒）。
     * 所以被强杀的情况只给 300 ms 收尾，随后直接关流走人。
     */
    private static final long KILLED_DRAIN_JOIN_TIMEOUT_MS = 300L;
    /** 剩余预算不足这么多毫秒时，不再启动新任务（启动了也跑不完，只会再拖一个超时） */
    private static final long MIN_TASK_BUDGET_MS = 1000L;

    /** Shell 终端 / 普通调用使用的默认超时时间（毫秒） */
    public static final long DEFAULT_TIMEOUT_MS = 15_000L;
    /** 开机任务使用的单条超时时间（毫秒）：开机阶段系统很忙，给宽一点 */
    public static final long BOOT_TASK_TIMEOUT_MS = 30_000L;

    /**
     * 开机任务整批执行的「总时长预算」（毫秒）。
     *
     * <p>为什么需要它：开机任务是在 BroadcastReceiver 的 {@code goAsync()} 里跑的，
     * 系统给后台广播的存活窗口大约 60 秒（超时判 ANR 直接杀进程）。
     * 单条 30 秒的超时挡不住「多条卡死任务叠加」：3 条就可能 90 秒。
     * 因此整批再设 45 秒总预算 —— 到点就收手，剩下的任务不再启动，
     * 日志里标「跳过（超总时长）」，让执行结果能及时落盘、{@code finish()} 能及时调用。</p>
     */
    public static final long TOTAL_BUDGET_MS = 45_000L;

    /** 日志中的时间格式 */
    private static final String TIME_PATTERN = "yyyy-MM-dd HH:mm:ss";

    private BootTaskExecutor() {
        // 工具类，禁止实例化
    }

    /**
     * 一次命令执行的结果。
     * 除了输出字符串，还带上退出码、是否超时、耗时，便于界面展示与日志记录。
     */
    public static final class Result {

        /** 实际执行的命令（已 trim） */
        public final String command;
        /** stdout + stderr 合并后的输出原文 */
        public final String output;
        /** 进程退出码；超时或启动失败时为 -1 */
        public final int exitCode;
        /** 是否因超时被强制结束 */
        public final boolean timedOut;
        /** 从启动到结束的耗时（毫秒） */
        public final long durationMs;
        /** 本次执行使用的超时阈值（毫秒），仅用于展示 */
        public final long timeoutMs;

        Result(String command, String output, int exitCode, boolean timedOut,
               long durationMs, long timeoutMs) {
            this.command = command == null ? "" : command;
            this.output = output == null ? "" : output;
            this.exitCode = exitCode;
            this.timedOut = timedOut;
            this.durationMs = durationMs;
            this.timeoutMs = timeoutMs;
        }

        /** 是否成功：没有超时且退出码为 0。 */
        public boolean isSuccess() {
            return !timedOut && exitCode == 0;
        }

        /**
         * 拼成给「Shell 终端」和「执行日志」看的文本，形如：
         * <pre>
         * $ id
         * uid=1000(system) gid=1000(system)
         * [退出码 0，耗时 12 ms]
         * </pre>
         */
        public String toDisplayText() {
            return toDisplayText(null);
        }

        /**
         * 同上，但允许替换最后一行的脚注（例如被「总时长预算」掐断时，
         * 要把「已超时 12 ms」改成「超出总时长预算」这样的说明）。
         *
         * @param footerOverride 非 null 时用它替代默认的「退出码 / 超时」脚注
         */
        public String toDisplayText(String footerOverride) {
            StringBuilder sb = new StringBuilder();
            sb.append("$ ").append(command).append('\n');
            String body = output.replace("\r\n", "\n").trim();
            if (body.isEmpty()) {
                sb.append("（无输出）\n");
            } else {
                sb.append(body).append('\n');
            }
            if (footerOverride != null) {
                sb.append(footerOverride);
            } else if (timedOut) {
                sb.append("[已超时 ").append(timeoutMs).append(" ms，进程被强制结束]");
            } else {
                sb.append("[退出码 ").append(exitCode).append("，耗时 ").append(durationMs).append(" ms]");
            }
            return sb.toString();
        }
    }

    /* ================================ 对外执行接口 ================================ */

    /**
     * 执行一条命令并返回合并后的输出（stdout + stderr），使用默认超时。
     * <b>阻塞调用，必须在后台线程使用。</b>
     *
     * @param command 要执行的 Shell 命令
     * @return 输出字符串（可能包含错误信息、超时提示），不会返回 null
     */
    public static String exec(String command) {
        return execResult(command, DEFAULT_TIMEOUT_MS).output;
    }

    /**
     * 执行一条命令并返回合并后的输出，可指定超时。
     * <b>阻塞调用，必须在后台线程使用。</b>
     *
     * @param command   要执行的 Shell 命令
     * @param timeoutMs 超时毫秒数，<=0 时退回默认值
     */
    public static String exec(String command, long timeoutMs) {
        return execResult(command, timeoutMs).output;
    }

    /**
     * 执行一条命令并返回完整结果（输出 + 退出码 + 是否超时 + 耗时），使用默认超时。
     * <b>阻塞调用，必须在后台线程使用。</b>
     */
    public static Result execResult(String command) {
        return execResult(command, DEFAULT_TIMEOUT_MS);
    }

    /**
     * 执行一条命令并返回完整结果，可指定超时。
     * <b>阻塞调用，必须在后台线程使用。</b>
     *
     * <p>流程：</p>
     * <pre>
     * Runtime.exec(["/system/bin/sh","-c",cmd])
     *   ├─ 读线程 A：stdout → 合并缓冲区
     *   ├─ 读线程 B：stderr → 合并缓冲区
     *   ├─ 看门狗线程：超时未结束 → destroy()
     *   └─ 当前线程：waitFor() 等进程结束 → 收尾 → 组装 Result
     * </pre>
     */
    public static Result execResult(String command, long timeoutMs) {
        long start = SystemClock.elapsedRealtime();
        if (Looper.myLooper() == Looper.getMainLooper()) {
            // 只警告不抛异常：万一被误用也不至于让 App 直接崩溃
            Log.w(TAG, "execResult 在主线程被调用，执行期间会阻塞 UI");
        }
        final String cmd = command == null ? "" : command.trim();
        final long timeout = timeoutMs > 0 ? timeoutMs : DEFAULT_TIMEOUT_MS;
        if (cmd.isEmpty()) {
            return new Result("", "命令为空，未执行", -1, false, 0L, timeout);
        }

        // ① 启动进程：/system/bin/sh -c <cmd>，等价于在终端里敲这条命令
        final Process process;
        try {
            process = Runtime.getRuntime().exec(new String[]{SHELL_PATH, "-c", cmd});
        } catch (IOException e) {
            long cost = SystemClock.elapsedRealtime() - start;
            Log.w(TAG, "启动 shell 失败: " + e.getMessage());
            return new Result(cmd, "启动 shell 失败：" + e.getMessage(), -1, false, cost, timeout);
        }

        // ② 两个读线程把 stdout / stderr 合并到同一个缓冲区（StringBuffer 本身线程安全）
        final StringBuffer buffer = new StringBuffer();
        final AtomicBoolean truncated = new AtomicBoolean(false);
        StreamDrainer outDrainer = new StreamDrainer("boottask-stdout", process.getInputStream(), buffer, truncated);
        StreamDrainer errDrainer = new StreamDrainer("boottask-stderr", process.getErrorStream(), buffer, truncated);
        outDrainer.start();
        errDrainer.start();

        // ③ 关闭子进程的标准输入：本执行器不支持交互输入，
        //    立刻关掉 stdin 可以让 cat / read 这类等待输入的命令马上读到 EOF，
        //    而不是傻等到超时被杀掉（sh -c 的普通命令不受影响）。
        closeQuietly(process.getOutputStream());

        // ④ 看门狗：到点还没结束就杀掉进程（destroyForcibly 需要 API 26，低版本退回 destroy）
        final AtomicBoolean finished = new AtomicBoolean(false);
        final AtomicBoolean timedOut = new AtomicBoolean(false);
        Thread watchdog = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Thread.sleep(timeout);
                } catch (InterruptedException e) {
                    return; // 命令正常结束，看门狗被唤醒退出
                }
                if (!finished.get()) {
                    timedOut.set(true);
                    Log.w(TAG, "命令执行超时（" + timeout + " ms），强制结束进程：" + cmd);
                    destroyQuietly(process);
                }
            }
        }, "boottask-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();

        // ⑤ 等进程结束；进程被看门狗 destroy 后 waitFor 会立即返回
        int exitCode;
        try {
            exitCode = process.waitFor();
        } catch (InterruptedException e) {
            // 调用线程被中断（例如界面销毁）：主动结束进程并恢复中断标志
            Thread.currentThread().interrupt();
            destroyQuietly(process);
            exitCode = -1;
        }
        finished.set(true);
        watchdog.interrupt();

        // ⑥ 收尾：等读线程把管道里剩余数据读完。
        //    正常退出等满 2 秒；被强杀（超时/超预算）只给 300 ms —— 孤儿孙进程占着管道时，
        //    等太久会让超时预算形同虚设，反正已经读到输出都进缓冲区了。
        long joinTimeout = timedOut.get() ? KILLED_DRAIN_JOIN_TIMEOUT_MS : DRAIN_JOIN_TIMEOUT_MS;
        joinQuietly(outDrainer, joinTimeout);
        joinQuietly(errDrainer, joinTimeout);
        closeQuietly(process.getInputStream());
        closeQuietly(process.getErrorStream());
        closeQuietly(process.getOutputStream());

        long duration = SystemClock.elapsedRealtime() - start;
        boolean timeoutFlag = timedOut.get();
        if (truncated.get()) {
            buffer.append("\n…（输出超过 ").append(MAX_OUTPUT_CHARS / 1024).append(" KB，后续内容已丢弃）\n");
        }
        return new Result(cmd, buffer.toString(), timeoutFlag ? -1 : exitCode, timeoutFlag, duration, timeout);
    }

    /**
     * 依次执行一组开机任务，返回可读的执行日志（含每个任务的输出与耗时统计）。
     * 使用默认单条超时 {@link #BOOT_TASK_TIMEOUT_MS} 与默认总预算 {@link #TOTAL_BUDGET_MS}。
     * <b>阻塞调用，必须在后台线程使用。</b>
     */
    public static String executeTasks(List<BootTask> tasks, String trigger, long timeoutMs) {
        return executeTasks(tasks, trigger, timeoutMs, TOTAL_BUDGET_MS);
    }

    /**
     * 依次执行一组开机任务（带总时长预算），返回可读的执行日志。
     * <b>阻塞调用，必须在后台线程使用。</b>
     *
     * <p><b>总预算行为</b>：从开始执行算起，累计耗时不得超过 {@code totalBudgetMs}：</p>
     * <ul>
     *   <li>每条命令的超时时间取 {@code min(timeoutMs, 剩余预算)}，
     *       所以最后一条命令最多只会用到预算耗尽为止；</li>
     *   <li>被预算掐断的命令，日志脚注写「超出总时长预算」，而不是普通的「已超时」；</li>
     *   <li>预算用尽（或剩余不足 {@value #MIN_TASK_BUDGET_MS} ms）后，<b>剩下的任务不再启动任何进程</b>，
     *       逐个在日志里标记「跳过（超总时长）」，方法立刻返回，
     *       让调用方（广播）能及时落盘日志并 finish() —— 不会被系统的广播 ANR 上限杀掉。</li>
     * </ul>
     *
     * @param tasks         任务列表（一般传 {@link BootTaskStore#getEnabledTasks()}）
     * @param trigger       触发来源描述，写进日志，例如 "BOOT_COMPLETED" / "手动立即执行"
     * @param timeoutMs     单条命令的超时毫秒数
     * @param totalBudgetMs 整批任务的总时长预算（毫秒）；<=0 表示不限制
     */
    public static String executeTasks(List<BootTask> tasks, String trigger,
                                      long timeoutMs, long totalBudgetMs) {
        StringBuilder log = new StringBuilder();
        if (tasks == null || tasks.isEmpty()) {
            return "没有可执行的任务\n";
        }
        final boolean hasBudget = totalBudgetMs > 0;
        final long budget = hasBudget ? totalBudgetMs : Long.MAX_VALUE;
        final long startElapsed = SystemClock.elapsedRealtime();

        long begin = System.currentTimeMillis();
        log.append("触发来源：").append(trigger == null ? "未知" : trigger).append('\n');
        log.append("开始时间：").append(formatTime(begin)).append('\n');
        log.append("任务数量：").append(tasks.size()).append('\n');
        log.append("时间预算：").append(hasBudget
                ? totalBudgetMs + " ms（单条上限 " + timeoutMs + " ms，超预算的剩余任务会被跳过）"
                : "不限").append('\n');
        log.append("--------------------------------\n");

        int success = 0;
        int failure = 0;
        int skipped = 0;          // 命令为空等原因跳过
        int skippedByBudget = 0;  // 因超出总时长预算被跳过
        boolean budgetExhausted = false;

        for (int i = 0; i < tasks.size(); i++) {
            BootTask task = tasks.get(i);
            if (task == null) {
                continue;
            }
            log.append('\n').append('[').append(i + 1).append('/').append(tasks.size()).append("] ")
                    .append(task.getName()).append('\n');

            // ---- 总预算检查：预算用尽（或剩余不足 1 秒）后不再启动任何进程，只做标记 ----
            if (budgetExhausted) {
                skippedByBudget++;
                log.append("跳过（超总时长）：总预算 ").append(budget).append(" ms 已用尽，本条未执行\n");
                continue;
            }
            long remaining = budget - (SystemClock.elapsedRealtime() - startElapsed);
            if (remaining < MIN_TASK_BUDGET_MS) {
                budgetExhausted = true;
                skippedByBudget++;
                log.append("跳过（超总时长）：总预算 ").append(budget).append(" ms 只剩 ")
                        .append(remaining > 0 ? remaining : 0).append(" ms（不足 ")
                        .append(MIN_TASK_BUDGET_MS).append(" ms），本条未执行\n");
                continue;
            }
            if (task.isCommandEmpty()) {
                log.append("（命令为空，跳过）\n");
                skipped++;
                continue;
            }

            // ---- 单条超时不能超过剩余预算 ----
            long timeoutForTask = Math.min(timeoutMs, remaining);
            // timeoutMs<=0 时 execResult 会退回默认值，此时不能用「小于 timeoutMs」判断是否被预算限制
            boolean limitedByBudget = timeoutMs > 0 && timeoutForTask < timeoutMs;
            Result result = execResult(task.getCommand(), timeoutForTask);
            if (result.timedOut && limitedByBudget) {
                // 被总预算掐断：写清楚是「超总时长」，不是命令自己的超时
                log.append(result.toDisplayText(
                        "[超出总时长预算 " + budget + " ms，命令被强制结束]")).append('\n');
                budgetExhausted = true;
                failure++;
            } else {
                log.append(result.toDisplayText()).append('\n');
                if (result.isSuccess()) {
                    success++;
                } else {
                    failure++;
                }
            }
        }

        log.append('\n').append("--------------------------------\n");
        log.append("结束时间：").append(formatTime(System.currentTimeMillis())).append('\n');
        log.append("总耗时：").append(SystemClock.elapsedRealtime() - startElapsed).append(" ms\n");
        log.append("结果：成功 ").append(success).append(" 个，失败 ").append(failure).append(" 个");
        if (skipped > 0) {
            log.append("，跳过 ").append(skipped).append(" 个");
        }
        if (skippedByBudget > 0) {
            log.append("，超总时长跳过 ").append(skippedByBudget).append(" 个");
        }
        log.append('\n');
        if (budgetExhausted) {
            log.append("提示：本次触发了总时长预算（").append(budget).append(" ms），已提前收手；")
                    .append("未执行的任务请缩短命令耗时或减少任务数量。\n");
        }
        return log.toString();
    }

    /** {@link #executeTasks(List, String, long)} 的默认超时重载。 */
    public static String executeTasks(List<BootTask> tasks, String trigger) {
        return executeTasks(tasks, trigger, BOOT_TASK_TIMEOUT_MS, TOTAL_BUDGET_MS);
    }

    /** 把时间戳格式化成本地时间文本（日志/界面展示用）。 */
    public static String formatTime(long timeMillis) {
        return new SimpleDateFormat(TIME_PATTERN, Locale.CHINA).format(new Date(timeMillis));
    }

    /* ================================ 内部工具 ================================ */

    /**
     * 读线程：把一个输入流（stdout 或 stderr）读到共享缓冲区里。
     * 两个读线程写同一个 StringBuffer → 输出天然「合并」，且顺序与进程实际写出顺序一致。
     */
    private static final class StreamDrainer extends Thread {

        private final InputStream mIn;
        private final StringBuffer mBuffer;
        private final AtomicBoolean mTruncated;

        StreamDrainer(String name, InputStream in, StringBuffer buffer, AtomicBoolean truncated) {
            super(name);
            setDaemon(true);
            mIn = in;
            mBuffer = buffer;
            mTruncated = truncated;
        }

        @Override
        public void run() {
            byte[] buf = new byte[4096];
            try {
                int count;
                while ((count = mIn.read(buf)) != -1) {
                    if (mBuffer.length() >= MAX_OUTPUT_CHARS) {
                        // 超出上限：不再追加内容，但仍然持续读，防止子进程写满管道被阻塞
                        if (mTruncated.compareAndSet(false, true)) {
                            Log.w(TAG, getName() + " 输出超过上限，后续内容丢弃");
                        }
                        continue;
                    }
                    mBuffer.append(new String(buf, 0, count, StandardCharsets.UTF_8));
                }
            } catch (IOException e) {
                // 进程被强杀或管道被关闭时会走到这里，属正常情况，直接结束读线程
            }
        }
    }

    /** 强制结束进程：API 26+ 用 destroyForcibly（SIGKILL），低版本退回 destroy。 */
    private static void destroyQuietly(Process process) {
        if (process == null) {
            return;
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                process.destroyForcibly();
            } else {
                process.destroy();
            }
        } catch (Exception e) {
            Log.w(TAG, "销毁进程失败: " + e.getMessage());
        }
    }

    /** 等待线程结束，最多等 timeoutMs；被中断时只恢复标志位不抛异常。 */
    private static void joinQuietly(Thread thread, long timeoutMs) {
        if (thread == null) {
            return;
        }
        try {
            thread.join(timeoutMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 关流，忽略异常（管道可能已经被系统关闭）。 */
    private static void closeQuietly(InputStream in) {
        if (in == null) {
            return;
        }
        try {
            in.close();
        } catch (IOException ignored) {
            // 忽略关闭异常
        }
    }

    /** 关流，忽略异常。 */
    private static void closeQuietly(OutputStream out) {
        if (out == null) {
            return;
        }
        try {
            out.close();
        } catch (IOException ignored) {
            // 忽略关闭异常
        }
    }
}
