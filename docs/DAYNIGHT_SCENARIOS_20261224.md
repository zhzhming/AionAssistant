# 昼夜监控全场景矩阵 + 缺口修复（2026-12-24，任务 B）

工程：`/root/aion_morning_20261223`（v0.5.20 / versionCode 70，本次**未改**版本号）
范围：只改 `daynight/DayNightController.java`、`daynight/LampObserverService.java`、`daynight/LampBootReceiver.java`、`AndroidManifest.xml`（LampBootReceiver 的 intent-filter 两行）。
广播格式**未变**：`action=AUTONAVI_STANDARD_BROADCAST_RECV`、`setPackage("com.autonavi.amapauto")`、`KEY_TYPE=10048`、`EXTRA_DAY_NIGHT_MODE=1|2`、`flags=32(FLAG_INCLUDE_STOPPED_PACKAGES)`；仍然从不发 0。

> 行号约定：矩阵里「当前代码实际行为」引的是**改动前**的行号（原件备份在 VPS `/root/taskb_backup_20261224/`，同 v0.5.20 工作区版本）；「修法」引的是**改动后**的行号。

---

## 1. 事实基线（代码 + 12-24 实车日志）

### 1.1 改动前的链路

| 环节 | 位置（改动前） | 行为 |
|---|---|---|
| 读昼夜 | `DayNightController.isSystemNight()` L176-208 | `Settings.Secure ui_night_mode`：2→夜、1→日；其它值（0/-1/读异常）→ `Configuration.uiMode` 的 NIGHT 位；uiMode 为 UNDEFINED 时直接得 `night=false` |
| 换算 | `modeForSystemNight()` L211-213 | 夜→2、日→1，**从不产生 0** |
| 发送 | `sendDayNightMode()` L240-264（`setPackage` L248、`putExtra` L249-250、`addFlags` L251、`sendBroadcast` L252） | 显式包名广播 + KEY_TYPE=10048 + EXTRA_DAY_NIGHT_MODE + flags=32 |
| 包名解析 | `resolveAmapPackage()` L275-293 | 主包 `com.autonavi.amapauto` 不在则用备用包 `com.autonavi.amapautp`，都不在仍按主包发 |
| 主监听 | `LampObserverService.registerLampObserver()` L208-221 + `lampObserver.onChange()` L92-104 | 监听 `content://settings/secure/ui_night_mode`，变了立刻 `checkNow(false)` |
| 亮灭屏 | `registerScreenReceiver()` L235-248 | 只接 `ACTION_SCREEN_ON` / `ACTION_SCREEN_OFF`；SCREEN_ON→`forceCheckRunnable` |
| 配置变化 | `onConfigurationChanged()` L162-167 | uiMode 变了立刻 `checkNow(false)` |
| 周期 | L49 `POLL_INTERVAL_SCREEN_ON_MS=30s`、L51 `=60s`、L58 `REASSERT_INTERVAL_MS=60s` | 亮屏 30s 轮询、灭屏 60s；值没变也每 60s 重申一次（`checkNow` L173-194，判定在 L186） |
| 服务重建 | `onStartCommand()` L147-155（`START_STICKY` L155） | 被拉起就 `forceCheckRunnable` 强制重申一次 |
| 开机 | `LampBootReceiver.onReceive()` L30-46 + `DayNightController.scheduleBootRetries()` L303-320 | BOOT_COMPLETED 等 6 个 action → `LampObserverService.start()`（L43）+ 0/3/8/15/30/60/120s 各补发一次（L45）；`core/BootReceiver` L35 也调了一次 |
| 静态声明 | `AndroidManifest.xml` L95-105（LampBootReceiver）、L108-110（LampObserverService） | 5 个 action：BOOT_COMPLETED / USER_UNLOCKED / USER_PRESENT / TIME_SET / TIMEZONE_CHANGED |

### 1.2 12-24 日志证据（本机 `carlogs/car_main.txt`，18:15:56–18:47:43）

