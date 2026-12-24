"""Explicit process-boundary restore drills on disposable Android 15 emulators."""
import re
import time
import xml.etree.ElementTree as ET
from concurrent.futures import ThreadPoolExecutor

from ci_optional_android import APP, APP_CLASS, ACTIVITY, MESSAGES, LIBRARIES, hosted, install_app, require

PICKERS = {"com.google.android.documentsui", "com.android.documentsui"}
UI = APP + "17"


def wait_until(check, reason, seconds=45):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        value = check()
        if value:
            return value
        time.sleep(1)
    raise RuntimeError(reason)


def nodes(guest, packages):
    path = "/data/local/tmp/ph-optional-dialog.xml"
    dump = guest.shell(f"uiautomator dump {path} >/dev/null 2>&1 && cat {path}; rm -f {path}", timeout=30)
    pos = dump.find("<hierarchy")
    if pos < 0 or "</hierarchy>" not in dump:
        return []
    root = ET.fromstring(dump[pos:dump.index("</hierarchy>") + len("</hierarchy>")])
    return [n.attrib for n in root.iter("node") if n.get("package") in packages]


def choose(guest, packages, label, pattern, scroll=False):
    require(packages in (PICKERS, {UI}), "Only the system picker or owned restore UI may receive input")
    print("Looking for", label, flush=True)

    def try_once():
        entries = nodes(guest, packages)
        for node in entries:
            values = [node.get(k, "") for k in ("text", "content-desc")]
            if node.get("enabled") == "true" and any(re.fullmatch(pattern, v, re.I) for v in values):
                x1, y1, x2, y2 = map(int, re.findall(r"\d+", node["bounds"]))
                if 0 <= x1 < x2 <= 720 and 0 <= y1 < y2 <= 1600:
                    guest.shell(f"input tap {(x1 + x2) // 2} {(y1 + y2) // 2}")
                    return True
        if entries and scroll:
            guest.shell("input swipe 375 1240 375 560 500")
        return False

    wait_until(try_once, f"Missing {label}")
    time.sleep(1)


def process_events(events):
    # The third field is the process. Do not match the reason, which can
    # refer to a different app (for instance the new foreground activity).
    roles = {MESSAGES: "test", "com.android.systemui": "system-ui", "com.android.launcher3": "launcher",
             "system_server": "system", "com.android.providers.media": "media", **{p: "picker" for p in PICKERS}}
    entries = re.findall(r"\bam_(anr|crash)\s*(?:\(\s*\d+\))?:\s*\[\d+,\d+,([^,\]\n]+),", events)
    return sorted({("stall" if kind == "anr" else "crash") + "/" + roles.get(process.split(":")[0], "other")
                   for kind, process in entries})


def prepare_home(guest, issues):
    # A cold AOSP image can already have an unresponsive launcher before
    # installation. Restart just that disposable home process, at most once.
    if "stall/launcher" not in issues:
        return
    require(hosted() and not guest.contexts and re.fullmatch(r"emulator-\d+", guest.serial)
            and guest.shell("getprop ro.kernel.qemu") == "1"
            and guest.shell("getprop ro.hardware") in ("ranchu", "goldfish")
            and guest.shell("getprop ro.build.version.sdk") == "35"
            and guest.shell("am get-current-user") == "0"
            and not guest.shell(f"pm path {MESSAGES} || true")
            and not guest.shell(f"pm path {UI} || true"), "Expected a clean hosted guest")

    def processes():
        return set(guest.shell("pidof com.android.launcher3 || true").split())

    old = processes()
    guest.shell("am force-stop --user 0 com.android.launcher3")
    # Stopping the foreground launcher and Android creating its replacement
    # are asynchronous. Wait for the old PID to leave before checking HOME.
    wait_until(lambda: processes().isdisjoint(old), "Old guest launcher is still running", seconds=30)
    result = guest.shell("am start -W --user 0 -a android.intent.action.MAIN "
                         "-c android.intent.category.HOME -p com.android.launcher3")
    require("Status: ok" in result, "The guest launcher did not restart")
    guest.shell("cmd activity wait-for-broadcast-idle", timeout=120)

    def replaced():
        current = processes()
        return current and current.isdisjoint(old)

    wait_until(replaced, "Expected a fresh launcher process", seconds=30)
    print("Recovered stalled guest launcher before QA installation", flush=True)


def guest_events(guest):
    return process_events(guest.shell("logcat -b events -v brief -d am_anr:I am_crash:I '*:S'"))


def prepare_interactive_guest(guest):
    # The document picker and external map both need a responsive launcher.
    # Repair only a pre-existing launcher stall before installation.
    def ready():
        return (guest.shell("getprop sys.boot_completed") == "1"
                and guest.shell("getprop init.svc.bootanim") in ("", "stopped")
                and float(guest.shell("cat /proc/uptime").split()[0]) >= 60)

    wait_until(ready, "Guest boot is incomplete", seconds=90)

    before_install = guest_events(guest)
    if before_install:
        print("Guest events before installation", before_install, flush=True)
    prepare_home(guest, before_install)


def bundle(guest, mode):
    prepare_interactive_guest(guest)
    try:
        verify_bundle(guest, mode)
        issues = guest_events(guest)
        require(not any(issue.endswith("/test") for issue in issues), "Bundle test process failed")
        if issues:
            print("Guest events", issues, flush=True)
    except Exception:
        # Distinguish a test app exit from a stalled Android service. Only
        # fixed categories and numeric Android reason codes may leave the guest.
        issues = guest_events(guest)
        exits = guest.shell(f"dumpsys activity exit-info {MESSAGES}")
        codes = re.findall(r"\breason=(\d{1,3})\b[^\n]*?\bsubreason=(\d{1,3})\b", exits)[:4]
        print("Bundle events", issues, "exit codes", codes, flush=True)
        raise


