# AionAssistant 发布流程

> 适用范围：车机（Android 8.1 / API 27）上的 AionAssistant system app。
> 本流程自 v0.5.17（versionCode 67）起固化。打包脚本：`scripts/build_release.py`。

## 1. 构建环境

| 项目 | 值 |
| --- | --- |
| VPS 工作区（权威树） | `/root/aion_morning_20261223`，分支 `fix/audit-20261223-morning` |
| JDK | `JAVA_HOME=/usr/lib/jvm/java-17-openjdk-arm64` |
| Android SDK | `ANDROID_HOME=/opt/android-sdk`，build-tools `30.0.3`（`zipalign`、`apksigner`、`aapt`） |
| Gradle | 项目自带 wrapper（`gradle-7.6.4`），AGP `7.4.2`；始终用 `./gradlew --no-daemon` |
| 回归脚本 | `scripts/run_regressions.py`（host-JVM / 框架桩 / 回环 socket，不是车机验收） |
| Python | 3.11，仅标准库 |
| 构建目录 | `/root/aion_build_<versionName>/proj`（独立副本，权威树从不参与构建） |
| 构建命令 | `./gradlew :app:assembleRelease :app:lintRelease` |
| 耗时参考 | 构建约 3–5 分钟，回归约 1–3 分钟（ARM VPS） |

权威树中 `app/build.gradle` 的版本号是"上一个已打包的版本"，不是即将打包的版本。打包脚本用 `--bump-version` 在构建副本里递增，不回写权威树。

## 2. 版本号规则

- `versionCode`：整数，每次打包 **加 1**。车机用 `adb install -r` 覆盖升级时，要求新包的 `versionCode` **大于等于** 已安装版本，否则安装失败（`INSTALL_FAILED_VERSION_DOWNGRADE`）。
- `versionName`：`主.次.修订` 三段，每次打包 **末段加 1**（`0.5.17` → `0.5.18`）。
- 两者由脚本同步递增；不要手工只改其中一个。
- 已用版本：v0.5.15 = 66（已验收基线，`ba013d1`），v0.5.17 = 67（2026-12-24 装车包，含未验收整改代码）。**下一个包应为 68 / 0.5.18**。
- 装车包必须先同步到 GitHub 开发分支并记录提交号，再打包；提交号写进发布记录。

## 3. 签名方式

- 包类型：platform 签名的 system app，`AndroidManifest.xml` 根元素带 `android:sharedUserId="android.uid.system"`。
- 签名材料：`/root/kmod/testkey/platform.pk8`（私钥）和 `/root/kmod/testkey/platform.x509.pem`（证书）。
  - 只允许脚本按路径引用；**不读取、不复制、不上传**其内容，不放进仓库，不写进日志。
  - 仓库 `.gitignore` 已排除 `*.pk8`、`*.x509.pem`、`*.jks`、`*.keystore`、`signing/`。
- 签名步骤（脚本自动执行）：
  1. `zipalign -f -p 4 <unsigned> <aligned>`
  2. `apksigner sign --key platform.pk8 --cert platform.x509.pem --v1-signing-enabled false --v2-signing-enabled true --v3-signing-enabled false --v4-signing-enabled false --out <signed> <aligned>`
  3. `apksigner verify --verbose --print-certs <signed>`，要求输出 `Verified using v2 scheme (APK Signature Scheme v2): true`，并记录 `Signer #1 certificate SHA-256 digest` 到 `candidate.json`。
  4. `aapt dump badging <signed>` 读出包名、versionCode、versionName，必须与预期一致，否则中止。
- 只用 v2 签名（车机 8.1 支持 v2；v1 会引入 JAR 清单，v3/v4 无需）。证书 SHA256 是公开信息，可写入文档和报告。
- 换签名证书等于换身份：车机上必须先卸载旧包才能装新签名的包，而卸载会丢失应用数据。除非明确决定迁移，否则不要更换签名材料。

## 4. 输出位置

每次打包输出到 `/root/aion_build_<versionName>/`：

