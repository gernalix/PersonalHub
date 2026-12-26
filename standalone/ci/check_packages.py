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


def verify_package(path, personal):
    with ZipFile(path) as archive:
        dex = [file for file in archive.namelist() if file.endswith(".dex")]
        if not dex:
            raise SystemExit(f"No DEX in {path}")
        code = [archive.read(file) for file in dex]
        if not any(b"Lcom/gernalix/common/settings/SettingsActivity;" in part for part in code):
            raise SystemExit(f"Missing settings in {path}")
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
for item in products:
    outputs = item.parent / "build/outputs"
    verify_package(single(outputs, "apk/personal/debug/*.apk"), True)
    verify_package(single(outputs, "bundle/playRelease/*.aab"), False)
    print(f"{item.parent.name}: shared settings in personal and Play, personal code excluded from Play")

reports = list(Path("backup/build/test-results/testDebugUnitTest").glob("TEST-*.xml"))
count = 0
for report in reports:
    suite = ET.parse(report).getroot()
    if any(int(suite.get(metric, "0")) for metric in ("failures", "errors", "skipped")):
        raise SystemExit(f"Invalid report {report.name}")
    count += int(suite.get("tests", "0"))
if not count:
    raise SystemExit("Missing backup tests")
print(f"{count} JVM tests passed, {len(products)} independently packaged applications")