| 事实 | 证据（文件:行） |
|---|---|
| 广播确实离开发出方（AMS 记账，非只在 App 里打日志） | `car_main.txt:4268` `E ActivityManager: Sending non-protected broadcast AUTONAVI_STANDARD_BROADCAST_RECV from system 5488:com.aion.assistant/1000 pkg com.aion.assistant` |
| 发送参数（格式） | `car_main.txt:4279` `send AMAP day/night: ... pkg=com.autonavi.amapauto KEY_TYPE=10048 EXTRA_DAY_NIGHT_MODE=2 flags=32` |
| 服务被重建（走 S5 路径） | `car_main.txt:15945-15947` `LampObserverService: onCreate` / `ContentObserver registered: content://settings/secure/ui_night_mode` / `onStartCommand`（pid 5488→5862，18:16:30） |
| 重建后立刻强制发一次 | `car_main.txt:15965` `send day/night: night=1 changed=true force=true reassert=true` |
| 周期重申实际是 60s | `17134`(18:17:30) `18322`(18:18:30) `19573`(18:19:30) … `102683`(18:46:54)，间隔恒为 60.0s |
| 兜底轮询实际是 30s | `16595`(18:17:00.807) `17133`(18:17:30.820) `17842`(18:18:00.848) |
| 服务活着且是前台 | `d_services.txt`：`com.aion.assistant/.daynight.LampObserverService isForeground=true foregroundId=20261221 … startRequested=true lastStartId=6` |
| 车机昼夜值（本窗口） | `d_settings_secure.txt`：`ui_night_mode=2`；`d_settings_system.txt`：`key_lamp_status=0`、`com.desay.setting.theme_auto_switch=1`、`tod_settings=1` |
| 高德在跑 | `car_main.txt:3695` 起 `AutoNavi-Patrons … pid 3654`（NaviService 常驻），全窗口未掉线 |
| 计数 | `ui_night_mode=2` 命中 117 次（全是 2，无 0/1）；`EXTRA_DAY_NIGHT_MODE=2` 命中 38 次（无 1/0）。本窗口 18:15–18:47 已是夜间，发 2 与系统一致 |

### 1.3 沿用但本次**没有**在本机日志里复核到的结论（如实标注）

- 「白天每约 30s 发一次 mode=2 持续 10 次」「系统广播历史里高德 `AmapAutoBroadcastReceiver` +9~14ms 完成」「今早高德停在夜间未切回白天」——本机 `carlogs/` 只有 18:15–18:47 这一窗口（`car_main.txt` / `car_system.txt` / `d_*.txt`），**不含早间时段**，我无法复核，只沿用 12-24 早的结论。
- 「`com.desay_svautomotive.svcertificate` 也发同 action」——本窗口只在 `car_system.txt:469-484` 抓到它 18:40:31 进程死亡→重启（FGS），没抓到它发 `AUTONAVI_STANDARD_BROADCAST_RECV` 的记录。
- 厂商属性 `persist.sv.brightness.day/night`：`carlogs/` 全量 `rg 'persist\.sv\.|brightness\.day|brightness\.night'` **0 命中**；`d_settings_system.txt` 里与亮度/主题相关的只有 `screen_brightness=7`、`screen_brightness_mode=0`、`setting.meter.light=8`、`brightness`/`theme` 类键 `brightmode_settings=0`、`color_settings=0`、`theme_settings=0`、`com.desay.setting.theme_auto_switch=1`、`tod_settings=1`。**没有实车 getprop 证据，所以没有写任何厂商属性读取（不编造）**，见 §3-G3。

---

## 2. 场景矩阵（13 个场景）

图例：✅ 无缺口 / ⚠️ 有缺口（已修）/ ⛔ 残留风险（本次不修，文档记录）

