"""PersonalHub safeguards and evidence for the official Android CLI skill.

The agent interprets the XML. This module never runs an agent, starts an AVD,
builds the app, clears data, takes screenshots or replays UI commands.
"""
from __future__ import annotations

import hashlib
import json
import math
import os
from pathlib import Path
import re
import subprocess
import xml.etree.ElementTree as ET
import zlib

ROOT = Path(__file__).resolve().parents[1]
QA = "com.gernalix.personalhub.qa"
RUNNER = "androidx.test.runner.AndroidJUnitRunner"
ANDROID = "{http://schemas.android.com/apk/res/android}"

# The visible labels alone cannot prove the event ID or the visit session.
# These are the aggregate rows returned by tools/fixtures/journeys/{timer,places}.sql.
DATA_CHECKS = {
    "timer-event-since-when": {
        "oracle.json": dict(events=1, counters=1, exact_links=1),
    },
    "places-manual-visit": {
        "open.json": dict(places=1, events=1, sessions=1, arrivals=1, departures=0, ordered=None, locations=0),
        "oracle.json": dict(places=1, events=2, sessions=1, arrivals=1, departures=1, ordered=1, locations=0),
    },
}


def git_file(commit: str, path: str) -> bytes:
    if not isinstance(commit, str) or not re.fullmatch(r"[a-f0-9]{40}", commit):
        raise ValueError("Full Git SHA required")
    return subprocess.check_output(["git", "-C", str(ROOT), "show", f"{commit}:{path}"],
                                   timeout=10, stderr=subprocess.DEVNULL)


def check_manifest(apk: Path, version: str, *, test: bool = False) -> None:
    from verify_apk_version import _apkanalyzer

    if not apk.is_file() or apk.suffix != ".apk":
        raise ValueError("Missing APK")
    raw = subprocess.check_output([_apkanalyzer(), "manifest", "print", str(apk)],
                                  stderr=subprocess.PIPE, timeout=30)
    try:
        manifest = ET.fromstring(raw)
    except ET.ParseError as error:
        raise ValueError("Malformed packaged manifest") from error
    if manifest.get("package") != (QA + ".test" if test else QA):
        raise ValueError("Not the isolated QA package")
    runners = manifest.findall("instrumentation")
    if test:
        if (len(runners) != 1 or runners[0].get(ANDROID + "targetPackage") != QA
                or runners[0].get(ANDROID + "name") != RUNNER):
            raise ValueError("Wrong instrumentation target")
    elif (runners or not re.fullmatch(r"[1-9][0-9]*", version)
          or any(manifest.get(ANDROID + key) != version for key in ("versionName", "versionCode"))):
        raise ValueError("Expected QA build version from the APK commit")


def private_avd(serial: str) -> str:
    import android_emulator_control as control

    if not re.fullmatch(r"emulator-[0-9]+", serial):
        raise ValueError("A physical target is never permitted")
    state = control.status()
    target = state.get("target") or {}
    if state.get("status") != "ready" or target.get("serial") != serial or target.get("kind") != "emulator":
        raise ValueError("Expected the ready Pixel_8a from the control facade")
    # start can reuse an already running AVD. Verify its actual private image,
    # not only the caller's environment or the AVD name.
    directory = os.environ.get("PERSONALHUB_EMULATOR_DATA_DIR")
    pids = control.preflight.pixel_8a_pids()
    if not directory or len(pids) != 1:
        raise ValueError("One isolated AVD with private userdata required")
    data = Path(directory).resolve(strict=True)
    args = Path(f"/proc/{pids[0]}/cmdline").read_bytes().split(b"\0")
    if (data.stat().st_uid != os.getuid() or data.stat().st_mode & 0o077
            or (b"-data", os.fsencode(data / "userdata.img")) not in zip(args, args[1:])):
        raise ValueError("AVD userdata does not match the private session")
    return state["adb"]