| 文件 | 说明 |
| --- | --- |
| `AionAssistant.apk` | 已签名正式包（zipalign + testkey v2） |
| `AionAssistant.apk.idsig` | apksigner 产生的 v4 签名旁路文件，可忽略 |
| `AionAssistant.verify.txt` | `apksigner verify --print-certs` 的完整输出 |
| `candidate.json` | 本包的元数据，见第 5 节 |
| `lint.xml` | `app/build/reports/lint-results-release.xml` 的副本 |
| `regressions.log` | `python3 scripts/run_regressions.py` 的完整输出 |
| `source-manifest.json` | 进入本包的全部源码文件：路径、字节数、SHA256；顶层 `manifest_sha256` 是整个清单的摘要 |
| `AionAssistant.build.log` / `AionAssistant.sign.log` | Gradle 与签名命令的原始日志 |
| `uitest/`（仅 `--ui-test-apk`） | 模拟器测试包的源码副本 |
| `AionAssistant-uitest.apk` 等（仅 `--ui-test-apk`） | 测试包及其 candidate/lint/regressions |

构建目录已存在时脚本 **拒绝覆盖**，以保护既有产物。重打同一版本号请先人工把旧目录改名归档（不要删除）。

## 5. `candidate.json` 字段说明

| 字段 | 含义 |
| --- | --- |
| `versionName` | 从 APK `aapt dump badging` 读出的版本名，如 `0.5.17` |
| `versionCode` | 从 APK 读出的版本号，如 `67` |
| `package` | 包名，正式包固定为 `com.aion.assistant`；测试包为 `com.aionassistant.uitest.<版本去点>` |
| `apk` | APK 文件名 |
| `apk_bytes` | APK 字节数 |
| `apk_sha256` | APK 文件的 SHA256，回传手机后必须用此值校验 |
| `cert_sha256` | 签名证书的 SHA256（公开信息），用于确认没有换证书 |
| `built_at` | 构建完成时间，UTC，ISO 8601 |
| `source_manifest_sha256` | `source-manifest.json` 全部内容的摘要，用于证明"这个包对应哪份源码" |
| `source_file_count` | 进入构建的源码文件数 |
| `lint_errors` / `lint_warnings` / `lint_issues_total` | lint 错误数 / 警告数 / 问题总数 |
| `lint_report` | lint 报告文件名 |
| `regressions` | 回归结果：`passed`（是否出现 `HOST_REGRESSIONS_PASS`）与 `scope` 说明 |
| `derived_from`（仅测试包清单） | 测试包源码派生自哪个目录 |

`candidate.json` 由脚本生成后不再修改；发布记录中引用它的值，而不是重新计算。

## 6. 打包前检查清单

按顺序逐条确认，每条都要有明确答案，任何一条没有答案就 **不打包**。

1. **确认哪些改动进入本包。** 列出本次打包相对上一个已装车版本的每一项改动（按 FIX 编号或文件），逐项标注"已验收 / 未验收"。没有先确认就打包，会把工作区里所有未提交改动一起打进去——2026-12-24 的 v0.5.17 就是这样把 27 组未验收整改代码全部打进了装车包。
2. **确认版本号。** 当前权威树 `app/build.gradle` 的 versionCode/versionName 是多少，本次要递增到多少，是否与车机上已安装的版本兼容（新 versionCode 必须更大）。
3. **确认源码已入库。** 要打包的源码先推到 GitHub 开发分支，记下分支名和提交号；构建副本必须与该提交一致。
4. **确认签名材料路径存在**（只检查文件是否存在，不查看内容）：`test -f /root/kmod/testkey/platform.pk8 && test -f /root/kmod/testkey/platform.x509.pem`。
5. **确认构建工具可用**：`JAVA_HOME`、`ANDROID_HOME`、build-tools `30.0.3` 下的 `zipalign`、`apksigner`、`aapt`。
6. **确认构建目录不存在**：`ls /root/aion_build_<versionName>` 应报"No such file"。
7. **确认回归脚本是最新**：`scripts/run_regressions.py` 与要入库的版本一致。
8. **先 dry-run**：`python3 scripts/build_release.py --bump-version`，核对打印出的版本号、构建目录、排除项无误，再加 `--execute`。
9. **确认不装车**：打包和装车是两步。打包完成后先审阅 `candidate.json`、`lint.xml`、`regressions.log`，再单独决定是否装车。

## 7. 打包步骤

```bash
cd /root/aion_morning_20261223

# 1. dry-run：只打印计划，不构建
python3 scripts/build_release.py --bump-version

# 2. 真构建（正式包）
python3 scripts/build_release.py --execute --bump-version

# 2'. 需要模拟器试装时，同时生成测试包（去 sharedUserId，改包名）
python3 scripts/build_release.py --execute --bump-version --ui-test-apk

# 3. 审阅产物
cat /root/aion_build_<versionName>/candidate.json
tail -n 30 /root/aion_build_<versionName>/regressions.log
```

