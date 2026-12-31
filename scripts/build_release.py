#!/usr/bin/env python3
"""build_release.py — AionAssistant 打包脚本（仅依赖 Python 3 标准库）

流程：
  1. 把权威工作区源码拷贝到独立构建目录 <out-dir>/aion_build_<versionName>/proj（只含源码）
  2. --bump-version：versionCode +1，versionName 末段 +1（只改构建副本）
  3. ./gradlew :app:assembleRelease :app:lintRelease（失败即中止）
  4. python3 scripts/run_regressions.py（失败即中止）
  5. zipalign -> platform v2 签名 -> apksigner verify -> aapt dump badging
  6. 输出 APK、candidate.json、lint.xml、regressions.log、source-manifest.json
  7. --ui-test-apk：另外生成一个模拟器测试包（去 sharedUserId，改包名）
  8. 默认 dry-run；不带 --execute 只打印计划，不构建

签名材料通过 --key-pk8 / --key-pem 或环境变量 AION_PLATFORM_PK8 / AION_PLATFORM_PEM 传入，
脚本不读取、不复制、不打印其内容。
"""
import argparse
import datetime
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

# ----------------------------------------------------------------------------
# 常量（均可通过环境变量或 CLI 参数覆盖，不绑定个人路径）
# ----------------------------------------------------------------------------
AUTHORITATIVE = Path(__file__).resolve().parents[1]
BUILD_ROOT = os.environ.get("AION_BUILD_ROOT", str(Path(tempfile.gettempdir()) / "aion_build_{version}"))
KEY_PK8 = Path(os.environ.get("AION_PLATFORM_PK8", "signing/platform.pk8"))
KEY_PEM = Path(os.environ.get("AION_PLATFORM_PEM", "signing/platform.x509.pem"))
JAVA_HOME = os.environ.get("JAVA_HOME", "")
ANDROID_HOME = os.environ.get("ANDROID_HOME", "/opt/android-sdk")
BUILD_TOOLS = Path(ANDROID_HOME) / "build-tools" / "30.0.3"

RELEASE_PACKAGE = "com.aion.assistant"
RELEASE_SHARED_UID = "android.uid.system"
PLATFORM_CERT_SHA256 = "c8a2e9bccf597c2fb6dc66bee293fc13f2fc47ec77bc6b2b0d52c11f51192ab8"

# 任务 1 第 1 步的排除项（相对路径片段匹配）
EXCLUDE_DIRS = {"build", ".gradle", "__pycache__", "store-ci-results", ".git"}
EXCLUDE_FILES = {"local.properties"}
EXCLUDE_SUFFIXES = (".pyc",)

# 版本号位于 app/build.gradle 的 defaultConfig 块
RE_VERSION_CODE = re.compile(r"^(\s*)versionCode\s+(\d+)\s*$")
RE_VERSION_NAME = re.compile(r"^(\s*)versionName\s+'([^']+)'\s*$")
RE_APPLICATION_ID = re.compile(r"^(.*?)applicationId\s+'([^']+)'\s*(.*)$")

# AndroidManifest 根元素：要求标签内含 xmlns:android（注释里的 "<manifest>" 不含它）
RE_MANIFEST_ROOT = re.compile(r"<manifest\b[^>]*>", re.S)


class BuildError(Exception):
    pass


# ----------------------------------------------------------------------------
# 工具函数
# ----------------------------------------------------------------------------
def log(msg: str) -> None:
    print(msg, flush=True)


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def is_excluded(rel: Path) -> bool:
    parts = rel.parts
    if any(p in EXCLUDE_DIRS for p in parts[:-1]):
        return True
    name = parts[-1] if parts else ""
    if name in EXCLUDE_FILES:
        return True
    if name.endswith(EXCLUDE_SUFFIXES):
        return True
    return False


def iter_source_files(root: Path):
    """按稳定顺序产出 (绝对路径, 相对路径)。"""
    for dirpath, dirnames, filenames in os.walk(root):
        dirnames[:] = sorted(d for d in dirnames if d not in EXCLUDE_DIRS)
        for fn in sorted(filenames):
            full = Path(dirpath) / fn
            rel = full.relative_to(root)
            if is_excluded(rel):
                continue
            yield full, rel


