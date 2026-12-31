package com.aion.assistant.boottask;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 开机任务的本地存储（SharedPreferences + org.json，Android 内置，无第三方依赖）。
 *
 * 设计要点：
 * <ol>
 *   <li>整份任务列表序列化成一个 JSONArray 字符串，存在 SharedPreferences 的一个 key 里，
 *       读写都是「一次性整表」——任务数量本来就只有几条，简单可靠，也不会有半写状态；</li>
 *   <li>单例 + Application Context，避免持有 Activity 造成内存泄漏；</li>
 *   <li>所有「读-改-写」都在同一把锁里，BroadcastReceiver 的后台线程与 UI 线程可并发调用；</li>
 *   <li>解析失败时返回空列表并记录日志，绝不让损坏的 JSON 把 App 搞崩；</li>
 *   <li>另外保存「上次执行日志」和「上次执行时间」，供界面查看开机任务到底跑成什么样。</li>
 * </ol>
 */
public class BootTaskStore {

    private static final String TAG = "BootTaskStore";

    /** SharedPreferences 文件名 */
    private static final String PREFS_NAME = "aion_boot_task";
    /** 任务列表（JSONArray 字符串） */
    private static final String KEY_TASKS = "tasks_json";
    /** 上一次执行（开机触发或手动执行）的日志文本 */
    private static final String KEY_LAST_RUN_LOG = "last_run_log";
    /** 上一次执行的时间戳（毫秒） */
    private static final String KEY_LAST_RUN_TIME = "last_run_time";
    /** 上一次开机任务被触发时的「开机场次标识」（wall clock - elapsedRealtime） */
    private static final String KEY_LAST_BOOT_ID = "last_boot_id";
    /** 上一次开机任务被触发的时间戳（毫秒），用于广播去重兜底 */
    private static final String KEY_LAST_TRIGGER_TIME = "last_trigger_time";

    /** 全局单例（双重检查锁） */
    private static volatile BootTaskStore sInstance;

    /** 始终保存 Application Context */
    private final Context mContext;
    /** 并发保护锁：保护「读-改-写」整段逻辑 */
    private final Object mLock = new Object();

    private BootTaskStore(Context context) {
        mContext = context.getApplicationContext();
    }

    /** 获取全局单例。 */
    public static BootTaskStore getInstance(Context context) {
        if (sInstance == null) {
            synchronized (BootTaskStore.class) {
                if (sInstance == null) {
                    sInstance = new BootTaskStore(context);
                }
            }
        }
        return sInstance;
    }