def checked_target(serial: str, apk: Path, apk_commit: str, test_apk: Path | None, install: bool) -> dict:
    from android_shortcut_alias_smoke import require_installed_artifact
    from android_test_history import digest

    adb = private_avd(serial)
    version = git_file(apk_commit, "NV.txt").decode().strip()
    artifacts = {QA: apk}
    if test_apk:
        artifacts[QA + ".test"] = test_apk
    hashes = {package: digest(path) for package, path in artifacts.items()}
    for package, path in artifacts.items():
        check_manifest(path, version, test=package != QA)

    def query(*args: str) -> str:
        return subprocess.check_output([adb, "-s", serial, "shell", *args], timeout=15,
                                       stderr=subprocess.PIPE, text=True).strip()

    if query("getprop", "ro.kernel.qemu") != "1" or query("am", "get-current-user") != "0":
        raise ValueError("Unexpected guest or Android user")
    production = QA.removesuffix(".qa")
    packages = query("pm", "list", "packages", "-u", production).splitlines()
    present = {line.removeprefix("package:") for line in packages}
    if not present.issubset({QA, QA + ".test"}) or (install and present):
        raise ValueError("Existing package or unexpected package-manager response")
    if install:
        rows = query("df", "-k", "/data").splitlines()
        columns = rows[-1].split() if rows else []
        if len(columns) < 4 or not columns[3].isdigit():
            raise ValueError("Cannot verify guest space")
        available = int(columns[3]) * 1024
        if available < 3 * sum(path.stat().st_size for path in artifacts.values()):
            raise ValueError("Insufficient guest space for staging and extraction")
    for package, path in artifacts.items():
        if install:
            if private_avd(serial) != adb or digest(path) != hashes[package]:
                raise ValueError("Target or APK changed before install")
            # -R refuses replacement even if the package appeared since the check.
            subprocess.run([adb, "-s", serial, "install", "-t", "-R", str(path)],
                           check=True, capture_output=True, timeout=120)
        if require_installed_artifact(adb, serial, package, path) != hashes[package]:
            raise ValueError("Installed bytes changed")
    return dict(device_kind="emulator", serial=serial, device_model=query("getprop", "ro.product.model"),
                android_api=query("getprop", "ro.build.version.sdk"), app_id=QA,
                app_version=version, variant="qa", apk_sha256=hashes[QA],
                test_apk_sha256=hashes.get(QA + ".test"), apk_commit=apk_commit,
                environment="Fedora", git_sha=apk_commit)


def definition(scenario: str, commit: str) -> tuple[str, list[str], str]:
    if not isinstance(scenario, str) or not re.fullmatch(r"[a-z][a-z0-9-]+", scenario):
        raise ValueError("Invalid Journey name")
    xml = git_file(commit, f"app/src/journeysTest/{scenario}.journey.xml")
    root = ET.fromstring(xml)
    actions = root.findall("./actions/action")
    steps = [(a.text or "").strip() for a in actions]
    if (root.tag != "journey" or not root.get("name") or [n.tag for n in root] != ["description", "actions"]
            or len(actions) != len(root[1]) or not steps or any(len(a) for a in actions)
            or any(not s or "\n" in s for s in steps)
            or not any(s.lower().startswith(("check ", "verify ")) for s in steps)):
        raise ValueError("Incomplete Journey XML")
    return root.attrib["name"], steps, hashlib.sha256(xml).hexdigest()


def intact_capture(picture: Path) -> bool:
    """Reject a partial transfer or corrupt PNG without needing an image library."""
    data = picture.read_bytes()
    if not data.startswith(b"\x89PNG\r\n\x1a\n\0\0\0\rIHDR") or len(data) < 57:
        return False
    if not int.from_bytes(data[16:20], "big") or not int.from_bytes(data[20:24], "big"):
        return False
    offset, pixels = 8, False
    while offset + 12 <= len(data):
        size = int.from_bytes(data[offset:offset + 4], "big")
        tag = data[offset + 4:offset + 8]
        end = offset + 8 + size
        if end + 4 > len(data) or zlib.crc32(data[offset + 4:end]) != int.from_bytes(data[end:end + 4], "big"):
            return False
        offset = end + 4
        if tag == b"IEND":
            return pixels and size == 0 and offset == len(data)
        if tag == b"IDAT" and size:
            pixels = True
    return False