| # | 场景 | 期望 | 改动前实际行为（文件+方法+行号） | 缺口 | 修法（改动后） |
|---|---|---|---|---|---|
| S1 | 开机（助手先起 / 高德慢启动） | 无论谁先起，高德最终拿到当前昼夜值 | `LampBootReceiver.onReceive` L30-46：BOOT_COMPLETED → `LampObserverService.start()` L43 + `scheduleBootRetries()` L45 → `DayNightController.scheduleBootRetries` L303-320 在 0/3/8/15/30/60/120s 各 `applyBySystem` 一次；服务 `onStartCommand` L147-155 → `forceCheckRunnable` → `checkNow(true)` 立即发一次；之后 60s 重申（L58、L185-186）。`core/BootReceiver` L35 又排一份 → 开机头 2 分钟最多 15 次广播 | ⚠️ 能送到，但 ① 双份 7 连发（冗余）② 若高德 120s 后才起，最坏再等 60s | 重申 60s→15s（新 `LampObserverService` L61），最坏等待 15s；高德进程从无到有立刻补发（新 L215-226）；开机 7 连发只在真开机时排（新 `LampBootReceiver` L39、L57-60） |
| S2 | 手动切昼夜（车机设置里改白天/夜晚） | 立即跟随 | `registerLampObserver` L208-221 监听 `content://settings/secure/ui_night_mode` → `lampObserver.onChange` L92-104 → `checkRunnable` → `checkNow(false)` L173-194 → `changed=true` → `applyBySystem` L191。另有 `onConfigurationChanged` L162-167 兜一次。毫秒级 | ✅ 无 | 逻辑不动 |
| S3 | 系统自动切（`ui_night_mode` 变化） | 立即跟随 | 同 S2（系统写 secure 设置 → ContentObserver；只改 uiMode 不写 setting 时走 `onConfigurationChanged` L162-167） | ✅ 无 | 逻辑不动 |
| S4 | 固定日间/夜间（用户锁死主题、系统设置不变） | 值不变就持续发同一个值，高德保持 | `checkNow` L184-186：`changed=false`，靠 `reassert` 每 60s 重发；值只可能是 1 或 2 | ⛔ 语义副作用：用户在高德 App 里手动选「白天」而系统 `ui_night_mode` 仍是 2 时，60s 后会被按回夜间（改 15s 后更快） | 逻辑不改（这是「跟随系统」的定义）。文档记录；若要放开需加 UI 开关，本次不做 |
| S5 | 服务被杀后重启 | 重启后立刻补发 | `onStartCommand` L147-155 返回 `START_STICKY`（L155）→ 系统重建 → `onCreate` L136-144 重注册 → force 发一次。日志实证：`car_main.txt:15945-15965` | ✅ 无（正常被杀路径）；⛔ 被「强行停止」/被清后台后 Android 不会再拉起（需 JobScheduler/Alarm 看门狗，超出本次最小改动） | 保留 START_STICKY；残留风险见 §5-R1 |
| S6 | 休眠唤醒（亮屏 / 解锁） | 唤醒后立刻补发 | 动态 `screenReceiver` L107-117（注册 L235-248）只接 SCREEN_ON/SCREEN_OFF，SCREEN_ON → `forceCheckRunnable`（L115）；静态 `LampBootReceiver` 接 USER_PRESENT/USER_UNLOCKED（Manifest L101）→ `start()` + **又排 7 次补发**（L45） | ⚠️ ① 每次解锁都多排 7 次广播（噪声）② 动态 receiver 没接 USER_PRESENT（解锁但没走 SCREEN_ON 的情况漏强制） | 动态 filter 加 `ACTION_USER_PRESENT`（新 `LampObserverService` L280），SCREEN_ON/USER_PRESENT 都走 force（新 L122-123）；`scheduleBootRetries` 只在 BOOT_COMPLETED/LOCKED_BOOT_COMPLETED 排（新 `LampBootReceiver` L39、L57-60） |
| S7 | 高德晚启动 / 重启 / 被强杀后重启 | 高德进程一出现就收到当前值 | 完全没有「高德进程出现」检测，只能等 60s 重申（L185-186）。被强杀后高德处于 stopped 态：`FLAG_INCLUDE_STOPPED_PACKAGES`（L60/L251）能让显式广播进 stopped 包，但**进程没起来时它的动态 receiver 收不到**，广播等于白发 | ⚠️ 有（最坏 60s，且无即时触发） | 新增 `DayNightController.isAmapProcessRunning()`（新 L410-431 / L433-472，ActivityManager 优先、/proc 兜底）+ 服务内 `amapRunning` 边沿检测（新 L66、L215-226）：false→true 立刻发；日志多一列 `amapAppeared=` |
| S8 | 助手晚启动（后装 / 用户手动打开 App / App 被更新） | 助手一启动就补发 | 手动打开：`MainActivity` L198-200 `LampObserverService.start()` → onStartCommand → force 发一次 ✅。**App 被覆盖安装**：旧进程被杀，系统不会发 BOOT_COMPLETED，旧代码也没有 `MY_PACKAGE_REPLACED` → 服务不会自己回来 | ⚠️ 有（仅「被更新后」这一条） | Manifest 给 `LampBootReceiver` 加 `MY_PACKAGE_REPLACED`（新 Manifest L106）+ 接收器白名单（新 `LampBootReceiver` L47） |
| S9 | 高德未安装 | 不崩、不刷错误 | `resolveAmapPackage` L275-293 主/备包都不在时返回主包名，仍 `sendBroadcast`（无接收者，无害）；每 15/60s 空发一次 | ✅ 无（不崩不报错） | 发送逻辑不动；新增 `isAmapInstalled()`（新 L376-390）供后续判断；装上高德后由 S10 的 PACKAGE_ADDED 立刻补发 |
| S10 | `ui_night_mode` 缺失 / 非法值 | 还能判出昼夜，且日志能看出依据 | `isSystemNight` L176-208：只有 2/1 被采纳，0、-1、3 等一律落到 `uiMode`；**uiMode 也 UNDEFINED 时直接判成日间（night=false）**，夜里会把高德切成白天；日志里也看不出是谁决定的 | ⚠️ 有（双源都失效无兜底 + 无来源标记） | `resolveNight()` 新 L230-279 返回 `NightState{night,source,setting,uiModeNight}`（新 L119-135）：setting(1/2) → uiMode(YES/NO) → 时间兜底 19:00–06:00（新 L104-110、L292-301）；D 日志追加 `source=setting\|uiMode\|time`；setting 与 uiMode 打架时打 `W resolveNight divergence … setting wins`（新 L271-274） |
| S11 | 跨天自动（时间到点系统改值） | 到点后跟到新值 | 系统写 `ui_night_mode` → S2/S3 路径立即跟随 ✅；系统只改 uiMode → `onConfigurationChanged` ✅；**两者都不动（ROM 自动切换没生效）→ 没有任何事件**，只能每 60s 把旧值再发一遍（这正是「早上还停在夜间」最可能的形态） | ⚠️ 有（缺 0 点触发点；且无法区分「系统没翻」和「我们没跟上」） | Manifest 加 `DATE_CHANGED`（新 L105）+ 白名单（新 `LampBootReceiver` L46）→ 0 点强制重申一次；`divergence` W 日志用于下次定因。**注意**：不替系统猜昼夜（除 S10 的双源失效兜底），不引入「按时间强行翻」的逻辑 |
| S12 | 广播被第三方同 action 覆盖 | 我方值最终生效 | 我方 `setPackage(com.autonavi.amapauto)`（L248）是显式定向广播；第三方（如 `com.desay_svautomotive.svcertificate`）发同 action 也会进高德，**后到者生效**；被覆盖后要等 60s 才被按回来 | ⚠️ 有（弱：纠回慢） | 重申 15s（新 L61）→ 最坏 15s 纠回；广播格式/包名/flags 全不动 |
| S13 | 高德在前台 / 后台 | 都能收到 | 显式包名广播 + `FLAG_INCLUDE_STOPPED_PACKAGES`（L60/L251），与高德前台/后台/stopped 无关（Android 8+ 的隐式广播限制只针对隐式广播） | ✅ 无 | 不改；「高德只注册动态 receiver、进程不在收不到」的情况由 S7 的「进程出现即补发」覆盖 |

