"""Measure APK/AAB ZIP payloads without extracting files or counting split savings twice."""

import argparse
from datetime import datetime, timezone
from hashlib import file_digest
import json
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import zipfile


BASELINES = Path(__file__).resolve().parents[1] / "docs" / "artifact-size"


def component(name, kind):
    if kind == "aab":
        module, _, relative = name.partition("/")
        if module == "BUNDLE-METADATA":
            return "BUNDLE-METADATA/" + relative.split("/", 1)[0]
        if relative and module != "META-INF":
            name = relative
    if name.startswith("lib/") and name.endswith(".so"):
        return name
    if re.fullmatch(r"(?:dex/)?classes(?:[0-9]+)?\.dex", name):
        return "dex"
    if name in {"resources.arsc", "resources.pb"} or name.startswith("res/"):
        return "resources"
    if name.startswith("assets/"):
        return "assets/" + name.split("/", 2)[1]
    return "other entries"


def measure(path):
    kind = path.suffix.lower().lstrip(".")
    if kind not in {"apk", "aab"}:
        raise ValueError("expected an APK or AAB")
    groups = {}
    with zipfile.ZipFile(path) as archive:
        for entry in archive.infolist():
            totals = groups.setdefault(component(entry.filename, kind), [0, 0])
            totals[0] += entry.compress_size
            totals[1] += entry.file_size
    size = path.stat().st_size
    overhead = size - sum(pair[0] for pair in groups.values())
    return {"kind": kind, "bytes": size, "archive_overhead": overhead,
            "components": dict(sorted(groups.items()))}


def compare(current, previous):
    if current["kind"] != previous["kind"]:
        raise ValueError("baseline must use the same artifact format")
    names = current["components"].keys() | previous["components"].keys()
    changes = {name: current["components"].get(name, [0])[0] -
               previous["components"].get(name, [0])[0] for name in names}
    changes["archive overhead"] = current["archive_overhead"] - previous["archive_overhead"]
    delta = current["bytes"] - previous["bytes"]
    threshold = max(2 * 1024**2, round(previous["bytes"] * 0.03))
    return {"delta_bytes": delta, "warning_threshold_bytes": threshold, "warning": delta >= threshold,
            "largest_increases": sorted(((k, v) for k, v in changes.items() if v > 0),
                                        key=lambda item: (-item[1], item[0]))[:8]}


def report(path, baseline):
    result = measure(path)
    if baseline:
        previous = json.loads(baseline.read_text()) if baseline.suffix == ".json" else measure(baseline)
        result["comparison"] = compare(result, previous)
    return result


def release_summary(path, reference):
    result = report(path, BASELINES / reference)
    change = result["comparison"]
    level = "WARNING" if change["warning"] else "OK"
    print(f"ARTIFACT_SIZE={level} bytes={result['bytes']} delta={change['delta_bytes']:+d} "
          f"largest_increases={json.dumps(change['largest_increases'])}", file=sys.stderr)


def record_release(path, result, version):
    from android_test_history import DEFAULT_DB

    with path.open("rb") as stream:
        digest = file_digest(stream, "sha256").hexdigest()
    variant = "private-minified" if result["kind"] == "apk" else "play"
    session = f"release-size-{variant}-{version}-{digest}"
    parent = DEFAULT_DB.parent / "profiling"
    parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    directory = parent / session
    if not directory.exists():
        with tempfile.TemporaryDirectory(dir=parent) as temporary:
            staged = Path(temporary) / session
            staged.mkdir(mode=0o700)
            (staged / "scenario.txt").write_text("Measure ZIP central-directory payload lengths and full signed artifact bytes.\n")
            sizes = {k: v for k, v in result.items() if k != "comparison"}
            (staged / "sizes.json").write_text(json.dumps(sizes, indent=2) + "\n")
            manifest = {
                "session_id": session, "experiment": "release-size", "arm": variant, "status": "MEASURED",
                "observed_at_utc": datetime.now(timezone.utc).isoformat(), "device": {"kind": "host"},
                "app_id": "com.gernalix.personalhub", "app_version": str(version), "variant": variant,
                "apk_sha256": digest if result["kind"] == "apk" else None,
                "scenario": {"name": "release-artifact-size", "version": 1, "file": "scenario.txt"},
                "conditions": {"artifact_sha256": digest}, "findings": {},
                "evidence": ["scenario.txt", "sizes.json"],
                "samples": [{"phase": "packaged", "repetition": 1, "metric": "artifact_bytes",
                             "unit": "bytes", "value": result["bytes"], "tool": "stat", "evidence": "sizes.json"}],
            }
            (staged / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")
            try:
                staged.rename(directory)
            except OSError:
                if not (directory / "manifest.json").is_file():
                    raise
    importer = Path(__file__).with_name("profiling") / "history.py"
    return int(subprocess.check_output([sys.executable, importer, directory / "manifest.json"], text=True))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("artifact", type=Path)
    parser.add_argument("--baseline", type=Path, help="previous comparable APK/AAB or its JSON report")
    parser.add_argument("--record-version", type=int, help="record this final private APK or Play AAB in local QA history")
    args = parser.parse_args()
    result = report(args.artifact, args.baseline)
    if args.record_version is not None:
        if args.record_version < 1:
            parser.error("release version must be positive")
        result["qa_run_id"] = record_release(args.artifact, result, args.record_version)
    print(json.dumps(result, indent=2))
