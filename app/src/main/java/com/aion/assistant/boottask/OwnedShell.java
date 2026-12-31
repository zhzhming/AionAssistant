package com.aion.assistant.boottask;

import android.os.Looper;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/** One owned session per job; a keeper reserves the session leader until cleanup. */
final class OwnedShell {
    private static final ReentrantLock LOCK = new ReentrantLock();
    private static final int LIMIT = 65536;
    private static volatile boolean cleanupUnknown;
    static boolean isCleanupUnknown() { return cleanupUnknown; }
    static BootTaskExecutor.Result execute(String command, long requestedTimeout) {
        long start = SystemClock.elapsedRealtime();
        String cmd = command == null ? "" : command.trim();
        long timeout = requestedTimeout > 0 ? requestedTimeout : BootTaskExecutor.DEFAULT_TIMEOUT_MS;
        if (Looper.myLooper() == Looper.getMainLooper())
            return result(cmd, "拒绝在主线程执行 Shell", -1, false, start, timeout);
        if (Thread.currentThread().isInterrupted())
            return result(cmd, "启动前已取消，未创建进程", -1, true, start, timeout);
        if (cleanupUnknown) return result(cmd, "上次作业清理状态未知，禁止继续启动 Shell，请先人工核实", -1, false, start, timeout);
        if (!LOCK.tryLock()) return result(cmd, "已有 Shell 作业运行，本次未启动", -1, false, start, timeout);
        // A caller may have observed false before the previous owner quarantined cleanup.
        if (cleanupUnknown) {
            LOCK.unlock();
            return result(cmd, "上次作业清理状态未知，禁止继续启动 Shell，请先人工核实", -1, false, start, timeout);
        }
        Process process = null;
        Thread stdout = null, stderr = null;
        LogPrefix output = new LogPrefix();
        AtomicInteger status = new AtomicInteger(-1);
        AtomicBoolean complete = new AtomicBoolean();
        boolean expired = false;
        boolean isolated = false;
        boolean killed = false;
        int pid = -1;
        String identity = null;
        try {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            if (cmd.isEmpty()) throw new IOException("命令为空");
            File setsid = new File("/system/bin/setsid");
            if (!setsid.canExecute()) throw new IOException("ROM 缺少安全作业隔离 setsid，未执行");
            String marker = "\nAION_JOB_" + UUID.randomUUID().toString().replace("-", "") + ":";
            // Never exec the user command in the keeper. It stays alive (and keeps its
            // process-group ID reserved) until the parent explicitly kills this job.
            String script = "printf '%s\\n' \"$$\"; IFS= read -r gate; "
                    + "[ \"$gate\" = GO ] || exit 125; /system/bin/sh -c \"$1\" </dev/null; rc=$?; "
                    + "printf '%s%s\\n' \"$2\" \"$rc\" >&2; IFS= read -r cleanup";
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            process = new ProcessBuilder(setsid.getPath(), "/system/bin/sh", "-c", script,
                    "aion-job", cmd, marker).start();
            InputStream input = process.getInputStream();
            StringBuilder handshake = new StringBuilder();
            long deadline = start + timeout;
            long handshakeEnd = Math.min(deadline, start + 1500);
            boolean line = false;
            while (SystemClock.elapsedRealtime() < handshakeEnd) {
                if (input.available() > 0) {
                    int value = input.read();
                    if (value == '\n') { line = true; break; }
                    if (value < '0' || value > '9' || handshake.length() >= 10)
                        throw new IOException("无效作业握手");
                    handshake.append((char)value);
                } else {
                    try { process.exitValue(); throw new IOException("作业握手前退出"); }
                    catch (IllegalThreadStateException alive) { }
                    Thread.sleep(5);
                }
            }
            if (!line || handshake.length() == 0) throw new IOException("作业握手超时，未放行命令");
            pid = Integer.parseInt(handshake.toString());
            identity = sessionIdentity(pid);
            if (identity == null) throw new IOException("无法确认独立进程组，未放行命令");
            isolated = true;
            stdout = drain(input, output, null, status, complete);
            stderr = drain(process.getErrorStream(), output, marker, status, complete);
            stdout.start(); stderr.start();
            // A cancellation can arrive while the keeper handshake/drainers are prepared.
            // Never release the user command after observing the interrupt.
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            process.getOutputStream().write("GO\n".getBytes(StandardCharsets.US_ASCII));
            process.getOutputStream().flush();
            while (!complete.get() && SystemClock.elapsedRealtime() < deadline) {
                try { process.exitValue(); throw new IOException("作业监护进程意外退出，结果未知"); }
                catch (IllegalThreadStateException alive) { }
                Thread.sleep(10);
            }
            expired = !complete.get();
            if (expired) append(output, "\n[达到执行时限]\n");
        } catch (InterruptedException interrupted) {
            expired = true;
            append(output, "\n[已请求取消]\n");
            Thread.currentThread().interrupt();
        } catch (Exception failure) {
            append(output, "\n[执行失败：" + failure.getMessage() + "]\n");
        } finally {
            // No waitFor(), no UID-wide signal. The keeper still owns the verified group.
            if (isolated && identity != null && identity.equals(sessionIdentity(pid))) {
                try { Os.kill(-pid, OsConstants.SIGKILL); killed = true; }
                catch (Exception failure) { append(output, "\n[进程组终止失败，残留状态 UNKNOWN]\n"); }
            }
            if (isolated && !killed && groupGone(pid)) killed = true;
            if (killed && !awaitGroupGone(process, pid)) {
                killed = false;
                append(output, "\n[已发送终止信号，但进程组消失未确认，残留状态 UNKNOWN]\n");
            }
            if (isolated && !killed) {
                cleanupUnknown = true;
                append(output, "\n[无法确认作业清理，禁止继续运行新作业]\n");
            }
            if (process != null) {
                final Process closing = process;
                Thread cleanup = new Thread(() -> {
                    try { closing.getOutputStream().close(); } catch (Exception ignored) { }
                    try { closing.getInputStream().close(); } catch (Exception ignored) { }
                    try { closing.getErrorStream().close(); } catch (Exception ignored) { }
                    closing.destroy();
                }, "aion-job-close");
                cleanup.setDaemon(true); cleanup.start();
            }
            join(stdout); join(stderr);
            LOCK.unlock();
        }
        // Deliberately detached sessions are not claimed to be tracked or terminated.
        append(output, "\n[本作业进程组已" + (killed ? "确认消失" : "结束/未确认")
                + "；主动脱离会话的命令不在组内清理范围]\n");
        int code = complete.get() && killed && !expired ? status.get() : -1;
        return result(cmd, output.toString(), code, expired, start, timeout);
    }