**缺口合计 8 条（G1–G8）**，全部已修；2 条残留风险（R1/R2）本次不修，见 §5。

| 缺口 | 对应场景 | 一句话 |
|---|---|---|
| G1 | S7 | 高德进程出现无即时触发 |
| G2 | S1/S7/S12 | 周期重申 60s 太慢（改为 15s） |
| G3 | S10 | 两个系统来源都失效时无兜底（加时间兜底） |
| G4 | S10/S11 | 判定来源不可见、setting 与 uiMode 打架无告警 |
| G5 | S6 | 解锁/亮屏重复排 7 次开机补发（噪声） |
| G6 | S6 | 动态 receiver 未接 USER_PRESENT |
| G7 | S8 | App 覆盖安装后服务不会被拉起 |
| G8 | S11 | 无跨天（0 点）触发点 |

---

## 3. 修复清单（逐文件、逐处）

### 3.1 `app/src/main/java/com/aion/assistant/daynight/DayNightController.java`（338 → 535 行）

| 改动 | 新行号 | 说明 |
|---|---|---|
| 新增 `SOURCE_SETTING/SOURCE_UI_MODE/SOURCE_TIME` | L98-102 | 判定来源常量 |
| 新增时间兜底窗口常量 19:00–06:00 | L104-110 | 只在前两个来源都不可用时用 |
| 新增 `NightState`（night/source/setting/uiModeNight） | L119-135 | 结果对象 |
| 新增 `resolveNight(Context)` | L230-279 | setting(2/1) → uiMode(YES/NO) → 时间兜底；D 日志保留原格式并追加 `source=`；setting 与 uiMode 相反时打 `W resolveNight divergence … setting wins`（L271-274） |
| `isSystemNight()` 改为 `resolveNight(context).night` | L221-223 | 对外签名不变（`ThemeManager`、`AionWallpaperService` 调用点不用改） |
| 新增 `uiModeNightLabel()`、`isNightByClock()` | L281-290、L292-301 | 工具方法 |
| 新增 `isAmapPackage(String)`、`isAmapInstalled(Context)`、`isPackageInstalled()` | L365-367、L376-390、L392-399 | 包名/安装判断；`resolveAmapPackage()` 改为复用它（L478-493，行为不变） |
| 新增 `isAmapProcessRunning(Context)` + `isAmapProcessRunningByProc()` | L410-431、L433-472 | ActivityManager 列表非空就信它；拿不到列表才扫 `/proc/<pid>/cmdline`（逐个 try/catch，UTF-8 解码，`startsWith("com.autonavi.amapauto")` 含 `:xxx` 子进程）；全部 best-effort，读不到返回 false |
| `sendDayNightMode()` | L333-355 | **未改**：action / setPackage / KEY_TYPE=10048 / EXTRA_DAY_NIGHT_MODE / flags=32 全部原样 |
| `scheduleBootRetries()` | L500-517 | **未改**（延时表 0/3/8/15/30/60/120s 不动） |

