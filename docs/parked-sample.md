# 驻车只读采样（Python 3 标准库）

离线自测 `python3 -B tests/parked-sample/run.py`，使用合成数据且禁止启动子进程，不是车机证据。

仅供已授权且已连接的目标。实车先安全驻车并由人确认；`SERIAL` 是已连接序列号，`--port` 是本机 adb server 端口，不是设备 TCP 端口。示例仅供手动执行：

```sh
sample() { python3 scripts/parked_sample.py --serial "$SERIAL" --port 5037 --parked-confirmed "$@"; }
sample frames --seconds 1
sample day-before
# 自然昼夜变化后单独执行
sample day-after
sample wake-before
# 自然唤醒且恢复连接后单独执行
sample wake-after
```

模拟器把 `--parked-confirmed` 换成 `--emulator`。要求 API 27、实车 model/device 精确为 G6SA-r8a7796/g6sa，或模拟器 model 或 device 为 redroid8_arm64，以及 `pm path com.aion.assistant` 返回单个 APK。无 connect、设置写入、应用启停、输入注入、清零或日志抓取。仅标准输出脱敏 JSON；勿分享终端历史。退出 0 表示采样正常，非功能验收通过；2 为不完整或拒绝。

- `frames` 在人工滑动期间读取两次目标包 gfxinfo framestats，间隔为等待时间，另有查询开销。要求 PID 一致，两次窗口集合一致。通常只接受单个具名窗口；API27 若恰为完整包名的 MainActivity 和一个无标题窗口，要求各自计时均存在且不变，只算 MainActivity，不合并浮窗帧，不推断无标题窗身份。对照时核对 window_count 与 main_activity 一致，主界面采样只取 main_activity=true。分开比较进程和窗口的 Stats since；两侧均未提供某层时跳过该层，单侧缺失、变化、重复或格式错误均拒绝。以 IntendedVsync 差集计算新增有效帧 (FrameCompleted−IntendedVsync)/1e6，最近秩 P50、P95、最大值（ms），不引用累计率。before/after 为有效行数；Flags>0 按快照计 excluded_before/after，不导致 partial；负标记、非法时间、重复等计 invalid_before/after，统计降为 partial。仅允许历史前缀淘汰（history_evicted），保留区间内部缺行拒绝；基线末帧丢失、截断、进程变化、空样本或无新增不报分位数，缩短间隔重试。无法排除 PID 复用、同名窗口重建，不能等同实际显示耗时。
- 其余各读一次 pidof、目标包服务中 LampObserverService 记录和 secure ui_night_mode（0 自动、1 日、2 夜，未知 null）。标签由人指定，非原子快照；不证明服务正常、昼夜实际渲染、睡眠或唤醒发生。不要为测试主动切换系统状态。


同工况记录进程级资源：`sample resources --samples 3 --interval 5`。长时对照使用同一动作、温度/网络和画面条件，在预定时间点重复运行（或拉长 `--interval`）；不要用共享 UID 聚合。只接受 `/proc/<pid>/cmdline` 确认为 `com.aion.assistant` 的单一主进程。PSS 用该 PID 的 `dumpsys meminfo`，CPU 以两次同一 PID 和启动时钟的 `/proc/<pid>/stat` 的全线程 utime+stime 差计算单核百分比（目标 ARM/ARM64 Linux ABI 100 ticks/s；不含子进程）；重启、ROM 拒绝读取和歧义显示 `null/partial`。空闲无活动不能代替长时负荷。报告每组窗口、样本数量、PSS 起末及峰值、CPU 时间和异常节点。

自然唤醒到功能实际可用由驻车观察者在同一时间源计时（从屏幕恢复到明确的可用事件），在 `wake-after --wake-observed-ms <毫秒>` 原样记录；未观察不填写。该计时不是 ADB 重连耗时或服务存在性，记录轮次、终点定义和可见结果；本工具不唤醒、不启停服务。
