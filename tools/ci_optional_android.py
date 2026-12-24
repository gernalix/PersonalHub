#!/usr/bin/env python3
"""Exercise explicit opt-in cases on a disposable GitHub-hosted Android guest."""

from __future__ import annotations

from contextlib import contextmanager, nullcontext
import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import sqlite3
import subprocess
import sys
import tempfile
import threading
import time

import android_test_history as history
from ci_optional_suites import CASES


CORE = "com.gernalix.personalhub.core.database.test"
PLACES = "com.gernalix.luoghi.test"
APP = "com.gernalix.personalhub.qa"
RUNNER = "androidx.test.runner.AndroidJUnitRunner"
AGE_URL = "https://github.com/FiloSottile/age/releases/download/v1.3.2/age-v1.3.2-linux-amd64.tar.gz"
AGE_SHA256 = "cbe24006683f8eb669266162894b9a522a1af52f2665fbc63a4bb032ed26ac10"


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def run(*args, data=None, timeout=90):
    # No raw adb output, fixture content or key material in the workflow log.
    result = subprocess.run(args, input=data, capture_output=True, timeout=timeout)
    if result.returncode:
        # Keep the platform error class, never the underlying device output.
        reason = re.search(rb"INSTALL_FAILED_[A-Z_]+", result.stderr + result.stdout)
        detail = " " + reason[0].decode() if reason else ""
        raise RuntimeError(f"{Path(args[0]).name} failed with status {result.returncode}{detail}")
    return result.stdout


def hosted():
    return (os.environ.get("GITHUB_ACTIONS") == "true" and
            os.environ.get("GITHUB_REPOSITORY") == "gernalix/PersonalHub" and
            os.environ.get("RUNNER_ENVIRONMENT") == "github-hosted" and
            re.fullmatch("[0-9a-f]{40}", os.environ.get("GITHUB_SHA", "")) is not None)


def serial_for(devices):
    entries = [line.split() for line in devices.splitlines()[1:] if line.strip()]
    require(len(entries) == 1 and len(entries[0]) == 2 and entries[0][1] == "device" and
            re.fullmatch(r"emulator-\d+", entries[0][0]), "Need one online emulator and no other targets")
    return entries[0][0]