### 3.2 `app/src/main/java/com/aion/assistant/daynight/LampObserverService.java`（311 → 381 行）

| 改动 | 新行号 | 说明 |
|---|---|---|
| 轮询/重申间隔：30s/60s/60s → **15s/30s/15s** | L49、L51、L61 | 亮屏 15s、灭屏 30s 兜底轮询；值没变也每 15s 重申一次（原 60s）。仍只在 `changed \|\| force \|\| reassert \|\| amapAppeared` 时发（L222），不会变成每次轮询都发 |
| 新增 `amapRunning` 字段 | L66 | 边沿检测 |
| `screenReceiver` 增加 USER_PRESENT | L117-132（判定 L122-123） | SCREEN_ON / USER_PRESENT 都走 `forceCheckRunnable`；SCREEN_OFF 走普通 check |
| 新增 `packageReceiver`（PACKAGE_ADDED/REPLACED/REMOVED，`addDataScheme("package")`） | L134-152、注册 L301-317、反注册 L319-329 | 只对高德主/备包响应（`DayNightController.isAmapPackage`），命中即 force 重发；动态注册，避开 Android 8+ 隐式广播限制（PACKAGE_ADDED 不在豁免名单） |
| `onCreate` 多注册一个 package receiver | L167-176（L175） | 与 `registerScreenReceiver()`（L174）并列 |
| `onDestroy` 多反注册 | L365-374（L372） | 防泄漏 |
| `checkNow()` 增加高德出现判定 | L205-231（L215-226） | `amapNow && !amapRunning` → 立即发；日志行追加 `amapAppeared=` |
| 其余（ContentObserver、onStartCommand/START_STICKY、onConfigurationChanged、通知、前台服务） | L154-200、L232-270、L331-364 | **未改** |

