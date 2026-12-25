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

- `frames` 在人工滑动期间读取两次目标包 gfxinfo framestats，间隔为等待时间，另有查询开销。要求 PID、可用的 Stats since 一致且唯一共同 Window。以 IntendedVsync 差集计算新增有效帧 (FrameCompleted−IntendedVsync)/1e6，最近秩 P50、P95、最大值（ms），不引用累计率。before/after 为有效行数；Flags>0 按快照计 excluded_before/after，不导致 partial；负标记、非法时间、重复等计 invalid_before/after，统计降为 partial。历史旧行淘汰标 history_evicted；基线末帧丢失、截断、进程变化、空样本或无新增不报分位数，缩短间隔重试。无法排除 PID 复用、同名窗口重建，不能等同实际显示耗时。
- 其余各读一次 pidof、目标包服务中 LampObserverService 记录和 secure ui_night_mode（0 自动、1 日、2 夜，未知 null）。标签由人指定，非原子快照；不证明服务正常、昼夜实际渲染、睡眠或唤醒发生。不要为测试主动切换系统状态。
