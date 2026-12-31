#!/usr/bin/env python3
"""Bind a draft release, its two approved assets, and its tag commit around publication.

Attachment policy: a publishable draft has exactly two assets with these exact names:
  * AionAssistant-<tag>.apk
  * source-manifest.json
Any other asset (including differently-cased .APK names, reports, or duplicates) rejects the draft.
The workflow records the release ID, both asset IDs, sizes, and SHA-256 digests before
verification, and re-checks the same release and bytes before publishing by release ID.
This detects drift in the verification-to-publication window; it cannot replace repository
permission/process isolation for writes that land after the final check.
"""

import argparse
import hashlib
import json
import os
import re
import subprocess
import sys
from pathlib import Path

MANIFEST_ASSET = "source-manifest.json"
TAG_RE = re.compile(r"^v[0-9]+\.[0-9]+\.[0-9]+$")
REPO_RE = re.compile(r"^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$")
COMMIT_RE = re.compile(r"^[0-9a-f]{40}$")
SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
ASSET_DIGEST_RE = re.compile(r"^sha256:([0-9a-f]{64})$")


class GateError(Exception):
    pass


def fail(message):
    raise GateError(message)


def run(cmd, *, text=True, stdout=subprocess.PIPE):
    proc = subprocess.run(cmd, text=text, stdout=stdout, stderr=subprocess.PIPE)
    if proc.returncode != 0:
        err = proc.stderr.decode("utf-8", "replace") if isinstance(proc.stderr, bytes) else proc.stderr
        shown = " ".join(cmd)
        fail(f"command failed ({proc.returncode}): {shown}\n{err.strip()}")
    return proc


def gh_api(args):
    proc = run(["gh", "api", *args], text=True)
    try:
        return json.loads(proc.stdout)
    except json.JSONDecodeError as exc:
        fail(f"gh api returned invalid JSON: {exc}")


def apk_name(tag):
    return f"AionAssistant-{tag}.apk"


def validate_tag(tag):
    if not TAG_RE.fullmatch(tag):
        fail(f"invalid release tag: {tag!r}")


def validate_sha(value, label):
    if not isinstance(value, str) or not SHA256_RE.fullmatch(value):
        fail(f"invalid {label}: {value!r}")
    return value


def require_manifest_digest(path, approved, label="source manifest"):
    try:
        document = json.loads(Path(path).read_text())
    except (OSError, json.JSONDecodeError) as exc:
        fail(f"cannot read {label} {path}: {exc}")
    if not isinstance(document, dict):
        fail(f"{label} is not an object")
    actual = document.get("manifest_sha256")
    if not isinstance(actual, str) or not SHA256_RE.fullmatch(actual):
        fail(f"{label} has invalid manifest_sha256: {actual!r}")
    if actual != approved:
        fail(f"{label} digest is {actual}, approved source-manifest SHA-256 is {approved}")


def verify_tag(tag, approved_commit):
    out = run(
        ["git", "ls-remote", "origin", f"refs/tags/{tag}", f"refs/tags/{tag}^{{}}"],
        text=True,
    ).stdout
    refs = {}
    for raw in out.splitlines():
        if not raw.strip():
            continue
        parts = raw.split("\t")
        if len(parts) != 2:
            fail(f"unexpected git ls-remote line: {raw!r}")
        refs[parts[1]] = parts[0]
    direct = refs.pop(f"refs/tags/{tag}", None)
    peeled = refs.pop(f"refs/tags/{tag}^{{}}", None)
    if refs or direct is None:
        fail(f"tag {tag} is missing or ambiguous on origin")
    commit = peeled if peeled is not None else direct
    if commit != approved_commit:
        fail(f"tag {tag} points to {commit}, approved commit is {approved_commit}")
    return commit


