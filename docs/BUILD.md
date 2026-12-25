# AionAssistant 构建文档

## 环境

- Android SDK：由 `ANDROID_HOME` 指向本机 SDK 目录
  - platform：`android-31`（与项目 `compileSdk` 一致）
  - build-tools：`30.0.3`（与发布 CI 安装的版本一致）
- JDK：17
- Gradle Wrapper：项目自带 `./gradlew`（7.6.4）

## 编译

从仓库根目录运行：

```bash
./gradlew --no-daemon assembleRelease lintRelease
```

未签名产物：`app/build/outputs/apk/release/app-release-unsigned.apk`。

## 签名（platform 签名 system app）

本项目 `sharedUserId=android.uid.system`，属于 platform 签名的 system app，**签名密钥不入库**。

编译得到未签名 APK 后，用 AOSP platform key 签名：

```bash
apksigner sign \
  --key platform.pk8 \
  --cert platform.x509.pem \
  --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled false \
  --out app-release-signed.apk \
  app/build/outputs/apk/release/app-release-unsigned.apk
apksigner verify --verbose --print-certs app-release-signed.apk
```

v1/v2 开启、v3 关闭，与发布 CI 一致。签名必须匹配目标 ROM，未签名产物不得安装到车机。

## 安装到车机

- 车机系统必须是 `test-keys` 版本，且所用 platform key 与 APK 签名密钥匹配，否则 `sharedUserId=android.uid.system` 安装会被拒绝（`INSTALL_FAILED_SHARED_USER_INCOMPATIBLE`）。
- 调试：`adb install -r app-release-signed.apk`（`-r` 覆盖安装）。
- 系统内置（推荐）：把签名后的 APK 放到系统镜像 `/system/priv-app/AionAssistant/` 并设权限 `0644`，随系统安装，避免运行时签名不匹配问题。

## 测试环境

- VPS 上的 redroid81 容器：`127.0.0.1:5559`（`adb connect 127.0.0.1:5559`）。

## 内置应用数据

- `app/src/main/res/raw/apps.json`：离线应用清单（当前为空 `{"apps": []}`，保留商店入口，不分发第三方 APK）。
- 源 TSV 仅 4 列（序号、名称、版本、下载 URL），无分类 / 描述 / 图标字段，JSON 中 `category`、`description`、`icon` 为空字符串。
