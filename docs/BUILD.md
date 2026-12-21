# AionAssistant 构建文档

## 环境

- Android SDK：`/opt/android-sdk`（VPS 上）
  - platform：`android-28`
  - build-tools：`30.0.3`
- JDK：17
-  Gradle Wrapper：项目自带 `./gradlew`

## 编译

```bash
cd /var/minis/workspace/AionAssistant
./gradlew assembleRelease
```

产物位于 `app/build/outputs/apk/release/`。

## 签名（platform 签名 system app）

本项目 `sharedUserId=android.uid.system`，属于 platform 签名的 system app，**签名密钥不入库**。

编译得到未签名 APK 后，用 AOSP platform key 签名：

```bash
apksigner sign \
  --key platform.pk8 \
  --cert platform.x509.pem \
  --v1 true --v2 true --v3 false \
  app-release-unsigned.apk
```

说明：platform testkey 为 `md5WithRSA`，不兼容 v3 签名方案，故 `--v3 false`。

## 安装到车机

- 车机系统必须是 `test-keys` 版本，且所用 platform key 与 APK 签名密钥匹配，否则 `sharedUserId=android.uid.system` 安装会被拒绝（`INSTALL_FAILED_SHARED_USER_INCOMPATIBLE`）。
- 调试：`adb install -r app-release-signed.apk`（`-r` 覆盖安装）。
- 系统内置（推荐）：把签名后的 APK 放到系统镜像 `/system/priv-app/AionAssistant/` 并设权限 `0644`，随系统安装，避免运行时签名不匹配问题。

## 测试环境

- VPS 上的 redroid81 容器：`127.0.0.1:5559`（`adb connect 127.0.0.1:5559`）。

## 内置应用数据

- `app/src/main/res/raw/apps.json`：离线应用清单（当前为空 `{"apps": []}`，保留商店入口，不分发第三方 APK）。
- 源 TSV 仅 4 列（序号、名称、版本、下载 URL），无分类 / 描述 / 图标字段，JSON 中 `category`、`description`、`icon` 为空字符串。