def asset_snapshot(release, tag, release_id=None):
    if not isinstance(release, dict):
        fail("release response is not an object")
    rid = release.get("id")
    if type(rid) is not int or rid <= 0:
        fail(f"release has invalid id: {rid!r}")
    if release_id is not None and rid != release_id:
        fail(f"release id changed: locked {release_id}, got {rid}")
    if release.get("tag_name") != tag:
        fail(f"release tag_name is {release.get('tag_name')!r}, expected {tag!r}")
    assets = release.get("assets")
    if not isinstance(assets, list):
        fail("release assets is not a list")

    allowed = {apk_name(tag), MANIFEST_ASSET}
    names = []
    captured = {}
    for asset in assets:
        if not isinstance(asset, dict):
            fail("release asset entry is not an object")
        name = asset.get("name")
        if not isinstance(name, str) or not name:
            fail(f"release asset has invalid name: {name!r}")
        names.append(name)
        if name not in allowed:
            fail(f"unapproved release asset: {name!r}; allowed only {sorted(allowed)}")
        if name in captured:
            fail(f"duplicate release asset: {name!r}")
        aid = asset.get("id")
        if type(aid) is not int or aid <= 0:
            fail(f"asset {name!r} has invalid id: {aid!r}")
        size = asset.get("size")
        if type(size) is not int or size <= 0:
            fail(f"asset {name!r} has invalid size: {size!r}")
        state = asset.get("state")
        if state != "uploaded":
            fail(f"asset {name!r} is not uploaded (state={state!r})")
        digest = asset.get("digest")
        if not isinstance(digest, str):
            fail(f"asset {name!r} is missing its SHA-256 digest")
        match = ASSET_DIGEST_RE.fullmatch(digest.lower())
        if not match:
            fail(f"asset {name!r} has invalid SHA-256 digest: {digest!r}")
        captured[name] = {
            "id": aid,
            "name": name,
            "size": size,
            "digest": "sha256:" + match.group(1),
        }

    if set(captured) != allowed or len(names) != len(allowed):
        missing = sorted(allowed - set(captured))
        extra = sorted(set(names) - allowed)
        fail(f"release attachments must be exactly {sorted(allowed)}; missing={missing}, extra={extra}")
    if len({entry["id"] for entry in captured.values()}) != len(captured):
        fail("release asset IDs are not unique")
    return {"release_id": rid, "tag": tag, "assets": captured}


def require_draft(release, expected):
    if release.get("draft") is not True:
        fail(f"release {expected} is not a draft")


def require_published(release, expected):
    if release.get("draft") is not False:
        fail(f"release {expected} is not published")


def resolve_release_id(repo, tag):
    # Draft releases may not be served by /releases/tags/{tag}; resolve the draft ID
    # through gh, then exclusively use the numeric release ID from this point on.
    proc = run([
        "gh", "release", "view", tag, "--repo", repo,
        "--json", "databaseId,isDraft",
    ])
    try:
        view = json.loads(proc.stdout)
    except json.JSONDecodeError as exc:
        fail(f"gh release view returned invalid JSON: {exc}")
    rid = view.get("databaseId")
    if type(rid) is not int or rid <= 0:
        fail(f"draft release for {tag} has invalid id: {rid!r}")
    if view.get("isDraft") is not True:
        fail(f"release for {tag} is not a draft")
    return rid


def release_by_id(repo, release_id):
    return gh_api([f"repos/{repo}/releases/{release_id}"])


def require_assets_equal(actual, expected):
    if actual["release_id"] != expected["release_id"]:
        fail(f"release id mismatch: locked {expected['release_id']}, got {actual['release_id']}")
    if actual["tag"] != expected["tag"]:
        fail(f"release tag mismatch: locked {expected['tag']}, got {actual['tag']}")
    if actual["assets"] != expected["assets"]:
        fail(
            "release assets changed: "
            f"locked {json.dumps(expected['assets'], sort_keys=True)}, "
            f"got {json.dumps(actual['assets'], sort_keys=True)}"
        )


def fresh_dir(path):
    target = Path(path)
    if target.exists():
        if not target.is_dir():
            fail(f"download path is not a directory: {target}")
        if any(target.iterdir()):
            fail(f"download directory must be empty: {target}")
    else:
        target.mkdir(parents=True)
    return target


