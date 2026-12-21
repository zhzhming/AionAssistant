package com.aion.assistant.boottask;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * 开机任务的数据模型（纯数据对象，不依赖 Android Framework，方便单测与复用）。
 *
 * 一条开机任务 = 开机后要自动执行的一条 Shell 命令：
 * <ul>
 *   <li>{@link #id}      任务唯一编号，由 {@link BootTaskStore} 自增分配</li>
 *   <li>{@link #name}    任务名称（界面展示用）</li>
 *   <li>{@link #command} 要执行的命令，最终交由 {@code /system/bin/sh -c} 执行</li>
 *   <li>{@link #enabled} 是否启用；只有启用的任务才会在开机时被执行</li>
 * </ul>
 *
 * 序列化使用 Android 系统内置的 org.json（android.jar 自带），不引入 Gson 等第三方库。
 */
public class BootTask {

    /* ---------------- JSON 字段名（与 SharedPreferences 中存储的 JSON 对应） ---------------- */

    private static final String KEY_ID = "id";
    private static final String KEY_NAME = "name";
    private static final String KEY_COMMAND = "command";
    private static final String KEY_ENABLED = "enabled";

    /** 任务编号（>0 为已入库的任务；新建但未保存的任务由 Store 分配 id） */
    private int id;
    /** 任务名称 */
    private String name;
    /** 任务命令（一行或多行 Shell 命令均可） */
    private String command;
    /** 是否启用 */
    private boolean enabled;

    /** 空构造：方便从 JSON 反序列化时逐个字段赋值 */
    public BootTask() {
        this(0, "", "", true);
    }

    /**
     * 构造一条任务。
     *
     * @param id      任务编号
     * @param name    任务名称（null 按空串处理）
     * @param command 任务命令（null 按空串处理）
     * @param enabled 是否启用
     */
    public BootTask(int id, String name, String command, boolean enabled) {
        this.id = id;
        this.name = name == null ? "" : name;
        this.command = command == null ? "" : command;
        this.enabled = enabled;
    }

    /* ------------------------------- getter / setter ------------------------------- */

    public int getId() {
        return id;
    }

    public void setId(int id) {
        this.id = id;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name == null ? "" : name;
    }

    public String getCommand() {
        return command;
    }

    public void setCommand(String command) {
        this.command = command == null ? "" : command;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    /** 命令是否为空（空命令没有执行意义，UI 与执行器都会跳过）。 */
    public boolean isCommandEmpty() {
        return command == null || command.trim().isEmpty();
    }

    /**
     * 生成界面上展示的「命令摘要」：把换行压成空格、去掉首尾空白，超长则截断加省略号。
     *
     * @param maxLength 最多展示多少个字符（<=0 表示不截断）
     */
    public String commandSummary(int maxLength) {
        String flat = command == null ? "" : command.trim().replaceAll("\\s+", " ");
        if (maxLength > 0 && flat.length() > maxLength) {
            return flat.substring(0, maxLength - 1) + "…";
        }
        return flat;
    }

    /** 复制一份，供「编辑对话框」在用户取消时丢弃改动使用。 */
    public BootTask copy() {
        return new BootTask(id, name, command, enabled);
    }

    /**
     * 序列化为 JSONObject。
     * 写入的都是 int/String/boolean 基础类型，正常不会抛异常；万一抛出也直接吞掉，
     * 返回已经写好的部分，保证上层不会因为编码问题崩溃。
     */
    public JSONObject toJson() {
        JSONObject json = new JSONObject();
        try {
            json.put(KEY_ID, id);
            json.put(KEY_NAME, name == null ? "" : name);
            json.put(KEY_COMMAND, command == null ? "" : command);
            json.put(KEY_ENABLED, enabled);
        } catch (JSONException e) {
            // 理论不会发生：这里写入的都不是会抛 JSONException 的类型
        }
        return json;
    }

    /**
     * 从 JSONObject 反序列化。
     * 字段缺失时使用默认值（id=0、name=""、command=""、enabled=true）；
     * 数据损坏或类型异常时返回 null，由调用方跳过该条，避免整份任务列表不可用。
     */
    public static BootTask fromJson(JSONObject json) {
        if (json == null) {
            return null;
        }
        try {
            BootTask task = new BootTask();
            task.id = json.optInt(KEY_ID, 0);
            task.name = safeString(json, KEY_NAME);
            task.command = safeString(json, KEY_COMMAND);
            task.enabled = json.optBoolean(KEY_ENABLED, true);
            return task;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 安全读取字符串字段：
     * org.json 遇到 JSONObject.NULL 时 optString 会返回字符串 "null"，这里统一转成空串。
     */
    private static String safeString(JSONObject json, String key) {
        String value = json.optString(key, "");
        if (value == null || "null".equals(value)) {
            return "";
        }
        return value;
    }

    /** 便于日志与调试的展示形式。 */
    @Override
    public String toString() {
        return "BootTask{id=" + id + ", name='" + name + "', command='" + command
                + "', enabled=" + enabled + '}';
    }
}
