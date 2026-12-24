"""Replay all packaged DAR entrances using the independent Python and Kotlin importers."""
import csv
import gzip
import hashlib
import os
from pathlib import Path
import re
import subprocess
import sys
import xml.etree.ElementTree as ET

from ci_optional_android import hosted, require

CLASS = "com.gernalix.personalhub.core.location.CopenhagenSnapshotTest"
EXPECTED = {"allCurrentEntrancesRoundTrip"}


def export_pages(bundled, folder):
    """Reconstruct the original DAR edition as WFS-shaped CSV, never as a live download."""
    print("Replaying the packaged DAR edition. Row identifiers are synthetic.", flush=True)
    header = ["FID", "objectid", "vejnavn", "husnummer", "husbogstav",
              "postnummer", "postdistrikt", "longitude", "latitude"]
    pages, count = [], 0
    stream = None
    try:
        with gzip.open(bundled, "rt", encoding="utf-8") as source:
            for line in source:
                street, district, entrances = line.rstrip("\n").split("\t")
                zip_code, city = district.split(" ", 1)
                for entry in entrances.split():
                    if count % 20000 == 0:
                        if stream:
                            stream.close()
                        pages.append(folder / f"public-dar-{count}.csv")
                        stream = pages[-1].open("x", encoding="utf-8", newline="")
                        rows = csv.writer(stream, lineterminator="\n")
                        rows.writerow(header)
                    house, lat, lon = entry.split(",")
                    number, letter = re.fullmatch(r"([0-9]+)([A-ZÆØÅ]?)", house).groups()
                    count += 1
                    rows.writerow([f"qa.{count}", count, street, number, letter, zip_code, city, lon, lat])
    finally:
        if stream:
            stream.close()
    require(73000 <= count <= 140000, "Incomplete recorded DAR edition")
    packed = folder / "copenhagen.tsv.gzip"
    subprocess.run([sys.executable, "-B", "core/location/tools/pack_copenhagen_addresses.py",
                    "--count", str(count), "--output", packed, *pages], check=True)
    require(gzip.decompress(packed.read_bytes()) == gzip.decompress(bundled.read_bytes()),
            "Independent address repack differs from packaged edition")
    print("PASS DAR archive round trip", count, "addresses", len(pages), "pages", flush=True)


def check_report(report):
    cases = list(ET.parse(report).iter("testcase"))
    require(len(cases) == len(EXPECTED) and {case.attrib["name"] for case in cases} == EXPECTED
            and all(case.attrib["classname"] == CLASS and
                    not any(child.tag in ("failure", "error", "skipped") for child in case) for case in cases),
            "Require the address import JVM test without skips")
    for name in sorted(EXPECTED):
        print(f"PASS {CLASS}#{name}", flush=True)


def prepare():
    require(hosted(), "Only a disposable PersonalHub runner may run the address replay")
    root = Path(os.environ["RUNNER_TEMP"])
    source = root / "address-inputs"
    source.mkdir(mode=0o700)
    bundled = Path("core/location/src/main/assets/addresses/copenhagen.tsv.gzip")
    digest = hashlib.sha256(bundled.read_bytes()).hexdigest()
    require(digest in Path("core/location/ADDRESSES.md").read_text(), "Bundled address digest mismatch")
    export_pages(bundled, source)
    report = Path(f"core/location/build/test-results/testDebugUnitTest/TEST-{CLASS}.xml")
    subprocess.run([sys.executable, "tools/android_test_history.py", "run-junit", "--environment", "github-actions",
                    "--git-sha", os.environ["GITHUB_SHA"], "--report", report, "--log", root / "addresses.log",
                    "--", "./gradlew", "--no-daemon", "--no-build-cache", "--console=plain", "--max-workers=2",
                    ":core:location:testDebugUnitTest", "--tests", CLASS], check=True,
                   env={**os.environ, "PH_DAR_SOURCES": str(source)})
    check_report(report)