def read_version(gradle_path: Path):
    code, name = None, None
    for line in gradle_path.read_text(encoding="utf-8").splitlines():
        m = RE_VERSION_CODE.match(line)
        if m:
            code = int(m.group(2))
        m = RE_VERSION_NAME.match(line)
        if m:
            name = m.group(2)
    if code is None or name is None:
        raise BuildError("app/build.gradle 中找不到 versionCode / versionName")
    return code, name


def bump_version(gradle_path: Path):
    """versionCode +1，versionName 末段 +1，写回构建副本。返回 (old, new)。"""
    old_code, old_name = read_version(gradle_path)
    new_code = old_code + 1
    segs = old_name.split(".")
    if not segs[-1].isdigit():
        raise BuildError("versionName 末段不是数字，无法递增: %r" % old_name)
    segs[-1] = str(int(segs[-1]) + 1)
    new_name = ".".join(segs)

    out = []
    for line in gradle_path.read_text(encoding="utf-8").splitlines(keepends=True):
        m = RE_VERSION_CODE.match(line.rstrip("\r\n"))
        if m:
            nl = line[len(line.rstrip("\r\n")):]
            line = "%sversionCode %d%s" % (m.group(1), new_code, nl or "\n")
        else:
            m = RE_VERSION_NAME.match(line.rstrip("\r\n"))
            if m:
                nl = line[len(line.rstrip("\r\n")):]
                line = "%sversionName '%s'%s" % (m.group(1), new_name, nl or "\n")
        out.append(line)
    gradle_path.write_text("".join(out), encoding="utf-8")
    # 回读校验
    if read_version(gradle_path) != (new_code, new_name):
        raise BuildError("版本号写回后校验失败")
    return (old_code, old_name), (new_code, new_name)


def source_manifest(root: Path, version_name: str, version_code: int, source: str):
    """源码清单：每个文件的字节数与 SHA256，清单本身再做 SHA256。"""
    files = []
    for full, rel in iter_source_files(root):
        files.append({
            "path": rel.as_posix(),
            "bytes": full.stat().st_size,
            "sha256": sha256_file(full),
        })
    doc = {
        "project": "AionAssistant",
        "source": source,
        "versionName": version_name,
        "versionCode": version_code,
        "file_count": len(files),
        "excluded": sorted(EXCLUDE_DIRS) + sorted(EXCLUDE_FILES) + list(EXCLUDE_SUFFIXES),
        "files": files,
    }
    manifest_sha = hashlib.sha256(
        json.dumps(doc, sort_keys=True, ensure_ascii=False).encode("utf-8")
    ).hexdigest()
    doc["manifest_sha256"] = manifest_sha
    return doc


def run(cmd, cwd=None, env=None, log_path: Path = None, timeout=3600, check=True):
    """执行命令；stdout+stderr 合并写入 log_path 并打印末尾。失败抛 BuildError。"""
    log("$ " + " ".join(str(c) for c in cmd))
    with (log_path.open("w", encoding="utf-8") if log_path else open(os.devnull, "w")) as fh:
        try:
            p = subprocess.run([str(c) for c in cmd], cwd=cwd, env=env,
                               stdout=fh, stderr=subprocess.STDOUT, timeout=timeout)
        except subprocess.TimeoutExpired:
            raise BuildError("命令超时: %s" % cmd[0])
        except FileNotFoundError:
            raise BuildError("找不到可执行文件: %s" % cmd[0])
    if log_path:
        tail = "".join(log_path.read_text(encoding="utf-8", errors="replace").splitlines(keepends=True)[-40:])
        print(tail, end="")
    if check and p.returncode != 0:
        raise BuildError("命令失败 (exit %d): %s" % (p.returncode, " ".join(str(c) for c in cmd)))
    return p.returncode


def tail_of(path: Path, n: int = 40) -> str:
    try:
        return "".join(path.read_text(encoding="utf-8", errors="replace").splitlines(keepends=True)[-n:])
    except OSError:
        return "(无日志 %s)" % path


# ----------------------------------------------------------------------------
# 步骤
# ----------------------------------------------------------------------------
def plan_copy_source(version_name: str):
    build_dir = Path(BUILD_ROOT.format(version=version_name))
    proj = build_dir / "proj"
    return build_dir, proj