def verify_case(output, expected):
    if expected.endswith("#registrationHealthAndAutomaticRetry"):
        readings = re.search(r"^INSTRUMENTATION_STATUS: qa_retry_fence_observations=([1-9][0-9]?)$", output, re.M)
        if readings:
            print("One-minute fence visible on observation", readings.group(1), flush=True)
        durations = re.search(r"^INSTRUMENTATION_STATUS: qa_retry_dwell_ms=(-?\d{1,7}(?:,-?\d{1,7}){6})$", output, re.M)
        if durations:
            print("Recovery ms (elapsed, wall, ENTER fix/receipt, DWELL fix/receipt, wait for prompt):", durations.group(1), flush=True)
    status, cases, _ = history.instrumentation(output)
    outcomes = re.findall(r"^INSTRUMENTATION_STATUS_CODE: (0|-\d+)$", output, re.M)
    if outcomes != ["0"] or status != "PASS" or [(case[0], case[1]) for case in cases] != [(expected, "PASS")]:
        kind = re.search(r"\b[\w.]+(?:Error|Exception)\b", output)
        frames = re.findall(r"\b\w+\.(?:java|kt):\d+\b", output)
        source = re.findall(r"\b\w+(?:Test|Tests|Scenario|Fixtures?|Benchmarks)\.(?:java|kt):\d+\b", output)
        if source:
            frames = source + frames
        details = ", ".join(dict.fromkeys(frames[:10]))
        if expected.endswith("#registrationHealthAndAutomaticRetry"):
            early = re.search(r"\bretry-dwell-early-ms=(\d{1,5})\b", output)
            if early:
                details += " early-dwell-ms=" + early.group(1)
        if "MeasureAndLayoutDelegate" in output:
            owners = re.findall(r"at androidx\.compose\.([\w.$]+)\(", output)
            details += " " + ", ".join(dict.fromkeys(owners[:12]))
        # Expose only predefined categories. No screenshots, hierarchy, messages,
        # addresses, SQL arguments or logs from the guest go to the public console.
        patterns = {
            "unexpected-products": ("2 transactions · 4 products",),
            "offline-handler": ("Offline link receiver required", "Missing Workflowy link receipt", "Random alert tap"),
            "repeated-undo-offer": ("Repeated Timer Undo offer",),
            "undo-unavailable": ("Silent inverse already unavailable",),
            "undo-rejected": ("Timer inverse rejected",),
            "missing-alarm": ("Scheduled random alert did not fire", "Missing QA-random", "Missing QA-timer", "Missing QA-places"),
            "missing-notification": ("notification row", "Expected PH fallback"),
            "missing-owner": ("Unknown or ambiguous canonical entity", "Unregistered entity"),
            "missing-class": ("ClassNotFoundException", "NoClassDefFoundError", "Could not find class"),
            "fixture-start": ("Missing QA owner", "QA page gate", "Startup did not settle"),
            "index-check": ("database disk image is malformed", "SQLITE_CORRUPT", "integrity-check"),
            "repeated-people-permission": ("People repeated a denied permission request after History",),
            "known-permission": ("Permission Denial", "SecurityException"),
            "missing-action": ("Expected exactly '1' node", "Failed to inject", "is not enabled"),
            "missing-menu": ("Related events",),
            "missing-contact": ("Missing (Text + InputText + EditableText contains 'Marta Rossi'",),
            "missing-collection": ("Missing ScrollToIndex", "Missing (ScrollToIndex",),
            "missing-link": ("A linked value split", "GetTextLayoutResult",),
            "missing-link-group": ("Shipments · 2", "Sex · 2",),
            "export-generation": ("Published generation outside capture window",),
            "export-scheduling": ("Unscheduled concurrent commit",),
            "layout-nested": ("called during measure layout", "called while measuring"),
            "layout-detached": ("unattached root", "unplaced root", "measureAndLayout called on root"),
            "layout-pending": ("should be executed during", "called on a node", "pending measure"),
            "dialog-open": ("Dialog=true",),
            "popup-open": ("popup=true",),
            "picker-keyguard": ("Bundle fixture guest locked",),
            "picker-folder": ("Missing DocumentsUI roots", "Missing DocumentsUI downloads"),
            "picker-image": ("Missing owned PNG", "Select the PH-bundle-fixture"),
            "missing-dialog": ("isDialog", "IsDialog",),
            "map-guidance": ("Expected map guidance", "Expected map activity",),
            "map-menu": ("Expected map menu", "Expected plugins menu", "Expected unobstructed map menu"),
            "map-onboarding": ("Unexpected map setup action",),
            "map-entry": ("Expected QA map entry", "Expected one QA map control", "Expected inactive QA map entry"),
            "map-toggle": ("Expected enabled QA map entry", "Expected return to map", "Expected map retry"),
            "map-reference": ("The real OsmAnd map did not open", "Reference label missing",),
            "missing-node": ("exactly '1' node", "No node found", "Expected exactly '1'"),
            "duplicate-node": ("found '2' nodes", "found '3' nodes"),
            "hidden-node": ("is not displayed", "is NOT displayed", "is not visible"),
            "no-compose-root": ("No compose hierarchies", "No Compose hierarchies"),
            "missing-activity": ("is not in the correct state", "Activity has been destroyed"),
            "wrong-thread": ("main thread", "Cannot access database"),
            "schema-mismatch": ("Registry/schema mismatch",),
            "missing-table": ("no such table", "no such column"),
            "missing-ui-text": ("Missing UI text", "Missing text field"),
            "lifecycle": ("not in a valid state", "LifecycleOwner", "already called setContent"),
            "restore-timeout": ("Production restart did not terminate the old process",),
            "app-starting": ("startup is pending", "still starting", "Application startup"),
            "database-locked": ("database is locked", "SQLITE_BUSY"),
            "process-exit": ("shortMsg=Process ",),
            "retry-enter": ("waiting for retry destination ENTER",),
            "retry-dwell": ("waiting for retry destination DWELL",),
            "retry-fence": ("waiting for the one-minute fence after retry",),
            "visit-renewal": ("waiting for 99 nearby", "waiting for destination slots",),
            "visit-check-in": ("waiting for DWELL and check-in", "waiting for ENTER",),
            "visit-check-out": ("waiting for EXIT and check-out", "waiting for checkout for",),
            "geofence-start": ("Timeout: Initial coverage",),
            "geofence-target-a": ("Timeout: Hold A",),
            "geofence-target-b": ("Timeout: Hold B",),
            "geofence-accuracy": ("Location Accuracy",),
            "geofence-legacy": ("waiting for legacy fences",),
            "geofence-initial-import": ("waiting for all six fences",),
            "geofence-refresh": ("waiting for edited coordinates",),
            "geofence-distant": ("waiting for both distant places",),
            "geofence-dwell": ("waiting for real destination DWELL", "waiting for DWELL",),
            "geofence-switch": ("waiting for explicit switch",),
            "null-data": ("Required value was null", "null cannot be cast"),
            "identity": ("canonical ID", "canonical identity", "Unknown entity", "Unsupported entity"),
            "runner": ("INSTRUMENTATION_FAILED", "INSTRUMENTATION_ABORTED"),
            "trace-launch": ("Perfetto tracing failed to start", "Unable to start perfetto tracing",
                             "did not detect tracing on", "Perfetto instance is already running"),
            "trace-file": ("tracing_on", "trace_output.pb", "Unable to stop Benchmark Perfetto"),
            "render-slice": ("No RT frame slice", "No Choreographer#doFrame", "after launching slice",
                             "after activityResume", "ends after reportFullyDrawn"),
            "trace-server": ("trace_shell_process is not running", "trace_processor_shell did not start",
                             "cannot connect to the trace_processor_shell"),
            "trace-sql": ("Error with query", "Unexpected slice", "SQL error"),
            "missing-startup": ("No android_startup metric", "Didn't find startup", "didn't capture metric",
                                "not observed in iteration", "not running", "initial display"),
            "trace-context": ("trace_processor", "TraceProcessor", "trace processor", "PerfettoTraceProcessor"),
            "perfetto": ("Perfetto", "perfetto"),
            "startup-timing": ("Unable to read any metrics", "Unable to measure", "StartupTiming", "timeToInitialDisplay"),
            "compilation": ("compile", "Compilation failed", "profileinstaller", "dexopt", "drop caches"),
            "launch-timeout": ("Unable to detect", "not in a launchable", "Never observed", "no activity", "timeout"),
            "package-stop": ("Unable to kill", "Failed to kill", "still running"),
            "runtime-error": ("Process crashed", "Instrumentation run failed", "not responding", "Fatal exception"),
            "profile-install": ("ProfileInstaller", "baseline profile", "BaselineProfile", "CompilationMode"),
            "launch-result": ("Activity not started", "Unable to launch", "startActivity", "not exported"),
            "activity-metrics": ("No metrics", "Unable to detect", "frame stats", "StartupTimingMetric"),
            "case-infrastructure": ("shortMsg=", "INSTRUMENTATION_FAILED", "INSTRUMENTATION_ABORTED"),
            "test-output": ("FileNotFoundException", "output directory", "No space left"),
            "emulator-benchmark": ("EMULATOR", "DEBUGGABLE", "LOW-BATTERY"),
        }
        picker = re.search(
            r"Bundle (?:host|picker) window=(?:host|home|setup|install|system|dialog|permission|picker|none|other)"
            r"(?: state=(?:PRE_ON_CREATE|CREATED|STARTED|RESUMED|PAUSED|STOPPED|RESTARTED|DESTROYED|unknown)"
            r" locked=(?:true|false))?", output)
        if picker:
            details += " " + picker[0]
        state = re.search(
            r"Back result: (RESUMED|STARTED|CREATED|INITIALIZED|DESTROYED) window=(owner|permission|home|ime|other) "
            r"content=(true|false) history=(true|false) denied=(true|false) prompt=(true|false)", output)
        if state:
            details += " " + state[0]
        chain = re.search(r"Chain window wait=(?:missing|detached|dialog|editor|activity|focus|ime) "
                          r"owner=(?:stall|crash|permission|system|launcher|app|none|other) dialogs=[0-9]{1,2}\b", output)
        if chain:
            details += " " + chain[0]
        for index in range(24):
            patterns[f"owner-{index}"] = (f"Missing QA owner {index} tab", f"QA owner {index} navigation")
        if expected.endswith("#everyAppOwnedRuntimeTableHasExactlyOneExecutableProbe"):
            mismatch = re.search(r"Registry/schema mismatch expected:<\[([a-z0-9_, ]+)\]> but was:<\[([a-z0-9_, ]+)\]>", output)
            if mismatch:
                actual, registered = (set(value.split(", ")) for value in mismatch.groups())
                print("Missing probes:", sorted(actual - registered), "Retired:", sorted(registered - actual), flush=True)
        for label in ("New contact", "Edit", "Delete", "Events", "Now", "Register event", "Save",
                      "Stock", "Home", "+ refill", "+", "Accounts", "Cards", "Products"):
            if f"Missing UI text: {label};" in output or f"Missing UI action: {label};" in output:
                details += " Missing control " + label
        if expected.startswith("com.gernalix.personalhub.benchmark."):
            # Never include paths, raw stack traces, arguments or trace data.
            for label, hints in {
                "scheduler-isolation": ("Cannot isolate scheduled work before cold startup",),
            "cold-target-alive": ("must not be running prior to cold start", "must not be running before"),
                "cold-cache-trigger": ("Failed to trigger drop cache", "Failed to drop kernel page cache"),
                "cold-cache-timeout": ("Unable to drop caches", "perf.drop_caches", "getprop:"),
                "cold-kill": ("Failed to kill", "Unable to kill", "Could not kill", "not killed",
                              "alive after", "still alive", "still running", "force-stop"),
                "cold-shader": ("shader cache", "SHADER_CACHE"),
                "cold-profile": ("ProfileInstaller", "Failed to flush", "profileinstaller", "ArtProfile"),
                "file-empty": ("empty trace", "0 bytes", "Unknown trace type", "unrecognized trace type"),
                "state-busy": ("while trace is loaded", "already running", "already in use", "Address in use"),
                "bad-trace": ("Could not parse", "Invalid trace", "failed to parse", "parse error",
                              "Unable to parse", "malformed", "Corrupt", "Unexpected end", "data loss"),
                "trace-dead": ("server died", "Server died", "process died", "unexpectedly exited",
                               "connection refused", "Connection refused", "Broken pipe"),
                "trace-timeout": ("timeout", "timed out", "Time out"),
                "trace-status": ("400:", "404:", "500:", "503:", "Error code", "exit code"),
                "trace-shell": ("stderr", "Stderr", "non-zero", "unexpected output", "Unexpected output"),
                "input-failure": ("No such file", "Missing file", "File not found", "not readable", "permission denied"),
                "processing-failure": ("Trace with processing error", "loadTrace", "TraceProcessor#"),
                "trace-start": ("before launching", "LaunchObserver", "activityResume", "No launch", "no launch"),
                "trace-only": ("Check failed.", "Check failed:", "requirement failed"),
            }.items():
                if any(hint in output for hint in hints):
                    details += " " + label
            methods = re.findall(r"at androidx\.benchmark\.(?:[\w$]+\.)*([\w$]+\.[\w$]+)\(", output)
            if methods:
                details += " " + ", ".join(dict.fromkeys(methods[:5]))
        if "LinkedValuesGalleryTest#" in expected and "Visible fixture labels" in output:
            visible = output.split("Visible fixture labels", 1)[1].split("]", 1)[0]
            markers = ("Related events", "Edit button", "Design review", "Events", "Concept",
                       "Conversations", "Harbour gardens", "All apps", "All people", "Retry", "Archive",
                       "Studio morning", "In person", "Edit", "Sketch walk", "Register event", "Search",
                       "No recent", "History", "Sketches", "Tags", "Add button", "Related", "Some linked",
                       "Shipments", "Finance", "Timer", "Travel case", "Loading", "Error")
            details += " Present: " + ", ".join(label for label in markers if label in visible)
        diagnoses = [key for key, phrases in patterns.items() if any(hint in output for hint in phrases)]
        details += " " + ",".join(diagnoses)
        raise RuntimeError(f"{expected} {status} {kind[0] if kind else 'no success'} {details}")