脚本任一步失败（Gradle、lint、回归、签名、verify、badging）都会中止并打印日志末尾；已生成的半成品留在构建目录供排查，不自动清理。

`--ui-test-apk` 生成的测试包只用于 VPS 上的 redroid81 模拟器试装，**不能装车**：它没有 system 身份，包名也不同。模拟器上已有的测试包不要卸载，用 `adb install -r` 覆盖即可。

## 8. 装车步骤

唯一已验证的方式：**车机连接手机热点，由手机本地 adb 直连车机**。

```text
手机热点网段：172.20.10.0/28
车机地址：172.20.10.4:5555
```

1. 手机打开个人热点；车机 Wi-Fi 连接该热点。
2. 在车机上确认 adb tcpip 5555 已开启（历史做法：USB 连一次执行 `adb tcpip 5555`，之后重启车机需重新开启）。
3. 在 **手机本地** 终端（不是 VPS）执行：
   ```bash
   adb connect 172.20.10.4:5555
   adb -s 172.20.10.4:5555 install -r AionAssistant.apk
   ```
   `-r` 为覆盖升级，保留应用数据。
4. 验证：`adb -s 172.20.10.4:5555 shell dumpsys package com.aion.assistant | grep -E "versionCode|versionName"`，与 `candidate.json` 一致。
5. 装车后在车机上实际操作验收，并把结果（通过 / 不通过，现象）记入发布记录。

**VPS 到不了热点网段**（172.20.10.0/28 是手机的热点局域网，VPS 没有路由）。不要把"VPS 直连 172.20.10.4"写进任何步骤，也不要在 VPS 上执行 `adb connect 172.20.10.4`。

不要连接 `100.66.216.124`。

## 9. 回传注意事项

- APK 从 VPS 回传手机时，`minis-ssh-use` 单路输出 **超过 4 MB 会被截断**。正式包约 3.2 MB，接近上限，**必须分块回传**，不要整包一次输出。
- 推荐做法：在 VPS 上把 APK 切成 base64 分块，逐块回传，手机侧拼接后校验 SHA256。

```bash
# VPS 侧（每块 1 MB 原始数据，base64 后约 1.4 MB，远低于 4 MB 上限）
cd /root/aion_build_<versionName>
split -b 1m AionAssistant.apk part.
for p in part.*; do base64 -w0 "$p" > "$p.b64"; done
ls -la part.*.b64
sha256sum AionAssistant.apk

# 手机侧：逐块执行 minis-ssh-use 取回 part.xx.b64，解码拼接
#   for p in aa ab ac; do
#     minis-ssh-use exec 'Oracle|🇸🇬Sg1' -- "cat /root/aion_build_<v>/part.$p.b64" > part.$p.b64
#     base64 -d part.$p.b64 > part.$p
#   done
#   cat part.?? > AionAssistant.apk
#   sha256sum AionAssistant.apk      # 必须等于 candidate.json 的 apk_sha256
```

- 校验失败就丢弃重传，不要安装校验不过的包。
- `candidate.json`、`lint.xml`、`regressions.log`、`source-manifest.json` 都很小，可整文件回传。
- 回传完成后，把 `candidate.json` 的 `apk_sha256` 与手机侧实际文件的 SHA256 并列记入发布记录。
- 不要把 APK 提交到 GitHub 仓库（`.gitignore` 已排除 `*.apk`）。

## 10. 发布记录模板

每次打包后在发布记录中填写：

```text
版本：      v<versionName> (versionCode <N>)
提交：      <分支> @ <提交号>
构建时间：  <built_at>
APK：       <字节数> 字节，SHA256 <apk_sha256>
证书：      SHA256 <cert_sha256>
lint：      错误 <E>，警告 <W>
回归：      <passed/failed>
改动清单：  <逐项列出，标注已验收/未验收>
装车：      <未装 / 已装，时间，验收结果>
回传：      <分块数，手机侧 SHA256 校验结果>
```

## 11. 相关文件

- `scripts/build_release.py` — 打包脚本
- `scripts/run_regressions.py` — 回归脚本
- `docs/BUILD.md` — 手工构建与调试说明（redroid81 模拟器 `127.0.0.1:5559`）
- `app/lint.xml` — lint 基线豁免（仅 `ExpiredTargetSdkVersion`）
- `.github/workflows/` — CI；改动 workflow 文件或 Actions 设置需要单独决定
