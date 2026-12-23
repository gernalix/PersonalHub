#!/usr/bin/env python3
from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import subprocess
import xml.etree.ElementTree as ET
from typing import Any

import android_target_preflight as preflight
import verify_apk_version


ROOT = Path(__file__).resolve().parents[1]
DEFAULT_METADATA = ROOT / "app/build/outputs/apk/debug/output-metadata.json"


PREVIEW_PACKAGE = "com.gernalix.personalhub.previewb"
PREVIEW_METADATA = ROOT / "app/build/outputs/apk/previewB/output-metadata.json"


class PixelApkError(RuntimeError):
    pass


def resolve_apk(metadata_path: Path = DEFAULT_METADATA) -> Path:
    metadata_path = metadata_path.expanduser().resolve()
    if not metadata_path.is_file():
        raise PixelApkError(f"apk metadata not found: {metadata_path}")
    try:
        payload = json.loads(metadata_path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        raise PixelApkError(f"invalid apk metadata: {metadata_path}") from exc

    elements = payload.get("elements") if isinstance(payload, dict) else None
    if not isinstance(elements, list):
        raise PixelApkError("apk metadata has no elements list")
    names = [
        str(item.get("outputFile")).strip()
        for item in elements
        if isinstance(item, dict) and str(item.get("outputFile") or "").strip()
    ]
    names = list(dict.fromkeys(names))
    if len(names) != 1:
        raise PixelApkError(f"expected exactly one apk, found {len(names)}")

    apk = (metadata_path.parent / names[0]).resolve()
    if not apk.is_file():
        raise PixelApkError(f"apk listed by metadata does not exist: {apk}")
    return apk


def verify_preview_b(apk: Path) -> None:
    """A demo must be offline and have a separate Android identity. Never relax the final gate."""
    try:
        version = (ROOT / "NV.txt").read_text(encoding="ascii").strip()
        result = subprocess.run(
            [verify_apk_version._apkanalyzer(), "manifest", "print", str(apk)],
            capture_output=True, check=True, text=True, timeout=30,
        )
        manifest = ET.fromstring(result.stdout)
    except (OSError, UnicodeError, ET.ParseError, subprocess.SubprocessError) as exc:
        raise PixelApkError("Cannot verify the preview manifest") from exc
    android = "{http://schemas.android.com/apk/res/android}"
    app = manifest.find("application")
    if (manifest.get("package") != PREVIEW_PACKAGE or manifest.get(android + "versionCode") != version
            or manifest.get(android + "versionName") != version or not version.isdecimal()
            or manifest.get(android + "sharedUserId") or manifest.find("instrumentation") is not None
            or app is None or app.get(android + "name") != "com.gernalix.personalhub.PreviewApplication"
            or app.get(android + "allowBackup") != "false"
            or app.get(android + "debuggable", "false") != "false"
            or app.get(android + "testOnly", "false") != "false"):
        raise PixelApkError("Expected the standalone PersonalHub B preview, installation blocked")
    allowed = {"android.permission.ACCESS_NETWORK_STATE", "android.permission.WAKE_LOCK",
               "android.permission.FOREGROUND_SERVICE", "android.permission.FOREGROUND_SERVICE_SPECIAL_USE",
               "android.permission.VIBRATE", PREVIEW_PACKAGE + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"}
    if any(n.tag.startswith("uses-permission") and n.get(android + "name") not in allowed for n in manifest):
        raise PixelApkError("Unexpected permission in the preview")
    for node in app:
        if node.tag == "provider" and not all(
            item.startswith(PREVIEW_PACKAGE + ".") for item in node.get(android + "authorities", "").split(";")
        ):
            raise PixelApkError("Preview provider outside its own package")
        if node.get(android + "permission") == "android.permission.BIND_NOTIFICATION_LISTENER_SERVICE":
            raise PixelApkError("Notification collector found in preview")
    components = {"activity", "activity-alias", "service", "receiver", "provider"}
    # Every other component must be explicitly private, independent of platform defaults.
    exposed = [node for node in app if node.tag in components and node.get(android + "exported") != "false"]
    if len(exposed) != 1:
        raise PixelApkError("Expected only the dedicated preview launcher")
    launcher = exposed[0]
    filters = launcher.findall("intent-filter")
    if (launcher.tag != "activity" or launcher.get(android + "name") != "com.gernalix.personalhub.PreviewActivity"
            or launcher.get(android + "exported") != "true" or launcher.get(android + "enabled", "true") != "true"
            or len(filters) != 1 or len(filters[0]) != 2 or
            {(child.tag, child.get(android + "name")) for child in filters[0]} != {
                ("action", "android.intent.action.MAIN"), ("category", "android.intent.category.LAUNCHER")
            }):
        raise PixelApkError("Expected an enabled preview launcher with only MAIN and LAUNCHER")


def resolve_pixel(*, timeout_s: float = 30.0) -> dict[str, str]:
    result = preflight.select_target("pixel", False, timeout_s=timeout_s)
    target = result.get("target") if isinstance(result, dict) else None
    if result.get("status") != "ok" or not isinstance(target, dict):
        reason = result.get("reason") if isinstance(result, dict) else "invalid_preflight_result"
        raise PixelApkError(f"physical Pixel unavailable: {reason or 'unknown'}")
    if target.get("kind") != "pixel" or not target.get("serial"):
        raise PixelApkError("preflight did not resolve the physical Pixel")
    return {str(key): str(value) for key, value in target.items() if value is not None}


def install(apk: Path, serial: str, *, timeout_s: float = 30.0, paired_rollback: bool = False, preview: bool = False) -> str:
    """Install one already-resolved APK on exactly one Pixel.

    APK installation can legitimately take far longer than the 30-second cap used
    by the generic ADB probe helper, especially over Wireless Debugging/Tailscale.
    Keep tool resolution centralized in android_target_preflight, but give the
    install subprocess the caller-requested timeout.
    """
    timeout_s = max(1.0, float(timeout_s))
    try:
        adb = preflight.resolve_tool("adb")
    except FileNotFoundError as exc:
        raise PixelApkError(str(exc)) from exc
    # Downgrade is reserved for an explicit paired APK/database rollback.
    if preview:
        if paired_rollback or os.environ.get("ANDROID_SERIAL") != serial:
            raise PixelApkError("Preview requires a separately verified Pixel serial and cannot be a rollback")
        owner = preflight.run_adb(["-s", serial, "shell", "am", "get-current-user"])
        if owner.returncode or owner.stdout.strip() != "0":
            raise PixelApkError("Preview requires the active owner profile")
    options = ["-R", "--user", "0"] if preview else ["-r"]
    args = [adb, "-s", serial, "install", *options] + (["-d"] if paired_rollback else []) + [str(apk)]
    try:
        result = subprocess.run(
            args,
            text=True,
            capture_output=True,
            check=False,
            timeout=timeout_s,
        )
    except subprocess.TimeoutExpired as exc:
        raise PixelApkError(f"adb_timeout: scoped install {apk}") from exc
    if result.returncode != 0:
        detail = (result.stderr or result.stdout or "adb install failed").strip()
        raise PixelApkError(detail[:1000])
    return (result.stdout or "").strip()


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Resolve a Gradle APK deterministically and optionally install it on the physical Pixel."
    )
    parser.add_argument("command", choices=("resolve", "install"), nargs="?", default="install")
    parser.add_argument("--metadata", type=Path)
    parser.add_argument("--preview-b", action="store_true", help="Fresh owner-only install of the offline B demo")
    parser.add_argument("--timeout", type=float, default=30.0)
    args = parser.parse_args(argv)
    timeout_s = max(1.0, args.timeout)

    try:
        apk = resolve_apk(args.metadata or (PREVIEW_METADATA if args.preview_b else DEFAULT_METADATA))
        if args.command == "resolve":
            print(json.dumps({"status": "ok", "apk": str(apk)}, sort_keys=True))
            return 0
        if args.preview_b:
            verify_preview_b(apk)
        else:
            verify_apk_version.verify_final_apk(apk)
        target = resolve_pixel(timeout_s=timeout_s)
        if args.preview_b:
            detail = install(apk, target["serial"], timeout_s=timeout_s, preview=True)
        else:
            detail = install(apk, target["serial"], timeout_s=timeout_s)
    except (PixelApkError, verify_apk_version.ApkVersionError) as exc:
        print(json.dumps({"status": "blocked", "reason": str(exc)}, sort_keys=True))
        return 2

    print(
        json.dumps(
            {
                "status": "ok",
                "apk": str(apk),
                "serial": target["serial"],
                "model": target.get("model"),
                "install": detail or "Success",
            },
            sort_keys=True,
        )
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
