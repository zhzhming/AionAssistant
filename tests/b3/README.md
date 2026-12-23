# Store-only 可移植 CI 套件

## 最小文件集

将 `run_ci.py` 与同级整个 `store_ci/` 目录一起提交到测试目录；不需要旧 Receiver 测试、固定生产副本、Gradle、Android SDK、Java agent 或网络。依赖 Python 3、JDK 11+ 的 java/javac，全部测试为软件桩。

## 运行

```sh
python3 tests/boot-store/run_ci.py --source-root . --output-dir artifacts/boot-store
```

`--source-root` 可接受仓库根（优先 app/src/main/java）、Java source root、带 com/... 的 src，或直接 boottask 包目录。输入必须包含真实完整的 `BootTaskStore.java` 与 `BootTask.java`；缺失不回退到固定副本，也不采用打包缓存源码。

可选单组运行（--scenario 可重复）：

```sh
python3 run_ci.py --source-root /path/to/repository --scenario identity-matrix --scenario commit-boundaries
```

六组：identity-matrix、source-sequences、restart-states、commit-boundaries、concurrency、invalid-model。

## CI 语义

- 每次把当前两个真实源码按原始字节复制到新的输出快照，仅编译这些完整类及最小桩。
- 不编译 Receiver、Executor 或 TaskRunManager，不运行任何任务命令，不触碰系统时间。
- 同时记录输入路径、源码 SHA256、桩 SHA、实际编译/运行命令、日志与结果。
- 退出码 0 为全部通过且输入哈希前后不变；用例/编译失败或输入变化返回 1；参数和依赖错误返回 2。
- 每次在 --output-dir 下创建全新的 run-* 目录；其中 summary.json、compile.log 和六组日志可作为 CI artifacts，不覆盖此前运行。
- 无固定生产路径，无第三方 Python 包，无 shell 字符串拼接，带空格的目录可用。

## 范围

80 个显式身份矩阵子例覆盖四种旧状态、双方向来源切换、任一共享值相等否决、共同来源全变、顺序交换、矛盾源和无共同来源；另覆盖来源丢失恢复链、状态重建、commit false/throw（内存/磁盘分离）、双重失败、32 线程并发认领、runId 防旧回写和真实模型 JSON 回读。

这是 Store API 合约软件桩，不是 Android 广播或 SharedPreferences 真机验收；Store 级测试不宣称 Receiver 阻止了执行。重建测试模拟丢弃单例并从桩磁盘恢复；本套便携入口不含旧完整套件的独立 JVM halt 或调时注入。

## 实测

当前真实 Store（650ccb5b…）及模型（eebc25b0…）：6/6 组、476 条断言通过。

旧缺陷 Store（989b3fd5…）负对照：identity-matrix 正确失败并返回 1，明确失败于 kernel-only→count-only 无共同来源的误认领，未将该失败算作产品通过。