def copy_source(build_dir: Path, proj: Path, manifest_path: Path, version_name: str, version_code: int):
    if build_dir.exists():
        raise BuildError("构建目录已存在，为保护既有产物拒绝覆盖: %s" % build_dir)
    build_dir.mkdir(parents=True)
    proj.mkdir()
    count = 0
    for full, rel in iter_source_files(AUTHORITATIVE):
        dst = proj / rel
        dst.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(full, dst)
        count += 1
    if not (proj / "gradlew").exists():
        raise BuildError("拷贝后缺少 gradlew")
    os.chmod(proj / "gradlew", 0o755)
    manifest = source_manifest(proj, version_name, version_code, str(AUTHORITATIVE))
    manifest_path.write_text(json.dumps(manifest, indent=1, ensure_ascii=False) + "\n", encoding="utf-8")
    log("已拷贝 %d 个源码文件到 %s" % (count, proj))
    return manifest


def make_ui_test_source(proj: Path, version_name: str):
    """生成模拟器测试包源码副本：去 sharedUserId，改包名。返回 uitest 目录。"""
    uitest = proj.parent / "uitest"
    if uitest.exists():
        shutil.rmtree(uitest)
    shutil.copytree(proj, uitest, ignore=shutil.ignore_patterns("build", ".gradle"))
    manifest = uitest / "app" / "src" / "main" / "AndroidManifest.xml"
    gradle = uitest / "app" / "build.gradle"
    src = manifest.read_text(encoding="utf-8")

    # 精确匹配根元素：标签内必须含 xmlns:android（注释里的 <manifest> 不含）
    tag = None
    for m in RE_MANIFEST_ROOT.finditer(src):
        if "xmlns:android" in m.group(0):
            tag = m
            break
    if tag is None:
        raise BuildError("AndroidManifest.xml 中找不到含 xmlns:android 的 <manifest> 根元素")
    old_tag = tag.group(0)
    if "android:sharedUserId" not in old_tag:
        raise BuildError("<manifest> 根元素上没有 android:sharedUserId，无法生成测试包")
    attr_re = re.compile(r'\s+android:sharedUserId\s*=\s*"[^"]*"')
    new_tag, n = attr_re.subn("", old_tag, count=1)
    if n != 1 or "sharedUserId" in new_tag:
        raise BuildError("去除 android:sharedUserId 失败")
    src = src[:tag.start()] + new_tag + src[tag.end():]
    manifest.write_text(src, encoding="utf-8")

    new_pkg = "com.aionassistant.uitest." + version_name.replace(".", "")
    g = gradle.read_text(encoding="utf-8")
    g2, n = RE_APPLICATION_ID.subn(lambda m: m.group(1) + "applicationId '%s' %s" % (new_pkg, m.group(3)), g, count=1)
    if n != 1 or new_pkg not in g2:
        raise BuildError("替换 applicationId 失败")
    gradle.write_text(g2, encoding="utf-8")
    os.chmod(uitest / "gradlew", 0o755)
    log("测试包源码副本: %s（包名 %s）" % (uitest, new_pkg))
    return uitest, new_pkg


def gradle_build(proj: Path, log_path: Path, tasks, *, offline=False):
    env = dict(os.environ)
    if JAVA_HOME:
        env["JAVA_HOME"] = JAVA_HOME
    env["ANDROID_HOME"] = ANDROID_HOME
    env.setdefault("ANDROID_SDK_ROOT", ANDROID_HOME)
    flags = ["--offline"] if offline else []
    run([proj / "gradlew", "--no-daemon"] + flags + tasks, cwd=proj, env=env, log_path=log_path, timeout=3600)
    apk = proj / "app" / "build" / "outputs" / "apk" / "release" / "app-release-unsigned.apk"
    if not apk.is_file():
        raise BuildError("构建后找不到 %s" % apk)
    return apk


def find_lint_report(proj: Path) -> Path:
    reports = proj / "app" / "build" / "reports"
    for cand in ("lint-results-release.xml", "lint-results-release.html"):
        p = reports / cand
        if p.is_file():
            return p
    raise BuildError("找不到 lint 报告 (%s/lint-results-release.xml)" % reports)