    // Bounded verification: delivering SIGKILL is not itself proof of cleanup.
    private static boolean awaitGroupGone(Process process, int pid) {
        long end = SystemClock.elapsedRealtime() + 300;
        boolean interrupted = Thread.interrupted();
        try {
            do {
                // Observe the platform's asynchronous process reaper; exitValue does not reap.
                if (process != null) {
                    try { process.exitValue(); } catch (IllegalThreadStateException alive) { }
                }
                if (groupGone(pid)) return true;
                try { Thread.sleep(10); }
                catch (InterruptedException cancelled) { interrupted = true; }
            } while (SystemClock.elapsedRealtime() < end);
            return groupGone(pid);
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private static boolean groupGone(int pid) {
        if (pid <= 1) return false;
        try { Os.kill(-pid, 0); return false; }
        catch (ErrnoException failure) { return failure.errno == OsConstants.ESRCH; }
        catch (Exception failure) { return false; }
    }

    private static String sessionIdentity(int pid) {
        if (pid <= 1) return null;
        try (BufferedReader reader = new BufferedReader(new FileReader("/proc/" + pid + "/stat"))) {
            String stat = reader.readLine();
            String[] fields = stat.substring(stat.lastIndexOf(')') + 2).split("\\s+");
            if (Integer.parseInt(fields[2]) != pid || Integer.parseInt(fields[3]) != pid) return null;
            return fields[19]; // /proc stat starttime, paired with the reserved leader PID.
        } catch (Exception failure) { return null; }
    }
    private static BootTaskExecutor.Result result(String cmd, String output, int code,
            boolean expired, long start, long timeout) {
        return new BootTaskExecutor.Result(cmd, output, code, expired,
                SystemClock.elapsedRealtime() - start, timeout);
    }
    private static final class LogPrefix {
        final StringBuilder text = new StringBuilder();
        boolean full;
        @Override public synchronized String toString() { return text.toString(); }
    }
    private static void append(LogPrefix out, String text) {
        synchronized (out) {
            if (out.full) return;
            int room = LIMIT - out.text.length();
            int end = Math.min(room, text.length());
            // Seal even when the last code point does not fit: no later gap filling.
            out.full = end == room;
            if (end > 0 && end < text.length()
                    && Character.isSurrogatePair(text.charAt(end - 1), text.charAt(end))) end--;
            out.text.append(text, 0, end);
        }
    }
    private static void join(Thread thread) {
        if (thread == null) return;
        try { thread.join(100); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
    private static Thread drain(InputStream input, LogPrefix output, String marker,
            AtomicInteger status, AtomicBoolean complete) {
        Thread thread = new Thread(() -> {
            try (InputStreamReader reader = new InputStreamReader(input, StandardCharsets.UTF_8)) {
                char[] chars = new char[2048];
                StringBuilder pending = new StringBuilder();
                int n;
                while ((n = reader.read(chars)) >= 0) {
                    if (n == 0) continue;
                    pending.append(chars, 0, n);
                    if (marker != null) {
                        int at = pending.indexOf(marker);
                        if (at >= 0) {
                            int end = pending.indexOf("\n", at + marker.length());
                            if (end >= 0) {
                                try {
                                    status.set(Integer.parseInt(pending.substring(at + marker.length(), end)));
                                    complete.set(true);
                                    pending.delete(at, end + 1);
                                } catch (NumberFormatException invalid) { }
                            }
                        }
                    }
                    int keep = marker == null ? 0 : marker.length() + 16;
                    int flush = Math.max(0, pending.length() - keep);
                    // Keep a pair together across reads and marker look-behind.
                    if (flush > 0 && Character.isHighSurrogate(pending.charAt(flush - 1))) flush--;
                    if (flush > 0) {
                        append(output, pending.substring(0, flush)); pending.delete(0, flush);
                    }
                }
                append(output, pending.toString());
            } catch (IOException closed) { }
        }, marker == null ? "aion-job-stdout" : "aion-job-stderr");
        thread.setDaemon(true); return thread;
    }
}
