# Aion Assistant — 开源埃安车机助手（V1.0 README 草案）

> 原车太封闭，啥都不让调。这个助手把该还给车主的控制权还回来。

![主界面](screenshots/v1_todo_main.png)
<!-- 配色定版后重截：主界面全景 -->

## 它解决三件事

1. **自己开 ADB、自己装 App**：免授权文件、免服务器、免 root，开关一点打开 ADB。
2. **把原车不让调的调回来**：显示调优、亮度档位、车机壁纸（日/夜双壁纸）、日行灯、昼夜跟随高德。
3. **管住预装 App**：自启管理（开机问候/乱推送可禁）、应用/权限/后台管理，关键系统应用有保护不误杀。

## 车友最常用的五项

| 功能 | 一句话 |
|---|---|
| ADB 开关 | 写系统设置开/关 ADB，写后读回校验，失败明确报错 |
| 应用管理 | 列表/详情、强停、清数据、停用、卸载 |
| 自启管理 | 精准禁用自启触发项并强停生效，一键恢复原始状态 |
| 悬浮返回键 | 桌面常驻、好找好点，长按出菜单（大小/行为/贴边） |
| 昼夜跟随高德 | 跟随车机昼夜发高德标准广播，开机/解锁/校时自动补发 |

其它功能：显示调优、车机壁纸、本地 HTTP 文件管理（PIN+白名单+开关默认关）、权限/后台管理、三主题、系统工具/信息、媒体监听、日行灯（部分车型）。Shell 终端与开机任务为进阶功能，普通车友可忽略。本地商店入口保留、清单未开放，不分发第三方 APK。

![自启管理](screenshots/v1_todo_autostart.png)
![悬浮返回键](screenshots/v1_todo_floating.png)
![显示调优](screenshots/v1_todo_display.png)
<!-- 待补截图，见 SCREENSHOTS_V1.md -->

## 适用车型

2021 款埃安 S Plus（G6SA_r8a7796 / Android 8.1）。其它车型/年款未验证，装前先确认，不要默认通用。

## 原理透明

- platform 签名系统应用（`sharedUserId=android.uid.system`，uid 1000），调用 Android 标准系统 API：写 `Settings.Global.ADB_ENABLED` 开 ADB，AOSP `UsbDeviceManager` 监听并启动 adbd。
- 自启管理枚举 broadcast receiver 精准禁用；后台管理反射 `forceStopPackage` 并有核心服务白名单；昼夜跟随读 `ui_night_mode` 发高德标准广播。
- 开源、原生 Java、无第三方依赖（仅 appcompat+material）；签名密钥不入库，CI Secrets 注入；不含任何第三方反编译代码、so、资源、密钥或服务器端点；不做 root/系统组件替换。

## 安装

见 [图文安装教程](INSTALL.md)。一句话版（已有 ADB 通道时）：

```bash
adb install -r app-release-signed.apk
adb shell dumpsys package com.aion.assistant | grep userId   # 应为 userId=1000
```

> 首次安装通道的图文步骤待实车确认补齐；在此之前请勿按网传方法乱试。

## 构建与许可

构建见 [BUILD.md](BUILD.md)。Apache License 2.0。