def parse_lint(lint_xml: Path):
    """返回 (错误数, 警告数, 总数)。lint.xml 的 <issue severity="Error|Warning|Fatal">"""
    if lint_xml.suffix != ".xml":
        return None, None, None
    try:
        root = ET.parse(str(lint_xml)).getroot()
    except ET.ParseError as e:
        raise BuildError("lint.xml 解析失败: %s" % e)
    errors = warnings = total = 0
    for issue in root.iter("issue"):
        sev = (issue.get("severity") or "").lower()
        total += 1
        if sev in ("error", "fatal"):
            errors += 1
        elif sev == "warning":
            warnings += 1
    return errors, warnings, total


def regressions(proj: Path, log_path: Path):
    env = dict(os.environ)
    if JAVA_HOME:
        env.setdefault("JAVA_HOME", JAVA_HOME)
    run([sys.executable, "scripts/run_regressions.py"], cwd=proj, env=env, log_path=log_path, timeout=1800)
    text = log_path.read_text(encoding="utf-8", errors="replace")
    ok = "HOST_REGRESSIONS_PASS" in text
    return {"passed": ok, "scope": "host-JVM / framework stubs / loopback sockets; 非 Android 车机验收"}


def sign_apk(unsigned: Path, out_dir: Path, stem: str, log_path: Path):
    zipalign = BUILD_TOOLS / "zipalign"
    apksigner = BUILD_TOOLS / "apksigner"
    for tool in (zipalign, apksigner, BUILD_TOOLS / "aapt"):
        if not tool.is_file():
            raise BuildError("找不到 build-tools 组件: %s" % tool)
    aligned = out_dir / (stem + ".aligned.apk")
    signed = out_dir / (stem + ".apk")
    idsig = out_dir / (stem + ".apk.idsig")
    for p in (aligned, signed, idsig):
        if p.exists():
            p.unlink()
    # 1) zipalign
    run([zipalign, "-f", "-p", "4", unsigned, aligned], log_path=log_path, timeout=600)
    # 2) v2 签名（--v1-signing-enabled false --v2-signing-enabled true；不启用 v3/v4）
    run([apksigner, "sign",
         "--key", KEY_PK8, "--cert", KEY_PEM,
         "--v1-signing-enabled", "false", "--v2-signing-enabled", "true",
         "--v3-signing-enabled", "false", "--v4-signing-enabled", "false",
         "--out", signed, aligned],
        log_path=log_path, timeout=600)
    return signed


def tool_output(*args):
    try:
        proc = subprocess.run([str(x) for x in args], capture_output=True, text=True, timeout=120)
    except (OSError, subprocess.TimeoutExpired) as exc:
        raise BuildError(f"APK 工具执行失败: {args[0]}: {exc}") from exc
    if proc.returncode:
        raise BuildError(f"APK 工具拒绝: {args[0]} (exit {proc.returncode})\n{proc.stderr}")
    return proc.stdout


def verify_source_approval(root, version_code, version_name, manifest_path, digest, commit):
    if not re.fullmatch(r"[0-9a-f]{40}", commit) or not re.fullmatch(r"[0-9a-f]{64}", digest):
        raise BuildError("需要完整的批准提交和源码清单 SHA-256")
    root = root.resolve()
    git = ("git", "-C", root)
    if (Path(tool_output(*git, "rev-parse", "--show-toplevel").strip()).resolve() != root
            or tool_output(*git, "rev-parse", "HEAD").strip() != commit):
        raise BuildError("候选源码根目录或 HEAD 与批准提交不符")
    try:
        approved = json.loads(manifest_path.read_text(encoding="utf-8"))
    except (OSError, ValueError) as exc:
        raise BuildError(f"无法读取批准源码清单: {exc}") from exc
    if not isinstance(approved, dict) or not isinstance(approved.get("source"), str):
        raise BuildError("批准源码清单格式错误")
    # 清单摘要含构建机路径。复用其元数据，实际文件始终从候选检出根目录读取。
    actual = source_manifest(root, version_name, version_code, approved["source"])
    if actual["manifest_sha256"] != digest or approved != actual:
        raise BuildError("候选源码与批准清单或独立批准摘要不符")
    tool_output(*git, "diff", "--exit-code", "--quiet", "--no-ext-diff", commit, "--", ".")
    return {"approved_commit": commit, "source_manifest_sha256": digest,
            "source_file_count": actual["file_count"]}