    private SharedPreferences prefs() {
        return mContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    /* ================================ 增删改查 ================================ */

    /**
     * 读取全部任务（顺序即执行顺序）。
     * 数据损坏时返回空列表，不会抛异常。
     */
    public List<BootTask> getAllTasks() {
        synchronized (mLock) {
            return readTasksLocked();
        }
    }

    /** 只取「已启用」的任务，开机时按这个列表顺序执行。 */
    public List<BootTask> getEnabledTasks() {
        List<BootTask> all = getAllTasks();
        List<BootTask> enabled = new ArrayList<>();
        for (BootTask task : all) {
            if (task.isEnabled() && !task.isCommandEmpty()) {
                enabled.add(task);
            }
        }
        return enabled;
    }

    /** 按 id 查任务，找不到返回 null。 */
    public BootTask getTask(int id) {
        for (BootTask task : getAllTasks()) {
            if (task.getId() == id) {
                return task;
            }
        }
        return null;
    }

    /** 任务总数。 */
    public int getTaskCount() {
        return getAllTasks().size();
    }

    /** 已启用的任务数量（不含空命令任务）。 */
    public int getEnabledCount() {
        return getEnabledTasks().size();
    }

    /**
     * 新增任务：自动分配自增 id（当前最大 id + 1），并默认启用。
     *
     * @param name    任务名称，空则用「未命名任务」
     * @param command 任务命令，空则拒绝添加并返回 null
     * @return 已保存的任务（带 id）；命令为空时返回 null
     */
    public BootTask addTask(String name, String command) {
        String cmd = command == null ? "" : command.trim();
        if (cmd.isEmpty()) {
            return null;
        }
        String taskName = name == null ? "" : name.trim();
        if (taskName.isEmpty()) {
            taskName = "未命名任务";
        }
        synchronized (mLock) {
            List<BootTask> tasks = readTasksLocked();
            int maxId = 0;
            for (BootTask task : tasks) {
                if (task.getId() > maxId) {
                    maxId = task.getId();
                }
            }
            BootTask created = new BootTask(maxId + 1, taskName, cmd, true);
            tasks.add(created);
            writeTasksLocked(tasks);
            return created;
        }
    }

    /**
     * 更新已有任务（按 id 匹配，整条覆盖）。
     *
     * @return true 表示找到并已保存，false 表示 id 不存在
     */
    public boolean updateTask(BootTask task) {
        if (task == null) {
            return false;
        }
        synchronized (mLock) {
            List<BootTask> tasks = readTasksLocked();
            for (int i = 0; i < tasks.size(); i++) {
                if (tasks.get(i).getId() == task.getId()) {
                    tasks.set(i, task.copy());
                    writeTasksLocked(tasks);
                    return true;
                }
            }
            return false;
        }
    }

    /**
     * 删除任务（按 id）。
     *
     * @return true 表示删除成功，false 表示 id 不存在
     */
    public boolean deleteTask(int id) {
        synchronized (mLock) {
            List<BootTask> tasks = readTasksLocked();
            for (int i = 0; i < tasks.size(); i++) {
                if (tasks.get(i).getId() == id) {
                    tasks.remove(i);
                    writeTasksLocked(tasks);
                    return true;
                }
            }
            return false;
        }
    }

    /**
     * 单独开关某个任务（列表里的「启用」开关调用）。
     *
     * @return true 表示已保存
     */
    public boolean setTaskEnabled(int id, boolean enabled) {
        synchronized (mLock) {
            List<BootTask> tasks = readTasksLocked();
            for (BootTask task : tasks) {
                if (task.getId() == id) {
                    task.setEnabled(enabled);
                    writeTasksLocked(tasks);
                    return true;
                }
            }
            return false;
        }
    }

    /** 清空全部任务（界面上的「清空」用；当前 UI 未提供入口，保留 API）。 */
    public void deleteAllTasks() {
        synchronized (mLock) {
            writeTasksLocked(Collections.<BootTask>emptyList());
        }
    }

    /* ========================= 上次执行记录（日志 / 时间） ========================= */

    private static String logTail(String text) {
        int start = text.length() - 65536;
        if (start <= 0) return text;
        if (Character.isSurrogatePair(text.charAt(start - 1), text.charAt(start))) start++;
        return text.substring(start);
    }

    /** 保存一次执行的日志，同时记录执行时间。 */
    public void saveLastRunLog(String log) {
        String bounded = log == null ? "" : logTail(log);
        boolean saved = prefs().edit()
                .putString(KEY_LAST_RUN_LOG, bounded)
                .putLong(KEY_LAST_RUN_TIME, System.currentTimeMillis())
                .commit();
        if (!saved) throw new IllegalStateException("执行日志未能持久化");
    }

    /** 读取上一次执行日志，没有则返回空串。 */
    public String getLastRunLog() {
        String log = prefs().getString(KEY_LAST_RUN_LOG, "");
        return log == null ? "" : log;
    }

    /** 上一次执行的时间戳（毫秒），没执行过返回 0。 */
    public long getLastRunTime() {
        return prefs().getLong(KEY_LAST_RUN_TIME, 0L);
    }

    /** Atomically claim one kernel boot; wall-clock corrections cannot create a new claim. */
    public String claimBootRun(String bootIdentity, long elapsed) {
        synchronized (mLock) {
            if (bootIdentity == null || bootIdentity.isEmpty() || elapsed < 0) return null;
            SharedPreferences p = prefs();
            if (!provesNewBoot(p.getString("boot_identity_v2", ""), bootIdentity)) return null;
            String runId = java.util.UUID.randomUUID().toString();
            boolean saved = p.edit().putString("boot_identity_v2", bootIdentity)
                    .putString("boot_run_id_v2", runId).putString("boot_run_state_v2", "TRIGGERED")
                    .putLong("boot_trigger_elapsed_v2", elapsed)
                    .putString(KEY_LAST_RUN_LOG, "开机任务已触发，runId=" + runId)
                    .putLong(KEY_LAST_RUN_TIME, System.currentTimeMillis()).commit();
            return saved ? runId : null;
        }
    }

    /** Same evidence, or disjoint/contradictory evidence, must NEVER cause replay. */
    private static boolean provesNewBoot(String oldIdentity, String current) {
        if (oldIdentity.isEmpty()) return true;
        boolean comparableChange = false;
        for (String before : oldIdentity.split("\\|")) {
            int colon = before.indexOf(':');
            if (colon < 0) return false;
            String source = before.substring(0, colon + 1);
            for (String now : current.split("\\|")) {
                if (!now.startsWith(source)) continue;
                if (before.equals(now)) return false; // Any shared same-boot proof vetoes replay.
                comparableChange = true;
            }
        }
        return comparableChange; // No shared source -> UNKNOWN, not a new boot.
    }

    public boolean markBootRunStarted(String runId) {
        synchronized (mLock) {
            SharedPreferences p = prefs();
            return runId != null && runId.equals(p.getString("boot_run_id_v2", ""))
                    && "TRIGGERED".equals(p.getString("boot_run_state_v2", ""))
                    && p.edit().putString("boot_run_state_v2", "RUNNING").commit();
        }
    }

    public boolean finishBootRun(String runId, String log, boolean completed) {
        synchronized (mLock) {
            SharedPreferences p = prefs();
            if (runId == null || !runId.equals(p.getString("boot_run_id_v2", ""))) return false;
            String text = "runId=" + runId + "\n" + (log == null ? "结果 UNKNOWN" : log);
            text = logTail(text);
            return p.edit().putString("boot_run_state_v2", completed ? "FINISHED" : "UNKNOWN")
                    .putString(KEY_LAST_RUN_LOG, text)
                    .putLong(KEY_LAST_RUN_TIME, System.currentTimeMillis()).commit();
        }
    }

    /* ============================ 开机广播去重用的状态 ============================ */

    /**
     * 上一次触发开机任务时的「开机场次标识」。
     * 该值 = System.currentTimeMillis() - SystemClock.elapsedRealtime()，
     * 在「同一次开机」内基本恒定（即本次开机的墙上时间），用来判断同一个开机周期里是否已经跑过。
     */
    public long getLastBootId() {
        return prefs().getLong(KEY_LAST_BOOT_ID, Long.MIN_VALUE);
    }

    /** 记录本次开机的场次标识（开机任务即将执行时调用）。 */
    public void setLastBootId(long bootId) {
        prefs().edit().putLong(KEY_LAST_BOOT_ID, bootId).apply();
    }

    /** 上一次触发开机任务的时间戳（毫秒），没触发过返回 0。 */
    public long getLastTriggerTime() {
        return prefs().getLong(KEY_LAST_TRIGGER_TIME, 0L);
    }

    /** 记录本次触发时间（开机任务即将执行时调用）。 */
    public void setLastTriggerTime(long triggerTime) {
        prefs().edit().putLong(KEY_LAST_TRIGGER_TIME, triggerTime).apply();
    }

    /* ================================ 内部实现 ================================ */

    /** 从 SharedPreferences 读出整份任务列表（调用方必须已持有 mLock）。 */
    private List<BootTask> readTasksLocked() {
        List<BootTask> tasks = new ArrayList<>();
        String json = prefs().getString(KEY_TASKS, "");
        if (json == null || json.trim().isEmpty()) {
            return tasks;
        }
        try {
            JSONArray array = new JSONArray(json);
            for (int i = 0; i < array.length(); i++) {
                JSONObject item = array.optJSONObject(i);
                BootTask task = BootTask.fromJson(item);
                if (task != null) {
                    tasks.add(task);
                }
            }
        } catch (Exception e) {
            // JSON 损坏：返回空列表并记录日志，保证界面/广播不会因此崩溃
            Log.w(TAG, "解析开机任务 JSON 失败，按空列表处理: " + e.getMessage());
            tasks.clear();
        }
        return tasks;
    }

    /** 把整份任务列表写回 SharedPreferences（调用方必须已持有 mLock）。 */
    private void writeTasksLocked(List<BootTask> tasks) {
        JSONArray array = new JSONArray();
        if (tasks != null) {
            for (BootTask task : tasks) {
                if (task != null) {
                    array.put(task.toJson());
                }
            }
        }
        // apply()：内存立即生效、磁盘异步写入；任务数据量很小，不会成为性能瓶颈
        prefs().edit().putString(KEY_TASKS, array.toString()).apply();
    }
}