class Guest:
    def __init__(self, work):
        require(hosted(), "Only a hosted PersonalHub runner may select the guest")
        self.work = work
        self.serial = serial_for(run("adb", "devices").decode())
        require(self.shell("getprop ro.kernel.qemu") == "1" and
                self.shell("getprop ro.hardware") in ("ranchu", "goldfish") and
                self.shell("getprop ro.build.version.sdk") == "35", "Expected an Android 15 emulator")
        self.model = self.shell("getprop ro.product.model")
        self.shell("settings put secure show_ime_with_hard_keyboard 1")
        require(self.shell("settings get secure show_ime_with_hard_keyboard") == "1", "Software keyboard required")
        self.contexts = {}
        self.sequence = 0

    def adb(self, *args, **kwargs):
        return run("adb", "-s", self.serial, *args, **kwargs)

    def shell(self, command, **kwargs):
        return self.adb("shell", "-T", command, **kwargs).decode().strip()

    def install(self, package, apk, test_apk=None, *, runner=RUNNER):
        require(runner == RUNNER or (package == APP + "90" and runner == APP_CLASS + "FinalArtifactInstrumentation"),
                "Unexpected instrumentation runner")
        require(package in (CORE, CORE + ".qa71", CORE + ".qa14", PLACES, MESSAGES, SOLDI, MEASURED) or re.fullmatch(re.escape(APP) + r"[0-9]*", package),
                "Test packages only")
        require(not self.shell("pm path " + package + " || true"), "A fresh guest package is required")
        available = int(self.shell("df -k /data").splitlines()[-1].split()[3])
        require(available > 1024 * 1024, "Insufficient guest storage")
        meta = dict(device_kind="emulator", device_model=self.model, android_api="35",
                    app_id=package, variant="qa" if test_apk else "debugAndroidTest",
                    environment="github-actions", git_sha=os.environ["GITHUB_SHA"])
        for path, key in [(apk, "apk_sha256"), (test_apk or apk, "test_apk_sha256")]:
            with Path(path).open("rb") as stream:
                meta[key] = hashlib.file_digest(stream, "sha256").hexdigest()
        self.sequence += 1
        context = self.work / f"context-{self.sequence}.json"
        context.write_text(json.dumps(meta))
        for path in (apk, test_apk) if test_apk else (apk,):
            require(b"Success" in self.adb("install", "--no-streaming", "-t", path, timeout=180),
                    "QA installation failed")
        target = BENCH if package == MEASURED else package + ".test" if test_apk else package
        expected_target = target if package == MEASURED else package
        require(f"instrumentation:{target}/{runner} (target={expected_target})" in self.shell("pm list instrumentation"),
                "Unexpected instrumentation target")
        self.contexts[package] = context, target

    def invoke(self, package, case, duration=360, *, runner=RUNNER, **extras):
        require(runner == RUNNER or (package == APP + "90" and runner == APP_CLASS + "FinalArtifactInstrumentation"),
                "Unexpected instrumentation runner")
        context, target = self.contexts[package]
        self.sequence += 1
        log = self.work / f"case-{self.sequence}.log"
        print(f"RUN {case}", flush=True)
        args = [sys.executable, "tools/android_connected_test_gate.py", "--history-context", context,
                "--history-log", log, "--", "timeout", "--kill-after=15s", str(duration), "adb", "-s",
                self.serial, "shell", "am", "instrument", "-w", "-r", "-e", "class", case]
        for key, value in extras.items():
            require(re.fullmatch(r"[a-zA-Z0-9_,.]+", str(value)), "Unexpected instrumentation argument")
            args.extend(["-e", key, str(value)])
        return subprocess.run([*args, target + "/" + runner], capture_output=True, text=True, timeout=duration + 45)

    def passed(self, result, case):
        verify_case(result.stdout, case)
        require(result.returncode == 0, f"Connected gate exited {result.returncode}")
        print(f"PASS {case}", flush=True)

    def test(self, package, case, duration=360, **extras):
        result = self.invoke(package, case, duration, **extras)
        self.passed(result, case)
        return result

    def put(self, package, path, data):
        require(package in self.contexts and re.fullmatch(r"(?:cache|files)/[a-zA-Z0-9_./-]+", path)
                and ".." not in path, "Expected an owned fixture path")
        command = f"umask 077 && mkdir -p {Path(path).parent} && cat > {path}"
        self.shell("run-as " + package + " sh -c " + shlex.quote(command), data=data, timeout=240)