def verify_apk_identity(apk, version_code, version_name, *, package=RELEASE_PACKAGE,
                        shared_uid=RELEASE_SHARED_UID, sha256=None, verify_log=None):
    apk = Path(apk)
    if not apk.is_file():
        raise BuildError(f"APK 不存在: {apk}")
    digest = sha256_file(apk)
    if sha256 is not None and (not re.fullmatch(r"[0-9a-f]{64}", sha256) or sha256 != digest):
        raise BuildError("APK SHA-256 与批准摘要不符")
    try:
        with zipfile.ZipFile(apk) as archive:
            if any(re.fullmatch(r"META-INF/[^/]+\.(SF|RSA|DSA|EC)", name, re.I)
                   for name in archive.namelist()):
                raise BuildError("APK 含 v1 JAR 签名文件，拒绝作为统一制品")
    except zipfile.BadZipFile as exc:
        raise BuildError("APK 不是有效的 ZIP 文件") from exc
    tool_output(BUILD_TOOLS / "zipalign", "-c", "-p", "4", apk)
    # Verify on the supported OS; v2 is mandatory, v1 must not be present.
    proof = tool_output(BUILD_TOOLS / "apksigner", "verify", "--min-sdk-version", "27",
                        "--max-sdk-version", "27", "--verbose", "--print-certs", apk)
    if verify_log is not None:
        verify_log.write_text(proof, encoding="utf-8")
    certs = re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([0-9a-f]{64})$", proof, re.M)
    if (certs != [PLATFORM_CERT_SHA256] or "Number of signers: 1" not in proof.splitlines()
            or "Verified using v1 scheme (JAR signing): false" not in proof.splitlines()
            or "Verified using v2 scheme (APK Signature Scheme v2): true" not in proof.splitlines()):
        raise BuildError("APK 非预期的单签名者 platform v2 制品")
    expected = {"package": package, "versionCode": version_code, "versionName": version_name}
    actual = aapt_badging(apk)
    if actual != expected:
        raise BuildError(f"包内身份不符: {actual!r} != {expected!r}")
    tree = tool_output(BUILD_TOOLS / "aapt", "dump", "xmltree", apk, "AndroidManifest.xml")
    uids = re.findall(r'^ {4}A: android:sharedUserId\([^)]*\)="([^"]*)"', tree, re.M)
    if uids != ([shared_uid] if shared_uid else []):
        raise BuildError(f"包内共享 UID 不符: {uids!r}")
    return dict(actual, sharedUserId=shared_uid, cert_sha256=certs[0], apk_sha256=digest)


def aapt_badging(apk: Path):
    p = subprocess.run([str(BUILD_TOOLS / "aapt"), "dump", "badging", str(apk)],
                       stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=120)
    if p.returncode != 0:
        raise BuildError("aapt dump badging 失败: " + p.stdout[-400:])
    m = re.search(r"^package: name='([^']*)' versionCode='([^']*)' versionName='([^']*)'", p.stdout, re.M)
    if not m:
        raise BuildError("aapt 输出中没有 package 行")
    return {"package": m.group(1), "versionCode": int(m.group(2)), "versionName": m.group(3)}