def verify_bundle(guest, mode):
    package, apk, prefix = LIBRARIES["messages"]
    guest.install(package, apk)
    guest.shell("cmd activity wait-for-broadcast-idle", timeout=120)
    case = prefix + "BundleRestoreDeviceTest#"
    prepare = case + "prepareAndRestoreRealOwners"
    if mode == "commit":
        guest.test(package, prepare, restore_mode=mode, selectFixture="true")
    else:
        require(mode == "pending", "Unexpected restore mode")
        with ThreadPoolExecutor(max_workers=1) as pool:
            future = pool.submit(guest.invoke, package, prepare, 330, restore_mode=mode, selectFixture="true")

            def pending():
                if future.done():
                    guest.passed(future.result(), prepare)
                    raise RuntimeError("Restore ended before the planned interruption")
                value = guest.shell(f"run-as {MESSAGES} cat files/bundle-qa-awaiting-kill 2>/dev/null || true")
                return value == "READY"

            wait_until(pending, "No persisted interrupted-restore marker", seconds=150)
            guest.shell(f"am force-stop {MESSAGES}")
            interrupted(future.result(), "prepareAndRestoreRealOwners")
    guest.test(package, case + "freshProcessVerifiesRecoveryAndRebackup")


def interrupted(result, method):
    # The connected gate must reject a deliberately terminated runner. Require
    # its exact progress marker and then a *separate* passing recovery test.
    output = result.stdout
    codes = re.findall(r"^INSTRUMENTATION_STATUS_CODE: (-?\d+)$", output, re.M)
    print("Planned process boundary:", method, "gate", result.returncode, "statuses", codes,
          "process exit", "shortMsg=Process " in output, flush=True)
    require(result.returncode == 2 and f"INSTRUMENTATION_STATUS: test={method}" in output
            and "INSTRUMENTATION_STATUS_CODE: 1" in output and "INSTRUMENTATION_STATUS_CODE: -2" not in output
            and "FAILURES!!!" not in output and "shortMsg=Process " in output,
            "Unexpected instrumentation exit during planned restart")
    print("INTERRUPTED as planned", method, "— awaiting independent readback", flush=True)


def restore(guest, foreground):
    if foreground:
        prepare_interactive_guest(guest)
    package = install_app(guest, "17")
    case = APP_CLASS + "CompleteRestoreUiDeviceTest#"
    readback = APP_CLASS + "CompleteRestoreUiReadbackDeviceTest#"
    guest.shell(f"pm grant {package} android.permission.POST_NOTIFICATIONS")
    if not foreground:
        method = "leaveActivityDuringAcceptedRestoreStillReachesProductionRestart"
        started = time.monotonic()
        result = guest.invoke(package, case + method, 270)
        waits = re.findall(r"^INSTRUMENTATION_STATUS: qa_restore_wait_seconds=(30|60|90)$", result.stdout, re.M)
        journals = re.findall(r"^INSTRUMENTATION_STATUS: qa_restore_journal=(true|false)$", result.stdout, re.M)
        print("Restore boundary seconds", round(time.monotonic() - started, 1),
              "after screen close", waits, "journal present", journals, flush=True)
        if "INSTRUMENTATION_STATUS_CODE: -2" in result.stdout:
            # Give a redacted failing class, line and category even after
            # acknowledgement. A failed assertion is never an expected exit.
            guest.passed(result, case + method)
            raise RuntimeError("Restore failed before restart")
        if "INSTRUMENTATION_STATUS: qa_left_before_replacement=true" not in result.stdout:
            guest.passed(result, case + method)
            raise RuntimeError("No acknowledgement that the screen was closed before replacement")
        interrupted(result, method)
        guest.test(package, readback + "newActualApplicationReadsCommittedDataAfterTheScreenWasDestroyed")
        return
    prepared = guest.test(package, case + "prepareUninstrumentedForegroundRestore")
    source = re.search(r"qa_source_name=(PersonalHubRestoreQA-[0-9a-f-]{36}\.zip)", prepared.stdout)
    require(source, "Missing unique backup receipt")
    require("Status: ok" in guest.shell(f"am start -W -n {package}/{ACTIVITY}"), "Normal startup failed")
    old_pid = guest.shell("pidof " + package)
    require(old_pid.isdecimal(), "Missing foreground process")
    choose(guest, {UI}, "settings", "Settings")
    choose(guest, {UI}, "database", "Database and backup")
    choose(guest, {UI}, "complete restore", "Restore complete backup", scroll=True)
    # MediaStore's recent-items query may omit application/zip. Follow the
    # actual isolated directory and select only our unique source name.
    expected = re.escape(source[1][:-4]) + r"(?:\.zip)?"
    entries = wait_until(lambda: nodes(guest, PICKERS), "Missing DocumentsUI")
    if not any(re.fullmatch(expected, n.get("text", "")) for n in entries):
        choose(guest, PICKERS, "storage locations", "Show roots|Open navigation drawer|Show navigation drawer")
        choose(guest, PICKERS, "downloads", "Downloads")
        choose(guest, PICKERS, "synthetic restore directory", "PersonalHubRestoreQA")
    choose(guest, PICKERS, "prepared ZIP", expected)
    choose(guest, {UI}, "restore confirmation", "Restore")
    wait_until(lambda: guest.shell("pidof " + package + " || true") != old_pid,
               "The original application did not exit", seconds=90)
    wait_until(lambda: guest.shell("pidof " + package + " || true").isdecimal(),
               "Application did not restart", seconds=60)
    guest.test(package, readback + "readsCommittedDataAfterTheUninstrumentedUiRestart", expected_old_pid=old_pid)
