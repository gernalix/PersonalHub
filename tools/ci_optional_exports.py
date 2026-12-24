"""Verify the documented auto-export scenarios in disposable runner storage."""
from contextlib import contextmanager
import csv
import json
import os
from pathlib import Path
import subprocess
import sys

from ci_optional_android import hosted, require, run

SCRIPTS = Path("tools/profiling/auto_export")


def verify_matrix(source, label):
    # Three repetitions of each real service measurement. Baseline in the
    # timeline simulation itself is a single zero-duration reference.
    loads = ("light", "moderate", "intensive")
    cells = [(size, load) for size in (50, 150, 500) for load in loads]
    policies = ("baseline", "plain-each", "age-each", "age-5", "age-30",
                "age-60", "age-120", "age-30-cap-120")
    expected = {f"{size}/{load}/{arm}/{rep}" for size, load in cells
                for arm in ("plain", "age", "baseline") for rep in (1, 2, 3)}
    with source.open() as stream:
        samples = [event for event in map(json.loads, stream) if event["kind"] in ("baseline", "export")]
    require(len(samples) == len(expected) and {e["sample"] for e in samples} == expected,
            "Incomplete export measurements")
    for event in samples:
        baseline = "/baseline/" in event["sample"]
        require(event["wall_ms"] > 0 and ((baseline and event["kind"] == "baseline") or
                (not baseline and event["kind"] == "export" and event["validated"] is True
                 and event["published_bytes"] > 0)), "Unverified measurement")

    output = source.with_suffix(".tables")
    for program in ("replay.py", "summarize.py"):
        run(sys.executable, "-B", SCRIPTS / program, source, output, timeout=120)
    with (output / "matrix-aggregate.csv").open(newline="") as stream:
        rows = list(csv.DictReader(stream))
    actual = {(int(r["size_mb"]), r["workload"], r["policy"]): int(r["repetitions"]) for r in rows}
    counts = {(size, load, policy): (1 if policy == "baseline" else 3)
              for size, load in cells for policy in policies}
    require(len(rows) == len(counts) and actual == counts, "Missing or duplicate policy replay")
    print(f"PASS {label}: {len(samples)} measurements, {len(rows)} simulated policy combinations", flush=True)


def linux_reference(work):
    require(hosted(), "Only a disposable PersonalHub runner may run the reference")
    source = work / "linux.jsonl"
    # Reuse the pinned official binary verified by the interoperability test.
    run(sys.executable, "-B", SCRIPTS / "host.py", "--age", work / "age/age",
        "--work-dir", work / "linux", "--output", source, timeout=1800)
    verify_matrix(source, "Linux")


@contextmanager
def android_measurements(guest):
    require(hosted(), "Only a disposable PersonalHub runner may capture measurements")
    run_id = os.urandom(16).hex()
    raw = guest.work / "export-metrics.log"
    source = guest.work / "android.jsonl"
    # Store only this synthetic suite's metrics. No guest log goes to stdout.
    with raw.open("xb") as log:
        proc = subprocess.Popen(["adb", "-s", guest.serial, "logcat", "-T", "1", "-v", "raw",
                                 "PHExportCost:I", "*:S"], stdout=log, stderr=subprocess.DEVNULL)
        try:
            yield run_id
            require(proc.poll() is None, "Metrics collector stopped early")
        finally:
            proc.terminate()
            try:
                proc.wait(timeout=10)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait()
    with raw.open(errors="replace") as log, source.open("x") as output:
        for line in log:
            try:
                row = json.loads(line)
            except ValueError:
                continue
            if isinstance(row, dict) and row.get("run_id") == run_id:
                print(json.dumps(row), file=output)
    raw.unlink()
    verify_matrix(source, "Android")