def write_candidate(path: Path, **fields):
    path.write_text(json.dumps(fields, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")


def build_one(proj: Path, out_dir: Path, stem: str, version_name: str, version_code: int, manifest_doc, expect_pkg=None, *, offline=False):
    """对 proj 执行 构建->lint->回归->签名->badging，产物写入 out_dir。返回 candidate 字典。"""
    build_log = out_dir / (stem + ".build.log")
    unsigned = gradle_build(proj, build_log, [":app:assembleRelease", ":app:lintRelease"], offline=offline)
    lint_src = find_lint_report(proj)
    # 正式包固定命名为 lint.xml；测试包为 <stem>.lint.xml。只有 HTML 报告时保留扩展名。
    suffix = ".xml" if lint_src.suffix == ".xml" else ".html"
    lint_dst = out_dir / ("lint" + suffix if stem == "AionAssistant" else stem + ".lint" + suffix)
    shutil.copy2(lint_src, lint_dst)
    errors, warnings, total = parse_lint(lint_src)

    # 正式包固定命名为 regressions.log；测试包为 <stem>.regressions.log
    reg_log = out_dir / ("regressions.log" if stem == "AionAssistant" else stem + ".regressions.log")
    reg = regressions(proj, reg_log)
    if not reg["passed"]:
        raise BuildError("回归失败\n" + tail_of(reg_log))

    signed = sign_apk(unsigned, out_dir, stem, out_dir / (stem + ".sign.log"))
    badging = verify_apk_identity(signed, version_code, version_name,
                                  package=expect_pkg or RELEASE_PACKAGE,
                                  shared_uid=None if expect_pkg else RELEASE_SHARED_UID,
                                  verify_log=out_dir / (stem + ".verify.txt"))

    cand = {
        "versionName": badging["versionName"],
        "versionCode": badging["versionCode"],
        "package": badging["package"],
        "apk": signed.name,
        "apk_bytes": signed.stat().st_size,
        "apk_sha256": badging["apk_sha256"],
        "cert_sha256": badging["cert_sha256"],
        "sharedUserId": badging["sharedUserId"],
        "built_at": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "source_manifest_sha256": manifest_doc["manifest_sha256"],
        "source_file_count": manifest_doc["file_count"],
        "lint_errors": errors,
        "lint_warnings": warnings,
        "lint_issues_total": total,
        "lint_report": lint_dst.name,
        "regressions": reg,
    }
    write_candidate(out_dir / (stem + ".candidate.json" if stem != "AionAssistant" else "candidate.json"), **cand)
    return cand


def main(argv=None):
    global AUTHORITATIVE, BUILD_ROOT, KEY_PK8, KEY_PEM
    ap = argparse.ArgumentParser(
        prog="build_release.py",
        description="AionAssistant 打包脚本：拷贝源码 -> 构建 -> lint -> 回归 -> zipalign -> platform v2 签名 -> 校验。",
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog=(
            "示例:\n"
            "  python3 scripts/build_release.py                      # dry-run，只打印计划\n"
            "  python3 scripts/build_release.py --bump-version       # dry-run，显示递增后的版本号\n"
            "  python3 scripts/build_release.py --execute            # 真构建（当前版本号）\n"
            "  python3 scripts/build_release.py --execute --out-dir /tmp/build --key-pk8 ... --key-pem ...\n"
            "\n"
            "说明：不带 --execute 不会创建目录、不会构建、不会改动权威工作区。\n"
            "      目标构建目录已存在时拒绝覆盖。\n"
        ))
    ap.add_argument("--execute", action="store_true", help="真正执行构建（默认只打印计划）")
    ap.add_argument("--bump-version", action="store_true", help="versionCode 加 1，versionName 末段加 1（只写构建副本）")
    ap.add_argument("--ui-test-apk", action="store_true", help="另外生成模拟器测试包（去 sharedUserId，改包名 com.aionassistant.uitest.<版本>）")
    ap.add_argument("--source", default=str(AUTHORITATIVE), help="权威工作区路径（默认当前仓库根）")
    ap.add_argument("--out-dir", default=None, help="自定义输出目录（默认 $TMPDIR/aion_build_<versionName>）")
    ap.add_argument("--key-pk8", default=str(KEY_PK8), help="platform.pk8 路径（或 AION_PLATFORM_PK8）")
    ap.add_argument("--key-pem", default=str(KEY_PEM), help="platform.x509.pem 路径（或 AION_PLATFORM_PEM）")
    ap.add_argument("--offline", action="store_true", help="Gradle 只使用本地缓存")
    ap.add_argument("--verify-apk", type=Path, help="只校验现有已签包，不构建或签名")
    ap.add_argument("--tag", help="制品对应标签，例如 v0.5.48")
    ap.add_argument("--sha256", help="已验收的 APK SHA-256")
    ap.add_argument("--approved-commit", help="获批候选的完整提交")
    ap.add_argument("--source-manifest", type=Path, help="构建归档的 source-manifest.json")
    ap.add_argument("--source-manifest-sha256", help="独立审批记录的 manifest_sha256")
    args = ap.parse_args(argv)
    approval = (args.approved_commit, args.source_manifest, args.source_manifest_sha256)
    verify_source = any(v is not None for v in approval)
    if verify_source and (not all(approval) or args.verify_apk is None):
        ap.error("三个源码审批参数必须一起用于 --verify-apk")

    AUTHORITATIVE = Path(args.source)
    KEY_PK8 = Path(args.key_pk8)
    KEY_PEM = Path(args.key_pem)
    if args.out_dir:
        BUILD_ROOT = args.out_dir
    gradle = AUTHORITATIVE / "app" / "build.gradle"
    if not gradle.is_file():
        raise BuildError("找不到 %s" % gradle)
    old_code, old_name = read_version(gradle)
    if args.verify_apk is not None:
        if args.execute or args.bump_version or args.ui_test_apk or args.offline or not args.sha256:
            ap.error("--verify-apk 必须提供 --sha256，不能与构建参数混用")
        if args.tag != f"v{old_name}":
            raise BuildError(f"标签与源码版本不符: {args.tag!r}，预期 v{old_name}")
        proof = verify_source_approval(AUTHORITATIVE, old_code, old_name, args.source_manifest,
                                       args.source_manifest_sha256, args.approved_commit) if verify_source else {}
        proof.update(verify_apk_identity(args.verify_apk, old_code, old_name, sha256=args.sha256))
        log(json.dumps(proof, ensure_ascii=False, sort_keys=True))
        return 0
    if args.tag is not None or args.sha256 is not None:
        ap.error("--tag/--sha256 只能与 --verify-apk 一同使用")
    if args.bump_version:
        segs = old_name.split(".")
        new_code, new_name = old_code + 1, ".".join(segs[:-1] + [str(int(segs[-1]) + 1)])
    else:
        new_code, new_name = old_code, old_name
    build_dir, proj = plan_copy_source(new_name)

    log("== 打包计划 (dry-run=%s) ==" % (not args.execute))
    log("源码:        %s" % AUTHORITATIVE)
    log("当前版本:    versionCode=%d versionName=%s" % (old_code, old_name))
    if args.bump_version:
        log("版本递增:    versionCode=%d versionName=%s（只写入构建副本）" % (new_code, new_name))
    else:
        log("版本号:      不变")
    log("构建目录:    %s" % build_dir)
    log("排除项:      %s" % ", ".join(sorted(EXCLUDE_DIRS) + sorted(EXCLUDE_FILES) + list(EXCLUDE_SUFFIXES)))
    log("Gradle:      ./gradlew --no-daemon :app:assembleRelease :app:lintRelease")
    log("回归:        python3 scripts/run_regressions.py")
    log("签名:        zipalign -> apksigner sign（testkey，仅 v2）-> apksigner verify -> aapt dump badging")
    log("签名材料:    %s, %s（仅引用路径）" % (KEY_PK8, KEY_PEM))
    log("输出:        %s/{APK,candidate.json,lint.xml,regressions.log,source-manifest.json}" % build_dir)
    if args.ui_test_apk:
        log("测试包:      另建 %s/uitest，去 android:sharedUserId，包名 com.aionassistant.uitest.%s" % (build_dir, new_name.replace(".", "")))
    if not args.execute:
        log("\n未带 --execute：以上仅为计划，未做任何改动。")
        return 0

    # ---- 真执行 ----
    manifest_path = build_dir / "source-manifest.json"
    manifest_doc = copy_source(build_dir, proj, manifest_path, new_name, new_code)
    if args.bump_version:
        bump_version(proj / "app" / "build.gradle")
        manifest_doc = source_manifest(proj, new_name, new_code, str(AUTHORITATIVE))
        manifest_path.write_text(json.dumps(manifest_doc, indent=1, ensure_ascii=False) + "\n", encoding="utf-8")
    else:
        if read_version(proj / "app" / "build.gradle") != (new_code, new_name):
            raise BuildError("构建副本版本号与预期不符")

    cand = build_one(proj, build_dir, "AionAssistant", new_name, new_code, manifest_doc, offline=args.offline)
    log("正式包完成: %s (%d 字节) SHA256=%s" % (cand["apk"], cand["apk_bytes"], cand["apk_sha256"]))

    if args.ui_test_apk:
        uitest, pkg = make_ui_test_source(proj, new_name)
        ui_manifest = source_manifest(uitest, new_name, new_code, str(uitest))
        ui_manifest["derived_from"] = str(proj)
        build_one(uitest, build_dir, "AionAssistant-uitest", new_name, new_code, ui_manifest, expect_pkg=pkg, offline=args.offline)
        log("测试包完成: %s" % (build_dir / "AionAssistant-uitest.apk"))
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except BuildError as e:
        log("\n[中止] %s" % e)
        sys.exit(2)
