# Aion Assistant — 开源埃安车机助手

> 让每位车友都能自己开 ADB、自己装 App。
> 从零编写的原生 Android App，Apple 风格 UI，开源。

## 状态

**框架阶段（v0.1.0）** — 项目骨架已建立，核心 ADB 开关逻辑已实现，其余模块为占位。

## 背景

21 款埃安 S Plus 车机默认关闭 ADB，官方开启需要"授权文件"（德赛西威工程模式二维码验证），广大车友拿不到。本项目通过 platform 签名的 system app 直接调用 Android 系统标准开关打开 ADB，不依赖授权文件、不依赖服务器、不依赖 root。

## 核心机制（已实测研判）

- **开 ADB**：platform 签 system app（uid1000）写 `Settings.Global.ADB_ENABLED=1`。不需 root/授权文件/服务器。
- **昼夜跟随**：读车灯状态 → 发高德标准广播 `AUTONAVI_STANDARD_BROADCAST_RECV`（KEY_TYPE=10048，0自动/1日间/2夜间）。
- **本地商店**：内置 159 条 URL + PackageInstaller 会话安装，免劫持。

## 技术栈

- 原生 Android（**选型：Kotlin**；当前骨架的少量类先用 Java 占位以便快速验证 ADB 核心逻辑，Gradle 已支持 Kotlin 混编，后续模块迁 Kotlin），minSdk 24（车机 8.1/API 27 兼容）
- 编译：Gradle 7.6.4 + AGP 7.4.2（JDK 17）
- 签名：AOSP platform testkey（**密钥不入库**）

## 目录结构

```
app/src/main/java/com/aion/assistant/
├── core/       权限、ADB 开关、开机保活
├── daynight/   昼夜跟随（占位）
├── store/      本地商店（占位）
├── ui/         界面
└── settings/   偏好设置
```

## 构建

签名密钥不随仓库分发。构建需自备与车机 ROM 匹配的 platform key：

```bash
./gradlew assembleRelease
# 用 apksigner 以 platform.pk8 / platform.x509.pem 签名
```

详见 `docs/BUILD.md`（待补）。

## 开源边界

本仓库只包含本项目原创代码与通用机制知识，**不含**任何清风助手的反编译代码、so、资源或私有密钥。

## License

Apache License 2.0 — 见 [LICENSE](LICENSE)。