def file_sha256(path):
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def download_asset(repo, asset, directory):
    path = directory / asset["name"]
    part = directory / (asset["name"] + ".part")
    endpoint = f"repos/{repo}/releases/assets/{asset['id']}"
    try:
        with open(part, "wb") as handle:
            run(
                ["gh", "api", "-H", "Accept: application/octet-stream", endpoint],
                text=False,
                stdout=handle,
            )
        size = part.stat().st_size
        if size != asset["size"]:
            fail(f"asset {asset['name']!r} (id {asset['id']}) size mismatch: expected {asset['size']}, got {size}")
        actual = "sha256:" + file_sha256(part)
        if actual != asset["digest"]:
            fail(f"asset {asset['name']!r} (id {asset['id']}) digest mismatch: expected {asset['digest']}, got {actual}")
        os.replace(part, path)
    finally:
        if part.exists():
            part.unlink()
    return path


def download_snapshot(repo, snapshot, directory):
    target = fresh_dir(directory)
    paths = {}
    for name in sorted(snapshot["assets"]):
        asset = snapshot["assets"][name]
        paths[name] = download_asset(repo, asset, target)
    return paths


def load_state(path):
    try:
        state = json.loads(Path(path).read_text())
    except (OSError, json.JSONDecodeError) as exc:
        fail(f"cannot read state file {path}: {exc}")
    required = {"repo", "tag", "approved_commit", "apk_sha256", "source_manifest_sha256",
                "release_id", "assets"}
    missing = sorted(required - set(state))
    if missing:
        fail(f"state file missing fields: {missing}")
    validate_tag(state["tag"])
    if not REPO_RE.fullmatch(state["repo"]):
        fail(f"invalid repo in state: {state['repo']!r}")
    if not COMMIT_RE.fullmatch(state["approved_commit"]):
        fail("invalid approved commit in state")
    validate_sha(state["apk_sha256"], "APK sha256")
    validate_sha(state["source_manifest_sha256"], "source-manifest sha256")
    expected = asset_snapshot(
        {"id": state["release_id"], "tag_name": state["tag"], "assets": [
            {"name": a["name"], "id": a["id"], "size": a["size"], "state": "uploaded", "digest": a["digest"]}
            for a in state["assets"].values()
        ]},
        state["tag"],
    )
    if expected["assets"] != state["assets"]:
        fail("state asset metadata is malformed")
    if expected["assets"][apk_name(state["tag"])]["digest"] != "sha256:" + state["apk_sha256"]:
        fail("state APK asset digest does not match the approved APK SHA-256")
    return state


def write_state(path, state):
    target = Path(path)
    target.parent.mkdir(parents=True, exist_ok=True)
    tmp = target.with_suffix(target.suffix + ".tmp")
    tmp.write_text(json.dumps(state, indent=2, sort_keys=True) + "\n")
    os.replace(tmp, target)


def prepare(args):
    validate_tag(args.tag)
    if not REPO_RE.fullmatch(args.repo):
        fail(f"invalid repository: {args.repo!r}")
    if not COMMIT_RE.fullmatch(args.approved_commit):
        fail(f"invalid approved commit: {args.approved_commit!r}")
    validate_sha(args.apk_sha256, "APK sha256")
    validate_sha(args.source_manifest_sha256, "source-manifest sha256")

    verify_tag(args.tag, args.approved_commit)
    release_id = resolve_release_id(args.repo, args.tag)
    release = release_by_id(args.repo, release_id)
    snapshot = asset_snapshot(release, args.tag, release_id)
    require_draft(release, release_id)
    apk_digest = snapshot["assets"][apk_name(args.tag)]["digest"]
    expected_apk_digest = "sha256:" + args.apk_sha256
    if apk_digest != expected_apk_digest:
        fail(f"draft APK digest is {apk_digest}, approved SHA-256 is {expected_apk_digest}")

    paths = download_snapshot(args.repo, snapshot, args.dir)
    require_manifest_digest(paths[MANIFEST_ASSET], args.source_manifest_sha256)
    # Re-read after downloading: the downloaded bytes must belong to the same locked draft.
    again_release = release_by_id(args.repo, release_id)
    again = asset_snapshot(again_release, args.tag, release_id)
    require_assets_equal(again, snapshot)
    require_draft(again_release, release_id)
    verify_tag(args.tag, args.approved_commit)

    state = {
        "repo": args.repo,
        "tag": args.tag,
        "approved_commit": args.approved_commit,
        "apk_sha256": args.apk_sha256,
        "source_manifest_sha256": args.source_manifest_sha256,
        "release_id": snapshot["release_id"],
        "assets": snapshot["assets"],
    }
    write_state(args.state, state)
    print(json.dumps({
        "status": "prepared",
        "release_id": state["release_id"],
        "tag": state["tag"],
        "assets": state["assets"],
        "downloaded": {name: str(path) for name, path in paths.items()},
    }, sort_keys=True))