### 3.3 `app/src/main/java/com/aion/assistant/daynight/LampBootReceiver.java`（50 → 65 行）

| 改动 | 新行号 | 说明 |
|---|---|---|
| `boot` 判定（BOOT_COMPLETED / LOCKED_BOOT_COMPLETED） | L39-40 | 只有真开机才排 7 连发 |
| 白名单新增 `ACTION_DATE_CHANGED`、`ACTION_MY_PACKAGE_REPLACED` | L46-47 | 跨天 0 点、本 App 被覆盖安装 |
| `scheduleBootRetries()` 移到 `if (boot)` 内 | L57-60 | 解锁/时间变化/更新只 `start()`（`onStartCommand` 会强制重申一次），不再每次多打 7 次 |
| 整个 onReceive 包 try/catch | L51-63 | 早期广播（LOCKED_BOOT_COMPLETED）读 prefs 可能抛异常，避免接收器崩 |

### 3.4 `app/src/main/AndroidManifest.xml`（259 → 261 行）

| 改动 | 新行号 | 说明 |
|---|---|---|
| `LampBootReceiver` intent-filter 增 `android.intent.action.DATE_CHANGED`、`android.intent.action.MY_PACKAGE_REPLACED` | L105-106 | 仅这两行 + 注释（L94-95）；**没有**加 `LOCKED_BOOT_COMPLETED`（该广播在用户解锁前到，本 App 非 direct-boot aware，读 SharedPreferences 会抛 `IllegalStateException`，加进去反而可能崩接收器；代码里那条分支保留为死分支，由 try/catch 兜住） |
| 其余 | — | 权限、组件、exported 全部未动 |

---

## 4. 验证（VPS 实跑）

```
$ cd /root/aion_morning_20261223
$ JAVA_HOME=/usr/lib/jvm/java-17-openjdk-arm64 ./gradlew :app:assembleRelease :app:lintRelease --offline
BUILD SUCCESSFUL in 1m            （首次：编译 + 打包 + lint 分析；复跑 2s 全 UP-TO-DATE）
> Task :app:lintRelease
$ tail -1 app/build/reports/lint-results-release.txt
0 errors, 333 warnings             （xml 里 severity 统计：333 Warning / 0 Error；无一条指向 daynight）
$ unzip -p app/build/outputs/apk/release/app-release-unsigned.apk "classes*.dex" | strings | rg -c "amapAppeared|resolveNight divergence|package receiver registered"
3                                  （新代码确实进了 release APK）
$ python3 scripts/run_regressions.py
TOTAL passed=52 failed=0 scope=HOST_STUB_FULL_PRODUCTION_CLASSES_NOT_ANDROID
JAVA_EXIT 0
SOURCE_HASH_UNCHANGED True
HOST_REGRESSIONS_PASS (not Android UID/system/car acceptance)
```

产物：`app/build/outputs/apk/release/app-release-unsigned.apk`（3,291,081 B，22:11）。**未装车、未推 GitHub、未改 versionCode/versionName。**

---

## 5. 未做项 / 残留风险 / 不确定项

**残留风险（本次不修，如实记录）**