def read_result(directory: Path, raw: dict) -> tuple[dict, str, list[tuple], list[tuple]]:
    """Validate a private Android CLI agent report against its exact committed XML."""
    from android_test_history import digest

    if not isinstance(raw, dict):
        raise ValueError("Expected a run manifest")
    keys = ("scenario", "git_sha", "apk_commit", "app_version", "apk_sha256", "device_model",
            "android_api", "provider", "model", "environment", "app_id", "variant", "device_kind", "serial")
    if any(not isinstance(raw.get(k), str) or not raw[k].strip() or len(raw[k]) > 120 for k in keys):
        raise ValueError("Missing Journey context")
    context = {k: raw[k] for k in keys}
    if (raw["app_id"] != QA or raw["variant"] != "qa" or raw["device_kind"] != "emulator"
            or not re.fullmatch("emulator-[0-9]+", raw["serial"])
            or not re.fullmatch("[0-9a-f]{64}", raw["apk_sha256"])
            or raw["app_version"] != git_file(raw["apk_commit"], "NV.txt").decode().strip()):
        raise ValueError("Invalid QA artifact context")
    status = raw.get("status")
    if status not in ("PASS", "FAIL", "INCOMPLETE"):
        raise ValueError("Missing Journey result")
    scenario = raw["scenario"]
    name, steps, xml_hash = definition(scenario, raw["git_sha"])
    context.update(journey_sha256=xml_hash, reported_status=status, expected_steps=len(steps))
    if "font_scale" in raw:
        font = raw["font_scale"]
        if type(font) not in (int, float) or not 0 < font < math.inf:
            raise ValueError("Invalid font scale")
        context["font_scale"] = font
    samples = []
    for key, unit in (("duration_ms", "ms"), ("tokens", "tokens"),
                      ("cached_input_tokens", "tokens"), ("cost_usd", "USD")):
        value = raw.get(key)
        if value is None and key != "duration_ms":
            continue
        if (type(value) not in (int, float) or not 0 <= value <= 2**53 - 1
                or (unit == "tokens" and type(value) is not int) or (key == "duration_ms" and value == 0)):
            raise ValueError("Invalid Journey measurement")
        samples.append((scenario.split("-", 1)[0], "journey_" + key, value, unit, "JOURNEY"))
        context[key] = value
    if context.get("cached_input_tokens", 0) > context.get("tokens", 0):
        raise ValueError("Cached inputs exceed the total token count")
    if "token_scope" in raw:
        if raw["token_scope"] not in ("run", "session_window") or "tokens" not in context:
            raise ValueError("Invalid token attribution")
        context["token_scope"] = raw["token_scope"]

    # Keep only relative names and digests. Commands, screenshots and comments
    # are private files. No free-form assertion text enters the history.
    evidence = {}
    checks = DATA_CHECKS.get(scenario, {})
    for filename in ("report.md", "commands.log", "metrics.json", "android.log", *checks):
        path = directory / filename
        if path.is_symlink():
            raise ValueError("External evidence")
        if path.is_file() and path.stat().st_size:
            evidence[filename] = digest(path)
    report = (directory / "report.md").read_text() if "report.md" in evidence else ""
    sections = re.split(r"^### Action: ", report, flags=re.M)
    complete = (sections[0].startswith(f"# Journey: {name}\n") and len(sections) == len(steps) + 1
                and "commands.log" in evidence)
    cases = []
    failed = "❌" in report
    for index, action in enumerate(steps, 1):
        part = sections[index] if index < len(sections) else ""
        header, _, body = part.partition("\n")
        passed = header.rstrip() == action + " ✅"
        if action.lower().startswith(("check ", "verify ")):
            filename = f"step-{index:02d}.png"
            picture = directory / filename
            if (f"]({filename})" in body and not picture.is_symlink()
                    and picture.is_file() and intact_capture(picture)):
                evidence[filename] = digest(picture)
            passed = passed and filename in evidence
        else:
            passed = passed and ("**Commands**" in body or "**Comment**" in body)
        complete = complete and passed
        outcome = "FAIL" if header.rstrip() == action + " ❌" else "PASS" if passed else "INCOMPLETE"
        cases.append((f"{scenario}#{index:02d}", outcome, None))
    for filename, expected in checks.items():
        try:
            rows = json.loads((directory / filename).read_text()) if filename in evidence else None
        except (ValueError, UnicodeError):
            rows = None
        if (not isinstance(rows, list) or len(rows) != 1 or not isinstance(rows[0], dict)
                or rows[0].keys() != expected.keys()
                or any(v is not None and type(v) is not int for v in rows[0].values())):
            verdict = "INCOMPLETE"
        else:
            verdict = "PASS" if rows == [expected] else "FAIL"
        context.setdefault("data_checks", {})[filename] = verdict
        failed |= verdict == "FAIL"
        complete &= verdict == "PASS"
    if failed or status == "FAIL":
        status = "FAIL"
    elif not complete:
        status = "INCOMPLETE"
    context["evidence"] = evidence
    return context, status, cases, samples
