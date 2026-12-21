# 构建文档

## 环境

- Android SDK（platform `android-28`，build-tools `30.0.3`）
- JDK 17
- Gradle Wrapper：项目自带 `./gradlew`（Gradle 7.6.4，AGP 7.4.2）

## 编译

```bash
./gradlew assembleRelease
```

产物：`app/build/outputs/apk/release/app-release-unsigned.apk`

## 签名（platform 签名 system app）

本项目声明 `sharedUserId=android.uid.system`，属于 platform 签名的 system app，**签名密钥不入库**。
用 AOSP platform key 对未签名 APK 签名：

```bash
apksigner sign \
  --key platform.pk8 \
  --cert platform.x509.pem \
  --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled false \
  --out app-release-signed.apk \
  app/build/outputs/apk/release/app-release-unsigned.apk
```

说明：AOSP 的 platform testkey 是 md5WithRSA 证书，不兼容 v3 签名方案，故 `--v3-signing-enabled false`。

## 安装到车机

- 车机系统必须是 `test-keys` 版本，且 APK 签名所用的 platform key 被车机信任，否则 `sharedUserId=android.uid.system`
  会安装失败（`INSTALL_FAILED_SHARED_USER_INCOMPATIBLE`）。
- 调试：`adb install -r app-release-signed.apk`。
- 系统内置（可选）：把签名后的 APK 放到 `/system/priv-app/AionAssistant/` 并设权限 `0644`，随系统安装。

## 验证

```bash
adb shell dumpsys package com.aion.assistant | grep -E 'userId=|sharedUser'
# 期望：userId=1000 / sharedUser=android.uid.system/1000
```

## 内置应用数据

- `app/src/main/res/raw/apps.json`：离线应用清单（159 条，名称 / 版本 / 下载 URL）。
  源数据仅 4 列（序号、名称、版本、下载 URL），JSON 中 `category`、`description`、`icon` 为空字符串。