- **R1（S5）**：服务被「强行停止」或被第三方清理工具 force-stop 后，Android 不会自己拉起（`START_STICKY` 只对「被杀」有效）。要覆盖得加 `JobScheduler`/`AlarmManager` 看门狗，属于新增保活机制，超出本次最小改动。车机上已在 `d_services.txt` 看到服务常驻前台（`isForeground=true`），短期风险低。
- **R2（S4）**：语义副作用——系统 `ui_night_mode` 不变时，用户在高德 App 内手动改的昼夜会被我们每 15s 按回系统值（改前是 60s）。这是「跟随系统」的必然结果；若用户要「高德里能自己选」，需要加 UI 开关让本模块可关（`DayNightController.setAutoFollowEnabled` 已有，缺入口）。
- **R3（S1）**：`core/BootReceiver` L35 与 `LampBootReceiver` L57-60 都会在 BOOT_COMPLETED 排 7 连发 → 开机头 2 分钟最多 14 次（+服务首发的 1 次）。本次按任务约束**不改 core 模块**，所以保留双份；若要清理，删 `core/BootReceiver` L33-38 那一段即可（一行级改动，留待后续）。

**不确定 / 待实车验证（本次只有主机侧证据，没有车机）**

1. `ActivityManager.getRunningAppProcesses()` 在实车（Android 9，本 App `sharedUserId=android.uid.system`，日志里进程 `com.aion.assistant/1000`）是否返回全量进程列表 —— 只有返回全量时才走得到「高德出现即补发」的主路径；否则退化到 `/proc/<pid>/cmdline` 扫描（system_app 域读 `/proc/*/cmdline` 的 SELinux 权限同样未在实车验证）。两条路都失败时只退化为「没有 amapAppeared 事件」，周期 15s 重申仍在，功能不倒退。
2. 新增的 `amapAppeared` / `source=` / `divergence` 日志是否在实车按预期出现（验证方法：`logcat -s DayNightController LampObserverService LampBootReceiver`）。
3. `DATE_CHANGED`、`MY_PACKAGE_REPLACED` 在实车 ROM 上是否真送到 `LampBootReceiver`（前者在 Android 8+ 的隐式广播豁免名单里，后者是显式发给本 App；均属文档结论，未实车确认）。
4. PACKAGE_ADDED/REPLACED 动态 receiver 是否收到（依赖服务进程活着；服务在跑时按 Android 机制必到，但未实车验证）。
5. **今早「高德停在夜间未切回白天」的根因仍未定**：本次只做到「下次出现时日志里能看出是 setting 还是 uiMode 决定的、两者是否打架」（`source=` + `divergence` W）。如果实车复现，请抓 `DayNightController` 的 `isSystemNight:` 行 —— 若显示 `ui_night_mode=2` 而当时是白天，说明是车机自己的 `ui_night_mode` 没翻（系统侧问题，助手只是忠实转发）；若显示 `ui_night_mode=-1 … source=uiMode/time`，才是我方兜底逻辑的问题。
6. 15s 重申（亮屏时约 4 次/分钟广播 + 4 次 `isSystemNight` 日志）对车机功耗/日志量的影响未实测；如需回退只改 `LampObserverService` L49/L51/L61 三个常量即可。

**明确没做的事**

- 没改版本号（仍 `versionCode 70` / `versionName 0.5.20`）；没装车；没推 GitHub；没改 `core/BootReceiver`、`MainActivity`、`ThemeManager`、`AionWallpaperService`（`isSystemNight` 签名不变，调用方零改动）。
- 没写任何厂商属性读取（`persist.sv.brightness.day/night` 无实车证据，见 §1.3）。
- 没加「按时间强行翻昼夜」的逻辑（只在双源都失效时兜底）。

**回滚方式**：`cp -a /root/taskb_backup_20261224/daynight/*.java app/src/main/java/com/aion/assistant/daynight/ && cp -a /root/taskb_backup_20261224/AndroidManifest.xml app/src/main/AndroidManifest.xml`。