def age_round_trip(guest):
    work = guest.work
    archive = work / "age.tar.gz"
    run("curl", "--proto", "=https", "--proto-redir", "=https", "--fail", "--location",
        "--silent", "--retry", "3", AGE_URL, "-o", archive, timeout=180)
    require(hashlib.sha256(archive.read_bytes()).hexdigest() == AGE_SHA256, "Unexpected age binary archive")
    run("tar", "-xzf", archive, "--no-same-owner", "-C", work, "age/age", "age/age-keygen")
    age, keygen = work / "age/age", work / "age/age-keygen"
    secret = work / "identity.txt"
    run(keygen, "-pq", "-o", secret)
    recipient = run(keygen, "-y", secret)
    plain = bytes((n * 31 + n // 257) & 255 for n in range(3 * 1024 * 1024 + 27))
    reference = run(age, "-r", recipient.decode().strip(), data=plain)
    try:
        for name, data in [("identity.txt", secret.read_bytes()), ("recipient.txt", recipient), ("reference.age", reference)]:
            guest.put(CORE, "cache/age-interop/" + name, data)
        case = "com.gernalix.personalhub.core.database.AgeBackupCompatibilityDeviceTest#"
        guest.test(CORE, case + "decryptsOfficialAgeFixtureAndCreatesCiphertextForFedora", age_reference_fixture="true")
        cipher = guest.adb("exec-out", "run-as", CORE, "cat", "cache/age-interop/android.age")
        require(run(age, "-d", "-i", secret, data=cipher) == plain, "age reference readback mismatch")
        print("PASS age reference → Android → age reference, exact plaintext match", flush=True)
    finally:
        secret.unlink(missing_ok=True)
        guest.shell("run-as " + CORE + " rm -rf cache/age-interop")


def database(guest):
    guest.install(CORE, "core/database/build/outputs/apk/androidTest/debug/database-debug-androidTest.apk")
    prefix = "com.gernalix.personalhub.core.database."
    guest.test(CORE, prefix + "HistoryQueryPerformanceDeviceTest#largeArchiveFirstPageAndModulePage",
               duration=600, history_perf="true")
    guest.test(CORE, prefix + "HistoryRecordsPerformanceDeviceTest#recordsScaleAndKeysetPagination",
               duration=600, history_records_perf="true")
    age_round_trip(guest)
    import ci_optional_exports
    ci_optional_exports.linux_reference(guest.work)


def grant_location(guest, package):
    require(guest.shell("pm path com.google.android.gms").startswith("package:"), "Google APIs image required")
    for permission in ("ACCESS_COARSE_LOCATION", "ACCESS_FINE_LOCATION", "ACCESS_BACKGROUND_LOCATION", "POST_NOTIFICATIONS"):
        guest.shell(f"pm grant {package} android.permission.{permission}")
    guest.shell("cmd location set-location-enabled true")


def arrival(guest):
    guest.install(PLACES, "feature/luoghi/build/outputs/apk/androidTest/debug/luoghi-debug-androidTest.apk")
    grant_location(guest, PLACES)
    with emulator_location(guest):
        case = "com.gernalix.luoghi.capsules.geofence.PlaceGeofenceBackgroundArrivalDeviceTest#"
        guest.test(PLACES, case + "noNativeEntryStillRunsTheRealDelayedWorkerAndKeepsOneArrival",
                   duration=600, backgroundArrivalFixture="true")
        require(guest.shell(f"pm clear {PLACES}") == "Success", "Location QA reset failed")
        grant_location(guest, PLACES)
        guest.test(PLACES, case + "earlyDwellStillRequiresTheFullMinuteAndFreshPositionBeforeAsking",
                   duration=250, backgroundArrivalFixture="true")


@contextmanager
def emulator_location(guest):
    stop = threading.Event()
    errors = []

    def fixes():
        try:
            while not stop.is_set():
                require(b"OK" in guest.adb("emu", "geo", "fix", "12", "55"), "Emulator fix rejected")
                stop.wait(2)
        except Exception as error:
            errors.append(error)

    feed = threading.Thread(target=fixes, daemon=True)
    feed.start()
    try:
        time.sleep(8)
        yield
    finally:
        stop.set()
        feed.join(timeout=15)
    require(not errors and not feed.is_alive(), "Synthetic location stream failed")


CORE_APK = "core/database/build/outputs/apk/androidTest/debug/database-debug-androidTest.apk"
CORE71 = CORE + ".qa71"
CORE_CLASS = "com.gernalix.personalhub.core.database."
ACTIVITY = "com.gernalix.personalhub.MainActivity"
APP_CLASS = "com.gernalix.personalhub."
GEO = {
    "visits": ("defaultPlacesRegisterDeliverVisitsAndRenewCoverage", "distantArrivalSurvivesMissingPriorExit"),
    "coverage": ("registrationHealthAndAutomaticRetry", "recoveredArrivalReceiverOnAndroid"),
    "routes": ("adaptiveDepartureWithScreenOffAndNoPlatformExit", "copenhagenRouteWith377EligiblePlaces"),
}


def history_archive(guest):
    guest.install(CORE71, CORE_APK)
    case = CORE_CLASS + "ArchivedHistoryDatasetDeviceTest#"
    guest.test(CORE71, case + "stageSyntheticSessionArchive", syntheticHistory="true")
    digest = guest.shell(f"run-as {CORE71} sha256sum files/history-archive-fixture.db").split()[0]
    require(re.fullmatch("[0-9a-f]{64}", digest), "Missing staged archive identity")
    try:
        guest.test(CORE71, case + "preservedDatasetReadsSearchesAndSurvivesEncryptedSnapshotRecovery",
                   history_archive_dataset="true", history_archive_sha256=digest, history_archive_count=160)
    finally:
        proof = json.loads(guest.shell(f"run-as {CORE71} cat files/history-dataset-proof.json"))
        phase = proof.get("phase", "")
        if re.fullmatch("[a-z_]+", phase):
            print("Synthetic history recovery reached", phase)
    require(proof["verified_events"] == 160 and proof["status"] == "PASS" and
            proof["search_verified"] and proof["independent_room_recovery"] and
            proof["encrypted_snapshot_roundtrip"], "Incomplete synthetic archive proof")


def exports(guest):
    guest.install(CORE71, CORE_APK)
    case = CORE_CLASS + "AutoExportCostDeviceTest#measureSnapshotProtectionSafAndConcurrentWrites"
    import ci_optional_exports
    with ci_optional_exports.android_measurements(guest) as run_id:
        guest.test(CORE71, case, duration=2700, autoExportCostAuthorized="true",
                   runId=run_id, mode="cost", sizes="50,150,500", repetitions=3, loads="light,moderate,intensive")
    for mode, args in (
        ("live", dict(sizes="50")),
        ("timed", dict(sizes="50", commitScheduleMs="0,300,1200,2400", quietMs=1000, capMs=3000, timedArm="age")),
    ):
        print("Export mode", mode, "MB", args["sizes"], flush=True)
        guest.test(CORE71, case, duration=2700, autoExportCostAuthorized="true", mode=mode, **args)


def install_app(guest, suffix, root=Path("."), *, runner=RUNNER):
    package = APP + suffix
    guest.install(package, root / "app/build/outputs/apk/qa/app-qa.apk",
                  root / "app/build/outputs/apk/androidTest/qa/app-qa-androidTest.apk", runner=runner)
    return package


def launch(guest, package):
    require(package in guest.contexts, "Unowned package")
    result = guest.shell(f"am start -W -n {package}/{ACTIVITY}")
    require("Status: ok" in result, "Normal QA launch failed")
    time.sleep(8)
    guest.shell("input keyevent KEYCODE_HOME")


def attachments(guest):
    package = install_app(guest, "84")
    storage_fixture(guest, package, 1)
    guest.test(package, APP_CLASS + "GlobalDatabaseInstrumentedTest#restoredSoldiAttachmentRetainsExactBytesWithoutItsSource",
               realSaf="true")


def word(guest):
    package = install_app(guest, "87")
    launch(guest, package)
    guest.test(package, APP_CLASS + "WordPulseInputDeviceTest#batchedImeEditsAndSubmissionsKeepTheNextWord")


def geofences(guest, suite):
    package = install_app(guest, "83")
    failures = []
    for index, method in enumerate(GEO[suite]):
        if index:
            require(guest.shell(f"pm clear {package}") == "Success", "QA data reset failed")
        grant_location(guest, package)
        launch(guest, package)
        try:
            args = {"useImageLocationSettings": "true"} if suite == "routes" else {}
            guest.test(package, APP_CLASS + "PlacesGeofenceAvdDeviceTest#" + method,
                       duration=1600, geofenceAvdAuthorized="true", **args)
        except RuntimeError as error:
            print("FAIL", error, flush=True)
            failures.append(method)
            dump = guest.shell("dumpsys activity service com.google.android.gms/"
                               "com.google.android.location.internal.GoogleLocationManagerService || true")
            counts = {label: dump.count(marker) for label, marker in (
                ("circles", "Geofence[CIRCLE id:"), ("package", package), ("one-minute", "dwell=60000ms"),
                ("five-minutes", "dwell=300000ms"), ("boundary", "id:places-coverage-boundary "),
                ("redacted", "redacted"), ("fences", "Geofence["))}
            print("Google Play services diagnostics (counts only)", counts, flush=True)
    require(not failures, "Geofence failures: " + ", ".join(failures))


def storage_fixture(guest, package, slot, profiles=False):
    require(package in (APP, APP + "84") and package in guest.contexts, "Unexpected storage fixture package")
    folder = "PersonalHubSoldiQA" if package == APP else "PersonalHubQA-AutoExport"
    require(1 <= slot <= 50, "Unexpected test folder index")
    guest.shell(f"mkdir /sdcard/Documents/{folder}-{slot}")
    launch(guest, package)
    guest.test(package, APP_CLASS + "SyntheticStorageFixture#provideScopedExportDestination",
               syntheticSaf="true", seedProfiles=str(profiles).lower(), slot=slot)


def restore_drill(guest, suite):
    from ci_optional_restore import bundle, restore
    if suite.startswith("bundle-"):
        bundle(guest, suite.split("-")[1])
    else:
        installed = guest.shell("pm path com.google.android.gms || true").startswith("package:")
        require(installed == (suite == "restore-google"), "Wrong restore image")
        restore(guest, foreground=suite == "foreground")


def route_data():
    # Entirely synthetic, at a fixed public test coordinate. No saved routes or accounts.
    schema = Path("core/database/src/main/java/com/gernalix/personalhub/core/database/PersonalHubDatabase.kt")
    version = int(re.search(r"const val SCHEMA_VERSION = (\d+)", schema.read_text())[1])
    places = []
    for index in range(127):
        lat = 55.687 if index < 2 else 55.695 + (index // 25) * 0.001
        lon = 12.535 + (index * 0.016 if index < 2 else index % 25 * 0.001)
        places.append(dict(uuid=f"qa-route-{index}", nickname=f"Synthetic {index}", lat=lat, lon=lon,
                           radius_m=40.0, source_app="Luoghi", archived=0, created_at=1, updated_at=1))
    scenario = dict(source_schema=version, place_count=len(places), eligible_count=len(places),
                    config_count=0, optout_count=0, a_id=places[0]["uuid"], b_id=places[1]["uuid"],
                    distance_m=1003.0, speed_mps=10.0, dwell_minutes=5)
    return json.dumps(dict(scenario=scenario, places=places, configs=[], optouts=[])).encode()


def snapshot_route(guest):
    package = install_app(guest, "10944")
    grant_location(guest, package)
    launch(guest, package)
    fixture = route_data()
    print("Synthetic route with 127 test places", flush=True)
    guest.put(package, "files/qa-real-places-fixture.json", fixture)
    guest.test(package, APP_CLASS + "PlacesGeofenceAvdDeviceTest#realPlacesSnapshotRouteWithDiagnostics",
               duration=1600, geofenceAvdAuthorized="true", geofenceRealPlacesAuthorized="true",
               useImageLocationSettings="true",
               fixtureSha256=hashlib.sha256(fixture).hexdigest())


def editor(guest):
    package = install_app(guest, "82")
    grant_location(guest, package)
    launch(guest, package)
    # Keep real emulator fixes arriving while the foreground editor asks for
    # a current position. A single fix before launching the test can be stale.
    with emulator_location(guest):
        guest.test(package, APP_CLASS + "PlacesEditorLocationDeviceTest#currentGpsCreatesAPlaceAndLaterAddressEditingKeepsItsCoordinates",
                   editorSyntheticFix="true")


BENCH = APP_CLASS + "benchmark"
MEASURED = APP_CLASS + "benchmarktarget"


def maps(guest):
    import ci_optional_map
    ci_optional_map.provision(guest)


def framework(guest):
    runner = APP_CLASS + "FinalArtifactInstrumentation"
    package = install_app(guest, "90", runner=runner)
    require(f"instrumentation:{package}.test/{runner} (target={package})" in guest.shell("pm list instrumentation"),
            "Missing framework-only QA90 runner")
    guest.shell(f"pm grant {package} android.permission.POST_NOTIFICATIONS")
    launch(guest, package)
    result = guest.invoke(package, APP_CLASS + "FinalArtifactFrameworkTest", 600, runner=runner)
    requested = {APP_CLASS + "FinalArtifactFrameworkTest#" + name for name in
                 ("wordPulseRapidInsertionAndDeleteKeepEveryEdit", "frozenArtifactPersistsLinesAndPlainCards")}
    status, cases, _ = history.instrumentation(result.stdout)
    for name, state, _ in cases:
        if name in requested:
            print(state, name, flush=True)
    if result.returncode or status != "PASS":
        verify_case(result.stdout, APP_CLASS + "FinalArtifactFrameworkTest")
    require(result.returncode == 0 and status == "PASS" and
            {(name, state) for name, state, _ in cases} == {(name, "PASS") for name in requested},
            "Incomplete frozen QA90 framework results")

def minified(guest):
    package = APP + "90"
    tests = list(Path("tools/ci_optional_qa90/build/outputs/apk/debug").glob("*.apk"))
    require(len(tests) == 1, "Expected one QA90 UI test package")
    guest.install(package, "app/build/outputs/apk/qa/app-qa.apk", tests[0])
    guest.shell(f"pm grant {package} android.permission.POST_NOTIFICATIONS")
    launch(guest, package)
    guest.test(package, APP_CLASS + "SoldiFinalArtifactQaDeviceTest#immutableMinifiedArtifactShowsLinesAndPlainCard")


def benchmark_restarts(guest):
    # Diagnostic categories for our disposable target only. Never print guest logs.
    raw = guest.shell("logcat -b events -v brief -d am_proc_start:I am_kill:I am_proc_died:I '*:S'")
    known = {"ProfileInstallReceiver", "InitializationProvider", "WorkManagerInitializer",
             "AlertRestoreReceiver", "RescheduleReceiver", "SystemJobService", "SystemAlarmService",
             "DiagnosticsReceiver", "AlarmManagerSchedulerBroadcastReceiver", "TransportBackendDiscovery"}
    for path in Path(".").glob("*/**/src/main/AndroidManifest.xml"):
        known.update(re.findall(r"android:name=\"[\w.]*\.([A-Za-z0-9_]+)\"", path.read_text()))
    events = []
    for line in raw.splitlines():
        if "," + MEASURED + "," not in line:
            continue
        if "am_proc_start" in line:
            info = line.split("," + MEASURED + ",", 1)[1]
            kind = info.split(",", 1)[0]
            category = kind if kind in {"activity", "service", "broadcast", "content provider",
                                        "next-top-activity", "link fail", "on-hold", "top-activity",
                                        "added application", "backup", "provider", "job"} else "other"
            component = next((name for name in known if len(name) > 5 and info.rstrip("]}").endswith(name)), "other")
            events.append(category + "/" + component)
        elif "am_kill" in line:
            events.append("stop")
        elif "am_proc_died" in line:
            events.append("exit")
    print("Recent benchmark target transitions:", events[-10:], flush=True)


def shortcuts(guest):
    guest.install(MEASURED, "app/build/outputs/apk/benchmark/app-benchmark.apk",
                  "benchmark/build/outputs/apk/benchmark/benchmark-benchmark.apk")
    cases = [(f"{BENCH}.PersonalHubShortcutBenchmarks#{module}ColdStartup", 360)
             for module in ("people", "timer", "places", "substances", "wordPulse")]
    cases.append((BENCH + ".PersonalHubBaselineProfileGenerator#shortcutStartupProfiles", 1200))
    failures = []
    for case, duration in cases:
        # A previous run leaves app state, profiles and trace output behind.
        # Both packages are isolated, owned by this emulator and disposable.
        for package in (BENCH, MEASURED):
            require(guest.shell(f"pm clear {package}") == "Success", "Benchmark reset failed")
        guest.shell("cmd activity wait-for-broadcast-idle", timeout=120)
        # The Perfetto producer and the trace processor on port 9001 can
        # outlive instrumentation. Wait for both before another capture.
        deadline = time.monotonic() + 30
        while guest.shell("pidof perfetto trace_processor_shell tracebox || true"):
            require(time.monotonic() < deadline, "Previous Perfetto capture did not exit")
            time.sleep(0.5)
        # Keep every real iteration. Timings do not represent physical hardware.
        # Allow Android to finish the forced stop outside the measured interval.
        # AndroidX still checks the process and drops both caches on every launch.
        args = {"isolatedColdStart": "true", "androidx.benchmark.suppressErrors": "EMULATOR",
                "androidx.benchmark.killProcessDelayMillis": "1200"} if duration == 360 else {}
        if args:
            # WorkManager may re-enqueue jobs as soon as ProfileInstaller runs.
            # Restrict only this throwaway benchmark target while backgrounded.
            guest.shell(f"cmd appops set {MEASURED} RUN_ANY_IN_BACKGROUND ignore")
        try:
            if args:
                require("RUN_ANY_IN_BACKGROUND: ignore" in
                        guest.shell(f"cmd appops get {MEASURED} RUN_ANY_IN_BACKGROUND"),
                        "Benchmark background restriction unavailable")
            guest.test(MEASURED, case, duration=duration, targetPackage=MEASURED, **args)
        except RuntimeError as error:
            print("FAIL", error, flush=True)
            benchmark_restarts(guest)
            failures.append(case)
        finally:
            if args:
                guest.shell(f"cmd appops set {MEASURED} RUN_ANY_IN_BACKGROUND default")
    require(not failures, "Benchmark failures: " + ", ".join(failures))


DRILLS = ("restore", "restore-google", "foreground", "bundle-commit", "bundle-pending")

def stop_alarm_owner(guest, package):
    # Only the disposable QA owner may be stopped. Force-stop discards its alarm.
    require(package == APP and package in guest.contexts, "Expected the installed QA alarm owner")
    guest.shell("am kill " + package)
    # ActivityManager can return before the process has finished exiting.
    deadline = time.monotonic() + 10
    while guest.shell(f"pidof {package} || true", timeout=5):
        require(time.monotonic() < deadline, "Alarm owner still running")
        time.sleep(0.25)


def workflowy(guest):
    """No user token or real app. Require the exact URI at the other end of the OS tap."""
    package = install_app(guest, "")
    guest.shell("cmd connectivity airplane-mode enable")
    require(guest.shell("settings get global airplane_mode_on") == "1", "Expected an offline guest")
    guest.shell("svc wifi disable")
    guest.shell("svc data disable")
    require(not guest.shell("pm path com.workflowy.android || true"), "External handler present")
    link = ("-a android.intent.action.VIEW -c android.intent.category.BROWSABLE "
            "-d 'https://workflowy.com/#/000000000001'")
    # AOSP can have an image browser already selected. Check the real test
    # component first, then use it only in this offline, throwaway Android user.
    receiver = package + ".test"
    receipt = receiver + "/" + APP_CLASS + "OfflineLinkReceipt"
    explicit = guest.shell("cmd package resolve-activity --brief -n " + receipt + " " + link)
    require(receipt in explicit, "Offline receiver missing from installed QA test APK")
    target = guest.shell("cmd package resolve-activity --brief " + link)
    if receipt not in target:
        require(guest.shell("am get-current-user") == "0", "Unexpected Android user")
        guest.shell(f"cmd role add-role-holder --user 0 android.app.role.BROWSER {receiver}")
        target = guest.shell("cmd package resolve-activity --brief " + link)
    require(receipt in target, "Expected the offline QA link destination")
    print("Link check: synthetic URI resolves to the offline QA receiver", flush=True)

    def fresh():
        require(guest.shell(f"pm clear {package}") == "Success", "QA data reset failed")
        guest.shell(f"pm grant {package} android.permission.POST_NOTIFICATIONS")
        guest.shell(f"appops set {package} SCHEDULE_EXACT_ALARM allow")
        launch(guest, package)
        guest.shell("am force-stop " + package)

    def test(name):
        guest.test(package, APP_CLASS + name, syntheticLinks="true")

    errors = []
    for case in ("WorkflowyGateQaDeviceTest#offOnKeepsExistingKeyConfigurationAndLink",
                 "WorkflowyNotificationTapQaDeviceTest#placesTimerAndRandomAfterRuntimeRestartTapToNodeOnlyWhenOn",
                 "WorkflowyRandomRestartQaDeviceTest#prepare"):
        fresh()
        try:
            test(case)
            if case.endswith("#prepare"):
                stop_alarm_owner(guest, package)
                time.sleep(55)
                test("WorkflowyRandomRestartQaDeviceTest#verifyAndCleanup")
        except RuntimeError as error:
            print("FAIL", error, flush=True)
            errors.append(case)
        finally:
            if case.endswith("#prepare"):
                test("WorkflowyRandomRestartQaDeviceTest#cleanupFixture")
    require(not errors, "Offline notification flow failed")


SUITES = {"workflowy": workflowy, "minified": minified, "maps": maps, "framework": framework, "snapshot-route": snapshot_route, "editor": editor, "shortcuts": shortcuts,
          "database": database, "arrival": arrival, "history": history_archive,
          "exports": exports, "attachments": attachments, "word": word}
SUFFIX = {"maps": "88", "editor": "82", "snapshot-route": "10944", "restore": "17", "restore-google": "17", "foreground": "17",
          "attachments": "84", "word": "87"}


APP_SUFFIX = {"gallery": "11902", "links": "11901", "alerts": "120", "storage": "84", "startup": "14", "staging": "17", "retired": "19", "timers": "20"}
MESSAGES = APP_CLASS + "notifications.test"
SOLDI = APP_CLASS + "soldi.test"
LIBRARIES = {
    "core": (CORE, CORE_APK, CORE_CLASS),
    "retention": (CORE + ".qa14", CORE_APK, CORE_CLASS),
    "messages": (MESSAGES, "feature/notifications/build/outputs/apk/androidTest/debug/notifications-debug-androidTest.apk",
                 APP_CLASS + "notifications.capsules.archive."),
    "banking": (SOLDI, "feature/soldi/build/outputs/apk/androidTest/debug/soldi-debug-androidTest.apk", APP_CLASS + "soldi."),
}
LIBRARIES["receipts"] = LIBRARIES["banking"]


def remove_blocked_fixture(guest, package):
    require(package == APP + "19" and package in guest.contexts, "QA19 only")
    guest.shell("am force-stop " + package)
    proof = json.loads(guest.shell(f"run-as {package} cat files/retired-git-readback.json"))
    require(proof["status"] == "PASS" and proof["database_blocked"] and proof["opaque_credential_preserved"],
            "Blocked QA fixture did not complete")
    seed = json.loads(guest.shell(f"run-as {package} cat files/retired-git-seed.json"))
    require(seed["status"] == "PASS" and seed["owned_schema"] == 999
            and seed["pid"] == proof["seed_pid"] != proof["pid"], "Incorrect QA19 ownership")
    require(guest.adb("exec-out", "run-as", package, "cat", "no_backup/git-data.enc") == bytes([1, 3, 5, 7]),
            "Unexpected QA19 token fixture")
    # Read the stopped app's WAL together with the main file. A schema change
    # in the WAL need not be visible in bytes 60..63 of the main file yet.
    local = guest.work / "retired.db"
    available = guest.shell(f"run-as {package} ls databases").splitlines()
    files = []
    for ext in ("", "-wal", "-shm", "-journal"):
        name = "personalhub.db" + ext
        if name in available:
            files.append("databases/" + name)
            if ext != "-shm":
                data = guest.adb("exec-out", "run-as", package, "cat", files[-1])
                local.with_name(local.name + ext).write_bytes(data)
    require(local.exists(), "Missing blocked database")
    db = sqlite3.connect(local.as_uri() + "?mode=ro", uri=True)
    try:
        require(db.execute("PRAGMA user_version").fetchone() == (999,), "Unexpected QA19 schema")
        for table in ("contacts", "sessions", "places", "substances", "finance_accounts", "hub_resources"):
            require(db.execute(f"SELECT count(*) FROM {table}").fetchone() == (0,), "Nonempty QA19 fixture")
    finally:
        db.close()
    # Quarantine only the verified synthetic files within the same private sandbox.
    command = "mkdir cache/qa19-blocked && mv no_backup/git-data.enc " + " ".join(files) + " cache/qa19-blocked/"
    guest.shell("run-as " + package + " sh -c " + shlex.quote(command))


def shortcut_aliases(guest, package):
    # The launch destinations are a separate functional check from Perfetto.
    require(package == APP and package in guest.contexts, "Unexpected alias target")
    require(guest.shell(f"pm clear {package}") == "Success", "Alias fixture reset failed")
    guest.shell(f"pm grant {package} android.permission.POST_NOTIFICATIONS")
    launch(guest, package)
    result = subprocess.run([sys.executable, "tools/android_shortcut_alias_smoke.py", "--serial", guest.serial,
                             "--package", package, "--apk", "app/build/outputs/apk/qa/app-qa.apk",
                             "--already-installed", "--evidence-dir", guest.work / "aliases"],
                            timeout=300, capture_output=True, text=True)
    rows = [line for line in result.stdout.splitlines() if line.startswith("ALIAS_PASS ")]
    error = next((name for name in ("Installed APK differs", "alias target mismatch", "launch failed",
                                    "Startup evidence requires", "expected exactly 8", "one installed APK")
                  if name in result.stderr), "alias verification")
    require(result.returncode == 0 and len(rows) == len(set(rows)) == 8 and
            "ALIASES_TARGET=PASS" in result.stdout.splitlines(), f"After {len(rows)} launches: {error}")
    print("PASS 8 shortcut aliases and their exact target activities", flush=True)


def gallery_daytime(guest):
    # The gallery represents a working day. Its four shipment events are
    # zero to three hours old. Keep those rows and the latest purchase on
    # the same local date, also when the UTC job runs just after midnight.
    hour = int(guest.shell("date -u +%H"))
    zone = "Asia/Tokyo" if hour < 9 else "Etc/UTC" if hour < 18 else "America/Phoenix"
    guest.shell("settings put global auto_time_zone 0")
    guest.shell(f"cmd alarm set-timezone {zone}")
    guest.shell("cmd activity wait-for-broadcast-idle", timeout=120)
    local = int(guest.shell("date +%H"))
    require(8 <= local <= 19, "The disposable gallery needs daytime data")
    print("Gallery local hour", local, flush=True)


def run_selected(guest, suite):
    if suite == "timers":
        # Each chain edit needs a real window focus transfer. Check the
        # disposable launcher before installing the QA app or sending input.
        from ci_optional_restore import prepare_interactive_guest
        prepare_interactive_guest(guest)
    if suite == "gallery":
        require(CASES[suite][0] == "LinkedValuesGalleryTest#prepareForReview", "Missing gallery seed")
        gallery_daytime(guest)
    if suite in LIBRARIES:
        package, apk, prefix = LIBRARIES[suite]
        guest.install(package, apk)
    else:
        prefix = APP_CLASS
        package = install_app(guest, APP_SUFFIX.get(suite, ""))
        for target in (package, package + ".test"):
            require("Success" in guest.shell(f"cmd package compile -m speed -f {target}", timeout=360),
                    "QA compilation failed")
    guest.shell("cmd activity wait-for-broadcast-idle", timeout=120)
    failed = []
    for index, case in enumerate(CASES[suite]):
        continuation = case in (
            "BackupStagingStartupDeviceTest#actualApplicationCleansOldCacheAndPreservesRecoveryAndUserFiles",
            "BundleApplicationStartupDeviceTest#phaseBActualApplicationRecoversBeforeModulesAndRebackup",
            "SharedTagsPersistenceDeviceTest#verifySharedTagGraphAfterImportProcessRestart",
        ) or suite == "retired" or (suite == "gallery" and index > 0)
        if index and not continuation:
            require(guest.shell(f"pm clear {package}") == "Success", "QA data reset failed")
        if suite == "retired" and index == 2:
            remove_blocked_fixture(guest, package)
        if suite not in LIBRARIES:
            guest.shell(f"pm grant {package} android.permission.POST_NOTIFICATIONS")
            guest.shell(f"appops set {package} SCHEDULE_EXACT_ALARM allow")
        if suite == "receipts":
            guest.shell(f"pm grant {package} android.permission.POST_NOTIFICATIONS")
        try:
            if case.endswith("#overlappingCheckInAllowsCancelAndExplicitChoiceBeyondTheFirstFivePlaces"):
                grant_location(guest, package)
            if not continuation and suite in ("navigation", "screens", "finance", "places", "gallery", "links", "records", "alerts", "persistence", "runtime"):
                # Complete the very first startup before targeting a Compose activity.
                launch(guest, package)
                guest.shell("am force-stop " + package)
            options = {}
            if suite == "gallery" and continuation:
                # The review screens browse the same data. The seed has already
                # passed in a separate process. Never recreate it between reads.
                options["existingGallery"] = "true"
            if case.split("#")[1] in {
                "accountsProductsReconciliationAndGitUseNormalPersistence",
                "onlyOriginalPhotosCanBeAddedToSharedResourcesAndFinance", "transactionGraphPersistsAndEditsThroughCapsule",
                "syntheticCrudPersistsAndReachesAutoExport", "settingsAndConcurrentWritesReachExport",
                "reopeningFailureRollsBackEveryTable", "invalidImportsPreserveRowsAndGeneration",
                "committedAddEditDeleteInEveryModuleReachSafWithoutManualExport",
                "newMultiplePhotosCommitExportAndCascadeTogether", "photoBlobsAndRelationshipsRemainValidAfterOpeningAllDaos",
            }:
                profiles = case.endswith(("committedAddEditDeleteInEveryModuleReachSafWithoutManualExport",
                                          "newMultiplePhotosCommitExportAndCascadeTogether",
                                          "photoBlobsAndRelationshipsRemainValidAfterOpeningAllDaos"))
                storage_fixture(guest, package, index + 1, profiles=profiles)
                options["syntheticSaf"] = "true"
            needs_fix = case.endswith("#overlappingCheckInAllowsCancelAndExplicitChoiceBeyondTheFirstFivePlaces")
            with emulator_location(guest) if needs_fix else nullcontext():
                result = guest.test(package, prefix + case, duration=900 if suite == "storage" else 480, **options)
                if case.startswith("AutoExportRuntimeCostQaTest#"):
                    writes = result.stdout.count("INSTRUMENTATION_STATUS: qa_export_concurrent_commit=true")
                    require(writes >= 1, "Missing post-snapshot edit verification")
                    print("Verified exports with later concurrent commits:", writes, flush=True)
        except RuntimeError as error:
            print("FAIL", error, flush=True)
            if suite == "timers":
                from ci_optional_restore import guest_events
                print("Timer guest events", guest_events(guest), flush=True)
            failed.append(case)
            if suite in ("retired", "staging", "startup") or (suite == "gallery" and index == 0):
                raise
    if suite == "screens":
        shortcut_aliases(guest, package)
    print(f"Results: {len(CASES[suite]) - len(failed)} passed, {len(failed)} failed", flush=True)
    require(not failed, "Failed cases: " + ", ".join(failed))


def assemble(command, root):
    # A runner may lose contact with the plugin portal before configuration.
    # Retry only artifact resolution, never an executed test or a compiler error.
    markers = ("could not get resource 'https://", "could not resolve plugin artifact",
               "could not get 'https://", "could not head 'https://", "read timed out")
    for attempt in range(3):
        unavailable = plugin_unavailable = False
        extra = ([], ["--refresh-dependencies", "-Dpersonalhub.directCentral=true", "-Djava.net.preferIPv4Stack=true"],
                 ["--refresh-dependencies", "-Djava.net.preferIPv6Addresses=false"])[attempt]
        print("Central resolution:", "direct" if attempt == 1 else "Google mirror first", flush=True)
        with subprocess.Popen([*command, *extra], cwd=root, stdout=subprocess.PIPE,
                              stderr=subprocess.STDOUT, text=True) as process:
            for line in process.stdout:
                print(line, end="", flush=True)
                unavailable |= any(phrase in line.lower() for phrase in markers)
                plugin_unavailable |= "could not resolve plugin artifact" in line.lower()
        if process.returncode == 0:
            return
        if not unavailable or attempt >= (2 if plugin_unavailable else 1):
            raise RuntimeError(f"Package preparation failed with exit {process.returncode}")
        # A portal outage may outlast one short retry. Limit the last attempt
        # to plugin lookup failures and stagger runners to avoid a new burst.
        delay = 30 if not attempt else 180 + os.urandom(1)[0] % 90
        print(f"Dependency resolution interrupted. Refreshing in {delay}s.", flush=True)
        time.sleep(delay)


def prepare(suite):
    root = Path(".")
    extra = []
    if suite == "addresses":
        import ci_optional_addresses
        ci_optional_addresses.prepare()
        return
    if suite in ("database", "history", "exports"):
        tasks = [":core:database:assembleDebugAndroidTest"]
        if suite != "database":
            extra = ["-Ppersonalhub.coreQaSuffix=.qa71"]
    elif suite in ("framework", "minified"):
        # Build tests first against the regular QA API. The installed target
        # is exclusively the non-debuggable minified build with the same QA ID.
        frozen = ["./gradlew", "--no-daemon", "--console=plain", "--max-workers=2",
                  "-Ppersonalhub.testBuildType=qa", "-Ppersonalhub.cloudQa=true", "-Ppersonalhub.cloudQaX86=true",
                  "-Ppersonalhub.qaSuffix=.qa90"]
        if suite == "framework":
            runner = "-Ppersonalhub.frameworkRunner=" + APP_CLASS + "FinalArtifactInstrumentation"
            assemble([*frozen, runner, ":app:assembleQaAndroidTest"], root)
        else:
            project = Path("tools/ci_optional_qa90")
            source = Path("app/src/androidTest/java/com/gernalix/personalhub/SoldiFinalArtifactQaDeviceTest.kt")
            destination = project / "src/main/kotlin" / source.name
            destination.parent.mkdir(parents=True, exist_ok=True)
            destination.write_bytes(source.read_bytes())
            assemble(["./gradlew", "--no-daemon", "--console=plain", "--max-workers=2", "-p", str(project),
                      "-Pandroid.useAndroidX=true", "-Dorg.gradle.jvmargs=-Xmx3g", "assembleDebug"], root)
        assemble([*frozen, "-Ppersonalhub.cloudQaR8=true", ":app:assembleQa"], root)
        return
    elif suite == "shortcuts":
        tasks = [":benchmark:preflightPersonalHubBenchmarkSafety", ":benchmark:verifyPersonalHubBenchmarkSafety",
                 ":app:assembleBenchmark", ":benchmark:assembleBenchmark"]
    elif suite in LIBRARIES or suite.startswith("bundle-"):
        module = LIBRARIES["messages" if suite.startswith("bundle-") else suite][1].split("/build/")[0].replace("/", ":")
        tasks = [f":{module}:assembleDebugAndroidTest"]
        if suite == "retention":
            extra = ["-Ppersonalhub.coreQaSuffix=.qa14"]
    elif suite == "arrival":
        tasks = [":feature:luoghi:assembleDebugAndroidTest"]
    else:
        suffix = "83" if suite in GEO else SUFFIX.get(suite, APP_SUFFIX.get(suite, ""))
        tasks = [":app:assembleQa", ":app:assembleQaAndroidTest"]
        extra = ["-Ppersonalhub.qaSuffix=.qa" + suffix]
        if suite == "workflowy":
            extra.append("-Ppersonalhub.cloudQaLinks=true")
    assemble(["./gradlew", "--no-daemon", "--console=plain", "--max-workers=2", *tasks,
                    "-Ppersonalhub.testBuildType=qa", "-Ppersonalhub.cloudQa=true", "-Ppersonalhub.cloudQaX86=true",
                    *extra], root)


def main():
    require(hosted(), "Requires a disposable GitHub-hosted runner")
    os.umask(0o077)
    operation, suite = sys.argv[1:]
    require(suite in SUITES or suite in GEO or suite in CASES or suite in DRILLS or suite == "addresses", "Unknown optional suite")
    if operation == "prepare":
        prepare(suite)
        return
    require(operation == "run" and suite != "addresses", "Expected an Android group")
    with tempfile.TemporaryDirectory(dir=os.environ["RUNNER_TEMP"]) as folder:
        os.environ["PERSONALHUB_QA_HISTORY_DB"] = str(Path(folder, "history.sqlite3"))
        guest = Guest(Path(folder))
        if suite in DRILLS:
            restore_drill(guest, suite)
        elif suite in CASES:
            run_selected(guest, suite)
        elif suite in GEO:
            geofences(guest, suite)
        else:
            SUITES[suite](guest)


if __name__ == "__main__":
    main()
