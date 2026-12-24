"""Provision the official free OsmAnd build on a blank guest. No accounts or map purchases."""
import hashlib
import os
from pathlib import Path
import re
import time

from ci_optional_android import APP_CLASS, install_app, require, run
from ci_optional_restore import guest_events, nodes, prepare_interactive_guest

URL = "https://download.osmand.net/releases/net.osmand-5.5.1-5501.apk"
APK_SHA256 = "65ba1dfd578dbee034b4895cf0433783c9ca677d1ae61cac273482eae5eb56f2"
SIGNER = "d192f4fffff2fae37f2821e4ca44f4cbe2483e7ffa24a8472043f685dd5bed27"


def onboarding(entries):
    """Allow only an explicit dismissal on this blank guest, never a download or consent."""
    permission = "com.android.permissioncontroller"
    if any(e.get("package") == permission for e in entries):
        deny = next((e for e in entries if e.get("resource-id") == permission + ":id/permission_deny_button"
                     and e.get("package") == permission and e.get("enabled") == "true"), None)
        return deny, False
    app = [e for e in entries if e.get("package") == "net.osmand"]
    ids = {e.get("resource-id") for e in app}
    wizard = "net.osmand:id/skip_button"
    if wizard in ids or "net.osmand:id/terms_of_service_description" in ids:
        skip = next((e for e in app if e.get("resource-id") == wizard and e.get("enabled") == "true"
                     and e.get("text", "").strip().casefold() in ("skip", "skip download", "skip setup")), None)
        return skip, False
    dismiss = next((e for e in app if e.get("enabled") == "true" and
                    e.get("text", "").strip().casefold() in ("no thanks", "no, thanks", "not now", "later")), None)
    return dismiss, dismiss is None and "net.osmand:id/map_menu_button" in ids


def provision(guest):
    require(not guest.shell("pm path net.osmand || true"), "Need an empty map guest")
    apk = guest.work / "map.apk"
    run("curl", "--fail", "--silent", "--show-error", "--retry", "2", "--max-time", "300",
        "--max-filesize", "420000000", "--proto", "=https", URL, "-o", apk, timeout=800)
    with apk.open("rb") as stream:
        require(hashlib.file_digest(stream, "sha256").hexdigest() == APK_SHA256, "Map APK digest mismatch")
    sdk = Path(os.environ["ANDROID_HOME"]) / "build-tools/36.0.0"
    certs = run(sdk / "apksigner", "verify", "--print-certs", apk).decode()
    require(re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([0-9a-f]{64})$", certs, re.M) == [SIGNER],
            "Unexpected map certificate")
    badging = run(sdk / "aapt2", "dump", "badging", apk).decode()
    require("package: name='net.osmand' versionCode='5501' " in badging, "Unexpected map package")
    prepare_interactive_guest(guest)
    require(b"Success" in guest.adb("install", apk, timeout=240), "Map install failed")
    resolved = guest.shell("cmd package resolve-activity --brief -a android.intent.action.MAIN "
                           "-c android.intent.category.LAUNCHER net.osmand || true").splitlines()
    component = resolved[-1] if resolved else ""
    if not re.fullmatch(r"net\.osmand/[A-Za-z0-9._]+", component):
        launch = re.search(r"^launchable-activity: name='([A-Za-z0-9._]+)'", badging, re.M)
        require(launch, "No launcher declared in signed OsmAnd build")
        component = "net.osmand/" + launch[1]
    require("Status: ok" in guest.shell("am start -W -n " + component), "OsmAnd did not start")
    # A map can be visible underneath its welcome screen. Wait for the
    # unobstructed map on two successive accessibility snapshots.
    stable = 0
    seen = {}
    deadline = time.monotonic() + 120
    while time.monotonic() < deadline:
        time.sleep(1)
        entries = nodes(guest, {"net.osmand", "com.android.permissioncontroller"})
        action, ready = onboarding(entries)
        # Report only fixed states. No text, coordinates or accessibility dumps.
        ids = {e.get("resource-id") for e in entries}
        if action is not None:
            state = ("deny" if action.get("package") == "com.android.permissioncontroller"
                     else "skip" if action.get("resource-id") == "net.osmand:id/skip_button" else "dismiss")
        elif ready:
            state = "ready"
        elif any(e.get("package") == "com.android.permissioncontroller" for e in entries):
            state = "permission"
        elif "net.osmand:id/skip_button" in ids:
            state = "unexpected-skip"
        elif "net.osmand:id/terms_of_service_description" in ids:
            state = "terms"
        else:
            state = "loading" if entries else "no-map-window"
        seen[state] = seen.get(state, 0) + 1
        stable = stable + 1 if ready else 0
        if stable >= 2:
            break
        if action is None:
            continue
        left, top, right, bottom = map(int, re.findall(r"\d+", action["bounds"]))
        require(right > left and bottom > top, "Expected visible dismissal control")
        guest.shell(f"input tap {(left + right) // 2} {(top + bottom) // 2}")
    print("Map setup states", seen, flush=True)
    if stable < 2:
        print("Guest events", guest_events(guest), flush=True)
        raise RuntimeError("Map welcome screen still visible")
    guest.shell("input keyevent KEYCODE_HOME")
    package = install_app(guest, "88")
    failed = []
    for case in ("OsmAndExploreQaDeviceTest#externalMapShowsTemporaryReferenceAndReturnsToPersonalHub",
                 "PlacesDirectionsSettingsDeviceTest#directionsUsesTheFullAddressThenCoordinatesWithARealWarningToast"):
        try:
            options = {"setupDisposableMap": "true"} if case.startswith("OsmAndExplore") else {}
            guest.test(package, APP_CLASS + case, **options)
        except RuntimeError as error:
            print("FAIL", error, flush=True)
            failed.append(case)
            # Only fixed resource identifiers may leave the brand-new guest.
            ids = {e.get("resource-id", "") for e in nodes(guest, {"net.osmand"})}
            print("Map screen widgets:", sorted(i for i in ids if re.fullmatch(r"net\.osmand:id/[a-z_0-9]+", i))[:30])
    require(not failed, "Failed map cases: " + ", ".join(failed))
