# AionAssistant 安装教程（V1.0 草案）

> 面向普通车友。配色定版与实车验证完成后补真实截图；标「待实车确认」的步骤请勿当作已验证结论照做。

## 先看清：适用范围与前提

- 适用：2021 款埃安 S Plus 车机（G6SA_r8a7796 / Android 8.1）。其它车型/年款**未验证**，不要默认能装。
- 本 App 是 platform 签名的系统应用（`sharedUserId=android.uid.system`，uid 1000），不依赖授权文件、服务器或 root 来开 ADB。
- **首次安装的前提（重要缺口，2026-12-22 实车补充）**：装上之后它能自己开 ADB，但第一次把 APK 装进车机仍需要一条已有的安装通道。实车确认：车机没有 U 盘安装、文件管理器、浏览器下载这三类常见入口，插 U 盘/传文件到车机都装不了。当前能写进公开教程的已验证路径只有 `adb install -r`（需要电脑 + 车机已开启 ADB/开发者模式）；另一条内部实测过的首次安装通道步骤较复杂、公开写法待维护者拍板，本草案不编造、不提前公开。工程模式/SOTA 等入口未落地验证，不要照网上其它车型的方法乱试。在补齐前，本教程适合已能连上车机 ADB 的车友升级/重装；首次安装通道是 V1.0 交付版的头号卡点，见 `V1_ROADMAP.md`。

## 准备

1. 从 GitHub Release 下载签名版 APK（`app-release-signed.apk`），不要用未签名包。
2. 电脑装好 Android platform-tools（`adb` 命令可用）。
3. 车辆停稳、挂 P 挡；安装全程不要断电/熄火重启车机。

![准备：Release 下载页](screenshots/v1_todo_release_download.png)
<!-- 待补截图：Release 页 + APK 文件名 -->

## 安装（已有 ADB 通道时）

```bash
adb devices
adb install -r app-release-signed.apk
```

- `adb devices` 应能看到车机设备且状态为 `device`；若为 `unauthorized`/`offline`，先解决连接再装。
- `-r` 为覆盖安装，升级时保留数据。

![安装命令输出](screenshots/v1_todo_adb_install.png)
<!-- 待补截图：adb install 成功输出（隐去个人信息） -->

## 验证装对了

```bash
adb shell dumpsys package com.aion.assistant | grep userId
```

应显示 `userId=1000`。不是 1000 说明没以系统身份装上，ADB 开关等功能可能无效，不要继续乱试，先看排查表。

车机上打开 AionAssistant，确认：

1. 主界面能打开，ADB 状态显示正常（首次打开会自动开一次 ADB）。
2. 点 ADB 开关关/开一次，状态能读回变化（写后读回校验，不一致会明确报错）。
3. 悬浮返回键能开启并在桌面可见、点击能返回。
4. 自启管理能列出应用；先别急着禁关键系统应用。

![主界面](screenshots/v1_todo_main.png)
<!-- 待补截图：配色定版后主界面 -->

## 常见卡点排查表

| 现象 | 可能原因 | 处理 |
|---|---|---|
| `INSTALL_FAILED_SHARED_USER_INCOMPATIBLE` | 车机 ROM 不是 test-keys，或签名与 ROM 不匹配 | 停下，不要强装；确认车型/年款与 ROM 版本，反馈给维护者 |
| `adb devices` 看不到车机 | ADB 未开/连接方式不对/线或网络问题 | 先确认连接通道；首次安装通道待实车确认补齐 |
| `unauthorized` | 车机端未授权该电脑 | 在车机弹窗点允许（待实车确认弹窗形态） |
| 装上但 userId 不是 1000 | 不是 platform 签名包或安装方式不对 | 换 Release 签名包重装；仍不对则反馈 |
| ADB 开关报错/读回不一致 | 系统设置写入被拒 | 截图报错与版本号反馈，不要反复开关 |
| 禁自启后应用打不开 | 强停后处于 stopped 状态 | 在自启管理重新允许（会自动解除强停）；清不掉时按提示手动打开一次该应用 |
| 昼夜没跟随高德 | 广播未达/高德版本差异 | 记录车机昼夜切换时间与高德表现反馈；该项实车验证中 |

## 卸载与恢复

```bash
adb uninstall com.aion.assistant
```

- 卸载前建议：自启管理点「一键恢复」还原原始状态；壁纸功能关闭以还原原车壁纸；悬浮键关闭。
- 卸载后 ADB 状态以车机系统为准；如需关闭 ADB，在卸载前先在 App 内关一次并验证（待实车确认卸载后状态）。
- 关键系统应用在 App 内禁止操作；不要用其它工具强停车机核心服务，可能导致软重启。

## 反馈时请带上

车型/年款、车机系统版本、AionAssistant 版本、卡在哪一步、完整报错截图。不要发任何授权文件、密钥或账号密码。