def check_locked(repo, state, directory, *, draft):
    verify_tag(state["tag"], state["approved_commit"])
    release = release_by_id(repo, state["release_id"])
    actual = asset_snapshot(release, state["tag"], state["release_id"])
    require_assets_equal(actual, state)
    if draft:
        require_draft(release, state["release_id"])
    else:
        require_published(release, state["release_id"])
    paths = download_snapshot(repo, state, directory)
    require_manifest_digest(
        paths[MANIFEST_ASSET], state["source_manifest_sha256"], "rechecked source manifest"
    )
    # Repeat metadata and tag checks after reading the bytes.
    verify_tag(state["tag"], state["approved_commit"])
    release = release_by_id(repo, state["release_id"])
    actual = asset_snapshot(release, state["tag"], state["release_id"])
    require_assets_equal(actual, state)
    if draft:
        require_draft(release, state["release_id"])
    else:
        require_published(release, state["release_id"])
    return paths


def recheck(args):
    state = load_state(args.state)
    paths = check_locked(state["repo"], state, args.dir, draft=True)
    print(json.dumps({
        "status": "rechecked",
        "release_id": state["release_id"],
        "assets": state["assets"],
        "downloaded": {name: str(path) for name, path in paths.items()},
    }, sort_keys=True))


def publish(args):
    state = load_state(args.state)
    repo = state["repo"]
    paths = check_locked(repo, state, args.dir, draft=True)
    # Final check immediately before the ID-bound publish request.
    verify_tag(state["tag"], state["approved_commit"])
    release = release_by_id(repo, state["release_id"])
    actual = asset_snapshot(release, state["tag"], state["release_id"])
    require_assets_equal(actual, state)
    require_draft(release, state["release_id"])

    updated = gh_api([
        "--method", "PATCH",
        f"repos/{repo}/releases/{state['release_id']}",
        "-F", "draft=false",
    ])
    published = asset_snapshot(updated, state["tag"], state["release_id"])
    require_assets_equal(published, state)
    require_published(updated, state["release_id"])
    # The response reflects post-publish state; record tag state again for the audit log.
    verify_tag(state["tag"], state["approved_commit"])
    print(json.dumps({
        "status": "published",
        "release_id": state["release_id"],
        "tag": state["tag"],
        "assets": state["assets"],
        "verified_before_publish": {name: str(path) for name, path in paths.items()},
    }, sort_keys=True))


def readback(args):
    state = load_state(args.state)
    paths = check_locked(state["repo"], state, args.dir, draft=False)
    print(json.dumps({
        "status": "readback_ok",
        "release_id": state["release_id"],
        "tag": state["tag"],
        "assets": state["assets"],
        "downloaded": {name: str(path) for name, path in paths.items()},
    }, sort_keys=True))


def build_parser():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)

    prep = sub.add_parser("prepare", help="lock draft IDs/digests, verify tag, download both assets")
    prep.add_argument("--repo", required=True)
    prep.add_argument("--tag", required=True)
    prep.add_argument("--approved-commit", required=True)
    prep.add_argument("--apk-sha256", required=True)
    prep.add_argument("--source-manifest-sha256", required=True)
    prep.add_argument("--state", required=True)
    prep.add_argument("--dir", required=True)
    prep.set_defaults(func=prepare)

    for name, func in (("recheck", recheck), ("publish", publish), ("readback", readback)):
        cmd = sub.add_parser(name)
        cmd.add_argument("--state", required=True)
        cmd.add_argument("--dir", required=True)
        cmd.set_defaults(func=func)
    return parser


def main():
    args = build_parser().parse_args()
    try:
        args.func(args)
    except GateError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
