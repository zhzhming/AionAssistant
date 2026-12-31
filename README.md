# Aion Assistant — 开源埃安车机助手

> 让每位车友都能自己开 ADB、自己装 App。
> 从零编写的原生 Android App，开源。

当前源码：**v0.5.48（98）1.0-rc1 候选版**，待实车验收。见 [1.0 路线与验收标准](docs/STABILITY_ROADMAP.md)。正式制品以 [Releases](https://github.com/zhzhming/AionAssistant/releases) 为准。

- **1.0-rc1 重点整改**：完全独立化（零第三方商店源与残留依赖）；断电跨开机自动恢复 Shell/开机任务/后台清理/显示写入锁（仍绝不自动重放中断命令），支持手动一键「解除锁定」；全局沉浸紧急出口（悬浮球与「全部关闭并恢复」）不再受设置隔离阻断；首次安装改为弹窗确认是否开启 ADB；Shell 终端首次执行增加高权限提示；局域网文件服务改为单 IP 防爆破（不因其他设备输错锁死车主）并展示全部候选地址；02 应用管理独立后台扫描队列消除卡顿；商店保留 1.0 独立预留模块（强制 HTTPS + SHA-256 校验）。
- 首页只在顶部光晕可能可见的区域绘制第二层。API 27 模拟器上可[复测像素和绘制面积](tests/home-glass/README.md)，尚无实车帧率结论。
- 布局文字集中为字符串资源，首页、开关与悬浮球复用绘制对象。驻车只读验收见 [采样说明](docs/parked-sample.md)，不自动连接车机。
- 系统工具 → 网络诊断：进入页面或点「重新检查」时读取默认网络、Android 联网验证及代理状态。只读，不请求外部网址，不保存或显示代理地址。

![v0.4.2 历史截图](docs/screenshots/main_car_v0.4.2.png)

> 上图仅供历史参考，不代表当前界面。

## 这是什么

21 款埃安 S Plus 车机（G6SA_r8a7796 / Android 8.1）默认关闭 ADB，官方开启需要「授权文件」，普通车友拿不到。
本项目是一个 **platform 签名的系统应用（uid 1000）**，直接调用 Android 标准系统 API 打开 ADB、管理应用与系统设置，
**不依赖授权文件、不依赖服务器、不依赖 root**。

## 功能

### 系统控制

| 功能 | 说明 |
|---|---|
| **ADB 开关** | 写 `Settings.Global.ADB_ENABLED=1` 打开/关闭 ADB（免授权文件），写后读回校验、不一致明确报错；首次打开弹窗征求确认，不再静默开启 |
| **系统工具** | 内存快照、动画速度三档、网络诊断、屏幕信息；清后台见「后台管理」 |
| **系统信息** | 设备/系统/ABI/存储等概览 |
| **媒体监听** | 读取当前正在播放（歌名/歌手/进度），NotificationListenerService + MediaSession |
| **悬浮返回键** | 右侧玻璃悬浮球，点击注入 BACK；**长按弹出功能菜单**：大小（小/中/大）、点击行为（返回/HOME/关闭）、贴边（左/右）、隐藏、紧急关闭全局沉浸 |
| **显示调优** | 沉浸模式双开关（本 App 沉浸只在本助手内全屏；全局沉浸所有 App 隐藏系统栏、助手自身除外，默认关带风险提示，悬浮球长按与「全部关闭并恢复」走紧急出口永不被锁定）、旋转锁定、熄屏时间五档；亮度由原车系统调节 |
| **车机壁纸** | 替换系统动态壁纸组件实现自定义壁纸：静态图/MP4、日/夜双壁纸、焦点+缩放裁剪、开机重挂、关闭时还原原车 Kanzi 壁纸；内置文件浏览器 + 6 张无版权内置壁纸（不依赖文件管理器） |
| **日行灯** | 通过车机自带车辆信息服务（`svcarinfo`）开关日行灯（仅部分车型支持；无此服务时显示未连接，不会崩） |

### 应用

| 功能 | 说明 |
|---|---|
| **应用管理** | 已装应用列表/详情、强制停止、清除数据、停用/启用、卸载；关键系统应用禁止操作；区分已卸载应用与核心保护提示 |
| **本地商店** | **1.0 预留模块**（内置清单为空，暂未接入在线软件源），已内置 HTTPS + SHA-256 完整性校验与 PackageInstaller 安装框架 |
| **权限管理** | 运行时权限授予/撤销 + AppOps（区分已授予/未授予/无法读取）；每项权限带白话解释；116 条 App 中文说明 |
| **自启管理** | 枚举开机及唤醒/校时类 receiver 精准禁用，禁用后强停该应用立即生效，重新允许/一键恢复时解除强停状态 + `AtomicFile` 原子快照 + 一键恢复；94 条 App 中文说明 |
| **后台管理** | 运行中 App 列表 + 勾选一键清理（反射 `forceStopPackage`，回退 `killBackgroundProcesses`）；核心服务白名单保护，清理完成后自动刷新列表 |

### 主题与外观

| 功能 | 说明 |
|---|---|
| **Gnoix 单主题** | 侧栏「昼夜」可选择自动跟随车机、首选浅色或首选深色 |

### 任务与终端

| 功能 | 说明 |
|---|---|
| **开机任务** | 开机（`BOOT_COMPLETED` / `QUICKBOOT_POWERON` / `USER_UNLOCKED`）执行自定义 Shell 命令；按开机周期防重复且跨重启自动解除旧锁定；总时长预算保护 |
| **Shell 终端** | 直接执行 Shell 命令并显示输出；首次执行弹出高权限风险提示；支持手动解除异常锁定 |

### 后台

| 功能 | 说明 |
|---|---|
| **昼夜跟随** | 读系统昼夜状态（`ui_night_mode`），发高德标准广播 `AUTONAVI_STANDARD_BROADCAST_RECV`（`KEY_TYPE=10048`，`EXTRA_DAY_NIGHT_MODE` 1 日间 / 2 夜间）；开机安排 0/3/8/15/30/60/120 秒补发；解锁、校时等事件按系统投递唤起监听服务；支持亮屏重申、进程出现检测和周期校正，兼容备用包名 `amapautp` |

## 工作原理（摘要）

- **开 ADB**：platform 签名 + `sharedUserId=android.uid.system`（uid 1000）+ `WRITE_SECURE_SETTINGS`，写 `Settings.Global.ADB_ENABLED=1`；AOSP 的 `UsbDeviceManager` 监听该设置项并启动 adbd。无需 root / 授权文件 / 服务器。
- **车机壁纸**：反射 `WallpaperManager.setWallpaperComponent(ComponentName)` 切换系统动态壁纸组件；切换前备份原组件，关闭时还原；主/Alt 两个服务互换强制系统重绑。
- **权限管理**：`grantRuntimePermission` / `revokeRuntimePermission` + `AppOpsManager.setMode`（隐藏 API 走反射）。
- **自启管理**：`queryBroadcastReceivers(MATCH_DISABLED_COMPONENTS)` 枚举 + `setComponentEnabledSetting` 精准禁用 receiver + `AtomicFile` 原子落盘原始快照。
- **后台管理**：`ActivityManager.forceStopPackage(String)` 反射（uid 1000） + `killBackgroundProcesses` 回退 + 白名单。
- **显示调优**：`Settings.Global/Secure/System` 标准键（`policy_control`、`user_rotation`、`screen_off_timeout`）。
- **昼夜跟随**：`Configuration.uiMode` / `Settings.Secure.ui_night_mode` → 高德广播。

## 技术栈

- 原生 Android（Java），无第三方依赖（仅 androidx.appcompat + material）
- minSdk 24 / targetSdk 28 / compileSdk 31（车机 8.1 / API 27）
- Gradle 7.6.4 + AGP 7.4.2（JDK 17）
- 签名：AOSP platform testkey（**仅 v2 签名**，**密钥不入库**）

## 目录结构

```
app/src/main/java/com/aion/assistant/
├── core/       AdbController, BootReceiver, SafetyPolicy
├── daynight/   DayNightController, LampObserverService, LampBootReceiver
├── store/      StoreRepository, AppInstaller, AppInfo（1.0 预留模块）
├── apps/       AppManager, InstalledApp
├── boottask/   BootTask, BootTaskStore, BootTaskExecutor, BootTaskReceiver, TaskRunManager, OwnedShell
├── fileshare/  FileShareServer, FileShareService, FileSharePrefs
├── tools/      SystemTools
├── media/      MediaMonitor, MediaMonitorService, MediaInfo
├── backkey/    BackKey, BackKeyService, BackKeyPrefs
├── display/    DisplayController
├── perms/      PermController
├── autostart/  AutoStartManager
├── drl/        DrlController
├── wallpaper/  WallpaperController, AionWallpaperService, WallpaperPrefs, WallpaperBootReceiver, LatestImageLoader
├── taskmgr/    TaskManager
└── ui/         MainActivity, ImmersiveBaseActivity, 各功能 Activity
```

## 构建

本地构建（仅 v2 签名，与发布门禁一致）：

```bash
./gradlew --no-daemon :app:assembleRelease :app:lintRelease
# 未签名产物：app/build/outputs/apk/release/app-release-unsigned.apk

zipalign -f -p 4 app/build/outputs/apk/release/app-release-unsigned.apk app-release-aligned.apk

apksigner sign \
  --key platform.pk8 --cert platform.x509.pem \
  --v1-signing-enabled false --v2-signing-enabled true \
  --v3-signing-enabled false --v4-signing-enabled false \
  --out app-release-signed.apk app-release-aligned.apk
```

详见 [docs/BUILD.md](docs/BUILD.md)。

**CI 与发布**：`verify.yml` 验证源码、回归和 Lint，不签名。`release.yml` 不会因推标签而运行；仅在授权后手动核对既有标签、批准提交及草稿中已验收的唯一签名 APK，再公开同一文件并回读摘要。详见[发布流程](docs/RELEASE_PROCESS.md)。

> ⚠️ 需要与你车机 ROM 匹配的 platform key（车机为 `test-keys` 且信任该证书），否则 `sharedUserId=android.uid.system` 会安装失败（`INSTALL_FAILED_SHARED_USER_INCOMPATIBLE`）。密钥绝不入库。

## 安装

```bash
adb install -r app-release-signed.apk
```

装好后确认是系统 uid：`dumpsys package com.aion.assistant | grep userId` → 应为 `userId=1000`。

## 使用风险

- 本助手使用 ROM 匹配的 platform 签名及系统 UID。终端命令以应用身份运行，能力受目标 ROM 权限及 SELinux 约束，并非 root。不要在不可信人员可操作的车机上开放终端，也不要执行来源不明的命令。
- 首次启动弹窗询问是否开启 ADB（默认不静默开启）。使用后可随时关闭；不要把 ADB 暴露到不可信网络。ROM 若信任公开的测试签名，签名不能证明 APK 来自本项目。
- 文件服务是局域网明文 HTTP，PIN 不加密传输。只在个人手机热点或可信车内局域网临时开启，使用后停止服务。
- 本地商店为 1.0 预留模块（当前无上架内容）；后续接入外部源时强制要求 HTTPS 及 SHA-256 校验。

## 开源边界

- 本仓库只包含本项目原创代码、公开 Android API 用法与通用机制知识。
- **不含**任何第三方 App 的反编译代码、so、资源、私有密钥或服务器端点。
- 不做 root / 系统组件替换 / 无鉴权网络服务。
- 内置应用清单 `app/src/main/res/raw/apps.json` 当前为空（保留 1.0 商店模块，不分发第三方 APK）。

## License

Apache License 2.0 — 见 [LICENSE](LICENSE)。
