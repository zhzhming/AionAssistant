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
zipalign -f -p 4 \
  app/build/outputs/apk/release/app-release-unsigned.apk \
  app-release-aligned.apk

apksigner sign \
  --key platform.pk8 \
  --cert platform.x509.pem \
  --v1-signing-enabled false \
  --v2-signing-enabled true \
  --v3-signing-enabled false \
  --v4-signing-enabled false \
  --out app-release-signed.apk \
  app-release-aligned.apk

apksigner verify --min-sdk-version 27 --max-sdk-version 27 --verbose --print-certs app-release-signed.apk
```

仅启用 v2 签名（关闭 v1/v3/v4），与发布脚本 `scripts/build_release.py` 和发布门禁保持一致。签名必须匹配目标 ROM，未签名产物不得安装到车机。

## 安装到车机

- 车机系统必须是 `test-keys` 版本，且所用 platform key 与 APK 签名密钥匹配，否则 `sharedUserId=android.uid.system` 安装会被拒绝（`INSTALL_FAILED_SHARED_USER_INCOMPATIBLE`）。
- 调试：`adb install -r app-release-signed.apk`（`-r` 覆盖安装，保留数据）。
- 系统内置（可选）：把签名后的 APK 放到系统镜像 `/system/priv-app/AionAssistant/` 并设权限 `0644`。

## 内置应用数据

- `app/src/main/res/raw/apps.json`：1.0 预留离线清单（当前为空 `{"apps": []}`，保留商店框架，不分发第三方 APK）。
- 后续接入应用条目时必须使用 HTTPS 下载链接并附带 64 位 SHA-256 校验值。
