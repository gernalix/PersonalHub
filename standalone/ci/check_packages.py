"""Inspect real outputs for every product and make missing tests an error."""
import os
import xml.etree.ElementTree as ET
from pathlib import Path
from zipfile import ZipFile


def single(directory, pattern):
    candidates = list(directory.glob(pattern))
    if len(candidates) != 1:
        raise SystemExit(f"Expected one {pattern} in {directory}, found {len(candidates)}")
    return candidates[0]


def verify_package(path, personal, app_id, worker):
    with ZipFile(path) as archive:
        dex = [file for file in archive.namelist() if file.endswith(".dex")]
        if not dex:
            raise SystemExit(f"No DEX in {path}")
        code = [archive.read(file) for file in dex]
        for component in ("settings/SettingsActivity", "backup/BackupEngine", "backup/AutoBackupWorker", "storage/ProfileStore", "storage/EpochMillis"):
            descriptor = f"Lcom/gernalix/common/{component};".encode()
            if not any(descriptor in part for part in code):
                raise SystemExit(f"Missing {component} in {path}")
        if worker and not any(("L" + worker.replace(".", "/") + ";").encode() in part for part in code):
            raise SystemExit(f"Declared worker missing from {path}")
        for neighbor in ids - {app_id}:
            for marker in (neighbor.encode(), neighbor.replace(".", "/").encode(), neighbor.encode("utf-16le")):
                if any(marker in part for part in code) or any(
                    marker in archive.read(name) for name in archive.namelist() if name.endswith("AndroidManifest.xml")
                ):
                    raise SystemExit(f"Application reference across packages in {path}")
        if not any(os.environ["GITHUB_SHA"].encode() in part for part in code):
            raise SystemExit(f"Missing source revision in {path}")
        if personal != any(b"Lcom/gernalix/personal/" in part for part in code):
            raise SystemExit(f"Unexpected distribution in {path}")
        if not personal:
            for name in archive.namelist():
                if name.endswith((".dex", ".pb", ".xml")):
                    data = archive.read(name).lower()
                    if any(token in data for token in (b"personal_bridge", b"databridge", b"data bridge")):
                        raise SystemExit(f"Personal service in {path}")


products = sorted(Path("apps").glob("*/product.properties"))
if not products:
    raise SystemExit("No applications")
identities = {item: next(line[3:] for line in item.read_text().splitlines() if line.startswith("id=")) for item in products}
ids = set(identities.values())
if len(ids) != len(products):
    raise SystemExit("Product identities must be unique")
for item in products:
    outputs = item.parent / "build/outputs"
    worker = next((line.split("=", 1)[1] for line in item.read_text().splitlines() if line.startswith("requiredWorker=")), "")
    verify_package(single(outputs, "apk/personal/debug/*.apk"), True, identities[item], worker)
    verify_package(single(outputs, "bundle/playRelease/*.aab"), False, identities[item], worker)
    print(f"{item.parent.name}: shared settings in personal and Play, personal code excluded from Play")

reports = []
for module in ("storage", "backup"):
    module_reports = list(Path(module, "build/test-results/testDebugUnitTest").glob("TEST-*.xml"))
    if not module_reports:
        raise SystemExit(f"Missing test reports from {module}")
    reports.extend(module_reports)
for item in products:
    if (item.parent / "src/test").is_dir():
        results = list((item.parent / "build/test-results/testPersonalDebugUnitTest").glob("TEST-*.xml"))
        if not results:
            raise SystemExit(f"Missing product tests for {item.parent.name}")
        reports.extend(results)
count = 0
for report in reports:
    suite = ET.parse(report).getroot()
    if any(int(suite.get(metric, "0")) for metric in ("failures", "errors", "skipped")):
        raise SystemExit(f"Invalid report {report.name}")
    count += int(suite.get("tests", "0"))
if not count:
    raise SystemExit("Missing backup tests")
print(f"{count} JVM tests passed, {len(products)} independently packaged applications")
