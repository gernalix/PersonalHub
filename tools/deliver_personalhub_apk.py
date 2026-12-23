#!/usr/bin/env python3
"""Deliver the verified final APK as a document to the Personal Hub channel."""

from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import stat
import subprocess
import sys
import tempfile
from pathlib import Path

from verify_apk_version import verify_final_apk


DEV_RELEASE_TAG = "personalhub-dev-apk"
DEV_RELEASE_TITLE = "PersonalHub development APK"
REPO = "gernalix/PersonalHub"
REPO_ROOT = Path(__file__).resolve().parents[1]


def _command(args: list[str]) -> tuple[list[str], dict[str, str]]:
    environment = {k: v for k, v in os.environ.items()
                   if not k.startswith(("OP_", "BW_", "BWS_"))}
    if args[0] == "gh":
        for name in ("GH_TOKEN", "GITHUB_TOKEN", "GH_ENTERPRISE_TOKEN", "GITHUB_ENTERPRISE_TOKEN",
                     "BWS_ACCESS_TOKEN", "GH_DEBUG", "DEBUG"):
            environment.pop(name, None)
        args = [str(Path.home() / ".local/bin/op-credential"), "--ref", "FEDORA_GITHUB_ENV",
                "--var", "GH_TOKEN=GITHUB_TOKEN", "--", "/usr/bin/gh", *args[1:]]
    return args, environment


def _run(args: list[str]) -> subprocess.CompletedProcess[str]:
    command, environment = _command(args)
    return subprocess.run(command, env=environment, check=True, text=True, capture_output=True)


def _repo_visibility() -> tuple[bool, str]:
    result = _run(["gh", "repo", "view", REPO, "--json", "isPrivate,visibility"])
    payload = json.loads(result.stdout)
    return payload["isPrivate"] is True, str(payload["visibility"])


def _head_sha() -> str:
    return _run(["git", "-C", str(REPO_ROOT), "rev-parse", "HEAD"]).stdout.strip()


def _release_url(release_tag: str = DEV_RELEASE_TAG) -> str:
    result = _run(["gh", "release", "view", release_tag, "--repo", REPO, "--json", "url"])
    return str(json.loads(result.stdout)["url"])


def _existing_assets(release_tag: str = DEV_RELEASE_TAG) -> list[str]:
    result = _run(["gh", "release", "view", release_tag, "--repo", REPO, "--json", "assets"])
    payload = json.loads(result.stdout)
    return [asset["name"] for asset in payload.get("assets", []) if asset.get("name", "").endswith(".apk")]


def _release_exists(release_tag: str = DEV_RELEASE_TAG) -> bool:
    command, environment = _command(["gh", "release", "view", release_tag, "--repo", REPO])
    result = subprocess.run(
        command,
        env=environment,
        text=True,
        capture_output=True,
    )
    return result.returncode == 0


def _release_notes(version: str, commit: str) -> str:
    return f"Current PersonalHub debug APK: version={version}, commit={commit}."


def _ensure_release(
    version: str,
    commit: str,
    *,
    release_tag: str = DEV_RELEASE_TAG,
    release_title: str = DEV_RELEASE_TITLE,
) -> None:
    if _release_exists(release_tag):
        return
    _run([
        "gh",
        "release",
        "create",
        release_tag,
        "--repo",
        REPO,
        "--title",
        release_title,
        "--notes",
        _release_notes(version, commit),
        "--prerelease",
        "--target",
        commit,
    ])


def _update_release_metadata(
    version: str,
    commit: str,
    *,
    release_tag: str = DEV_RELEASE_TAG,
    release_title: str = DEV_RELEASE_TITLE,
) -> None:
    _run([
        "gh",
        "release",
        "edit",
        release_tag,
        "--repo",
        REPO,
        "--title",
        release_title,
        "--notes",
        _release_notes(version, commit),
        "--prerelease",
    ])


def publish_release_asset(
    apk_path: Path,
    version: str,
    *,
    release_tag: str = DEV_RELEASE_TAG,
    release_title: str = DEV_RELEASE_TITLE,
) -> tuple[str, bool, str]:
    is_private, visibility = _repo_visibility()
    if not is_private or visibility != "PRIVATE":
        raise RuntimeError("Personal APKs require a verified private destination")
    commit = _head_sha()
    _ensure_release(
        version,
        commit,
        release_tag=release_tag,
        release_title=release_title,
    )

    # Keep the last known-good APK until the replacement upload succeeds. This
    # makes retries safe and avoids leaving the stable prerelease without an APK.
    previous_assets = _existing_assets(release_tag)
    asset_name = f"PersonalHub-{version}-{commit[:12]}.apk"
    with tempfile.TemporaryDirectory(prefix="personalhub-apk-") as temp_dir:
        staged_apk = Path(temp_dir) / asset_name
        shutil.copyfile(apk_path, staged_apk)
        _run([
            "gh",
            "release",
            "upload",
            release_tag,
            str(staged_apk),
            "--repo",
            REPO,
            "--clobber",
        ])

    for previous_asset in previous_assets:
        if previous_asset == asset_name:
            continue
        _run([
            "gh",
            "release",
            "delete-asset",
            release_tag,
            previous_asset,
            "--repo",
            REPO,
            "-y",
        ])

    # Only advertise the new version/commit after the new asset is known to be
    # present. If upload failed, the old asset and its metadata remain usable.
    _update_release_metadata(
        version,
        commit,
        release_tag=release_tag,
        release_title=release_title,
    )
    return _release_url(release_tag), is_private, visibility


def _channel_id() -> int:
    """Use only the owner's out-of-tree file. Never infer a chat from the repository."""
    path = Path.home() / ".config/personalhub/telegram-channel-id"
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    with os.fdopen(fd, "r", encoding="ascii") as channel:
        info = os.fstat(channel.fileno())
        if (not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid()
                or stat.S_IMODE(info.st_mode) != 0o600 or info.st_size > 32):
            raise RuntimeError("Expected a private owner-only Telegram channel file")
        value = channel.read().strip()
    if not re.fullmatch(r"-100[0-9]{9,12}", value):
        raise RuntimeError("Invalid Telegram channel ID")
    return int(value)


def deliver(
    apk_path: Path,
    version: str,
    *,
    telegram_title: str,
) -> str:
    if not apk_path.is_file():
        raise FileNotFoundError(str(apk_path))
    verify_final_apk(apk_path, declared_version=version)
    from telegram_notify import send_file

    send_file(
        apk_path,
        telegram_title,
        f"PersonalHub APK {version}",
        chat_id=_channel_id(),
    )
    return "telegram_file"


def main() -> int:
    parser = argparse.ArgumentParser(description="Attach the final APK to the Personal Hub Telegram channel.")
    parser.add_argument("apk", type=Path)
    parser.add_argument("--version", required=True)
    parser.add_argument("--telegram-title", default="PersonalHub APK")
    args = parser.parse_args()
    try:
        result = deliver(args.apk, args.version, telegram_title=args.telegram_title)
    except Exception as exc:
        print(f"ERROR: {type(exc).__name__}: {exc}", file=sys.stderr)
        return 1
    print(f"OK {result}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
