# Android emulator

> **Current QA policy.** Use [Android instrumentation](../.github/workflows/android-instrumentation-ci.yml)
> for the disposable GitHub-hosted emulator and [Android tooling](../.github/workflows/android-consumer-preflight.yml)
> for controller tests. The older workstation and Codex Cloud procedures below
> document legacy tooling only. Do not start a local AVD or use a fallback provider.
> Keep all device safeguards for separately authorized physical work.

Choose an environment through the [Android QA policy](AGENT_WORKFLOWS.md#device-choice-and-targeting).
Keep one device owner per running AVD and use isolated QA packages and fixtures.

`Pixel_8a` is the canonical PersonalHub AVD name. Discover its
runtime serial every time; never store or assume an `emulator-*` value.

Use the canonical control facade from the PersonalHub repository:

```bash
python3 tools/android_emulator_control.py status
python3 tools/android_emulator_control.py start
python3 tools/android_emulator_control.py wait
python3 tools/android_emulator_control.py stop
python3 tools/android_emulator_control.py smoke --timeout 90
```

`start` is idempotent: it reuses a healthy `Pixel_8a`, waits on an existing
booting/offline `Pixel_8a` instead of launching a second one, otherwise starts it
from the CLI without a graphical window (`-no-window`), no boot animation, and no snapshot
load/save. Readiness means the discovered target is in ADB state `device` and
`sys.boot_completed=1`. The returned JSON contains the live serial to pass to
every later `adb -s <serial> ...` command.

The facade delegates low-level ADB/AVD work to `android_target_preflight.py` but
adds safety guarantees for future automation: a failed `start` cleans only
Pixel_8a processes created by that invocation, never a pre-existing emulator;
an offline ADB row is not presented as the canonical target unless identity is
actually known; imports suppress Python bytecode writes so ordinary validation
cannot dirty the repository with `__pycache__`; and `smoke` reserves time for a
final stop instead of allowing startup to consume the cleanup budget. The older
preflight CLI remains available for compatibility, but new Codex workflows
should use the facade above.

## Connected-test target safety

Gradle `connected*AndroidTest` tasks can select **every** ADB-connected device, including
an attached physical Pixel, even with `ANDROID_SERIAL` set. Run these tasks only
through `python3 tools/android_connected_test_gate.py -- ./gradlew ...`.
The gate rejects Gradle connected tests unless there is exactly one online
emulator and no additional physical/offline target. When another target is
attached, build the instrumentation APK first, then run the test on the
facade-returned emulator serial using `adb -s <serial> shell am instrument ...`
through the same gate. Do not issue unscoped `adb shell am instrument`.

Physical-device instrumentation requires an explicit serial, the gate's
`--allow-physical-device` opt-in and the separate Fedora/Telegram notification
protocol before and after any disruptive Pixel testing; this opt-in never
permits unscoped Gradle connected tests.

## Historical controller verification

Run the complete emulator infrastructure unit gate exactly once:

```bash
PYTHONDONTWRITEBYTECODE=1 python3 tools/test_android_emulator_stack.py
```

That runner loads the historical preflight suite, the regression suite and the
facade suite, and also rejects tracked `.pyc`, `.pyo` or `__pycache__` artifacts.
If it passes, do **not** rerun its component suites separately. For a task that
actually requires host/runtime verification, follow it with at most one:

```bash
python3 tools/android_emulator_control.py smoke --timeout 90
```

The smoke JSON already certifies boot completion, the live target, exactly one
canonical Pixel_8a process and a clean final stop. Do not repeat manual ADB/AVD
process discovery or a second stop/start sequence after a PASS. This two-command
flow is the complete emulator-infrastructure verification contract.

`--timeout` bounds each requested operation. `smoke` rejects unrealistically
small budgets before touching the emulator and reserves a cleanup window for the
final stop. A single low-level helper operation attempts each ADB recovery class
at most once, so a persistently `offline` device cannot trigger repeated
`adb reconnect offline` calls during polling.

The facade runs a cold boot with snapshots disabled. Android Studio and a GUI
are optional. The 90-second health check is for the accelerated profile.

If startup is blocked, inspect `/tmp/personalhub-pixel_8a-emulator.log`. The
helper identifies the canonical AVD from its actual `Pixel_8a` host process;
an unrelated offline AVD does not block a Pixel_8a launch. `stop` can terminate
the canonical AVD through the emulator process when ADB cannot address it as a
normal `device`. For a boot timeout, inspect the returned JSON and emulator log;
do not immediately repeat an identical start without new evidence. Do not wipe
or recreate the AVD merely to recover a snapshot: snapshots are not used by
this procedure. A renderer fallback is attempted once only when the failed
launch log contains concrete GPU/renderer error evidence, and only after the
first process and any residual Pixel_8a PID have been terminated.

For a diagnosed renderer failure, the controller accepts a bounded override such as
`PERSONALHUB_EMULATOR_GPU=host python3 tools/android_emulator_control.py start`.
Allowed values are auto, host, software, swiftshader and swiftshader_indirect.
The existing automatic software recovery takes precedence over this override.
Do not change the AVD data or weaken host protections to work around a renderer crash.

For clean Play-certificate QA without replacing an existing private installation,
stop the controller first, then set `PERSONALHUB_EMULATOR_DATA_DIR` to a private
0700 test directory for `start`. This selects separate userdata/cache images;
it never uses `-wipe-data`. Verify the returned target has no existing PersonalHub
installation before installing the Play APK set. Stop it after QA; an ordinary
start without this override reopens the preserved original AVD userdata.

## Codex Cloud

For host-only QA, use the existing Gradle tests and the
[JUnit history runner](ANDROID_TEST_HISTORY.md). The measured host suites
cover launcher and deep-link contracts, Compose archive navigation,
and alarm and notification scheduling with synthetic fixtures.
Host measurements

See the Codex Cloud measurements before selecting
a runtime profile on an executor without KVM. The tested AOSP API 30 image
lacks the SQLite `json_each` function used by PersonalHub's Room open callback.
Use a profile with a successful Room open test for application acceptance.

For Fedora parity, see the measured Fedora profile.
Use the same official SDK image and reproduce the AVD settings in a private
Cloud AVD with new userdata. The measured Android 16 accelerated run stopped
at the KVM check. The Android 15 reference trial reached QA installation
before the launcher became unresponsive.

Use a task-specific checkout, SDK and Gradle cache under a task-owned path,
and a private directory for AVD storage and evidence. The facade uses the
executor's canonical `Pixel_8a` name and ADB server. Use separate executors
for parallel device sessions. On a shared executor, use the same exclusive
lock for every device session and hold it through installation, interactive
checks and cleanup. Host-only tasks use their own worktrees and can proceed
independently of the device lock.

```bash
umask 077
export PH_QA_ROOT=/workspace/scratch/personalhub-qa
export ANDROID_HOME="$PH_QA_ROOT/sdk" GRADLE_USER_HOME="$PH_QA_ROOT/gradle"
export ANDROID_USER_HOME="$PH_QA_ROOT/android"
export ANDROID_AVD_HOME="$ANDROID_USER_HOME/avd"
export PATH="$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$PATH"
mkdir -p "$ANDROID_AVD_HOME" "$PH_QA_ROOT/tmp"
export TMPDIR="$PH_QA_ROOT/tmp"
```

Use Java 21, the repository Gradle wrapper, and official SDK packages. Install
the Linux command-line tools under `$ANDROID_HOME/cmdline-tools/latest`.
Install only the platform and build components needed for host checks. Add
the emulator and an image for a runtime check. The Google Play image includes
Play Services without requiring a personal login for emulator startup.
[Android command-line tools](https://developer.android.com/studio#command-tools)

```bash
sdk_cli="$ANDROID_HOME/cmdline-tools/latest/bin/android"
for package in 'platforms;android-37.1' 'build-tools;36.0.0' 'ndk;28.2.13676358'; do
  "$sdk_cli" sdk install --sdk="$ANDROID_HOME" "$package"
done
# For Android runtime QA, select a system image that meets the scenario.
for package in platform-tools emulator 'system-images;android-35;google_apis_playstore;x86_64'; do
  "$sdk_cli" sdk install --sdk="$ANDROID_HOME" "$package"
done
```

Set Java's HTTPS proxy from the executor's configuration when downloads need
it. Where Java lacks the executor CA, import that CA into a private copy of
the JDK trust store and point `javax.net.ssl.trustStore` at the copy. Codex
Cloud used `-Dhttps.proxyHost` and `-Dhttps.proxyPort` plus a copy of the
JDK trust store containing the CA supplied by the executor.

```bash
./gradlew --no-daemon --console=plain --max-workers=3 \
  :app:assembleQa :app:assembleQaAndroidTest \
  -Ppersonalhub.testBuildType=qa -Ppersonalhub.cloudQa=true
```

The opt-in builds only the `.qa` app and its test APK, or the explicitly
listed isolated library test APK tasks. It uses the SDK debug certificate.
For an x86_64 cloud emulator, add `-Ppersonalhub.cloudQaX86=true` to the same
command to package only x86_64 native libraries in the QA app. This option
requires `-Ppersonalhub.cloudQa=true`. Use the separate physical-device
build options for Pixel QA.
Run release builds through the signed release procedure. Keep SDK packages
and Gradle dependencies cached within a trusted task workspace if available.
Use distinct Gradle homes or sequential access across concurrent executors.
Keep writable AVD images, signing files and evidence out of shared caches.

Check both `/dev/kvm` access and `emulator -accel-check`. Prepare the AVD once
with this configuration for the Google Play image.

```bash
exec 9>/tmp/personalhub-cloud-avd.lock
flock -n 9 || exit 1
printf 'no\n' | "$ANDROID_HOME/cmdline-tools/latest/bin/avdmanager" create avd \
  --name Pixel_8a --package 'system-images;android-35;google_apis_playstore;x86_64' --device pixel_8a
python3 tools/configure_ci_emulator.py --cloud
python3 tools/android_emulator_control.py start --timeout 90
```

For an explicit software trial on a dedicated executor, set
`ANDROID_I_WANT_MY_TCG=yes`, `PERSONALHUB_EMULATOR_ACCEL=off` and
`PERSONALHUB_EMULATOR_GPU=software`, then call `start --timeout 480`. Record
cold boot and test latency before selecting this mode for routine use. Reuse an
existing AVD definition within the task and use a fresh
`PERSONALHUB_EMULATOR_DATA_DIR` for independent scenarios that need a clean
guest. The full boot remains independent of snapshots.

Read `target.serial` from the facade JSON and pass it to every ADB command.
Check `/data` capacity and verify the OS responds before installing. Capture
system ANR evidence and stop the acceptance run if the guest is unstable.
Install the exact `app-qa.apk` and
`app-qa-androidTest.apk`, and stop if installation fails. Record their hashes
and use the [history gate](ANDROID_TEST_HISTORY.md) with scoped instrumentation
and an explicit synthetic scenario.

```bash
python3 tools/android_connected_test_gate.py --history-context "$evidence/context.json" \
  --history-log "$evidence/timer.log" -- \
  timeout --signal=TERM --kill-after=15s 6m adb -s "$serial" shell am instrument -w -r \
  -e class 'com.gernalix.personalhub.TimerAdaptiveContinuityEmulatorTest' \
  com.gernalix.personalhub.qa.test/androidx.test.runner.AndroidJUnitRunner
```

Use `python3 tools/android_ui_summary.py --serial "$serial"` to inspect
navigation and capture `adb -s "$serial" exec-out screencap -p` and scoped
logcat in the private evidence directory. `adb -s "$serial" emu geo fix
<longitude> <latitude>` injects a synthetic route on supported emulators.
Verify the app event and permission state separately from injection. A GMS
package or mock location readback alone certifies neither geofence delivery
nor a real journey. For a synthetic Play Services route use the existing
`PlacesGeofenceAvdDeviceTest#distantArrivalSurvivesMissingPriorExit` with
`-e geofenceAvdAuthorized true` after a normal startup on an empty QA app with
a numeric `-Ppersonalhub.qaSuffix=.qa123` and the matching `.qa123.test`
runner package. Follow the test's location and notification permission requirements. Use
existing emulator-safe tests for [alerts](ALERTS.md), timers, SQLite and Room.
Keep existing physical tests and their guards for
hardware claims. Call `python3 tools/android_emulator_control.py stop` in the
same session before releasing the lock. Keep ADB and emulator services bound
to the executor's loopback interface.

### AOSP Automated Test Device for database instrumentation

On an executor without KVM, the AOSP ATD image
`system-images;android-35;aosp_atd;x86_64` passed a synthetic database test in
software emulation. Use a separate task-owned AVD home and the same executor
lock as for other images. The measured profile used two vCPUs, 3 GiB RAM and
a 540×1200 framebuffer at 210 dpi. It used `ANDROID_I_WANT_MY_TCG=yes` and
`PERSONALHUB_EMULATOR_ACCEL=off`, with the renderer override unset and a
420-second startup budget. See the measurements
for cold and repeated boot times and the host storage needed at launch.

After installing the ATD image and using its package ID to create `Pixel_8a`,
set the following values in the private AVD's `config.ini` before starting it.

```ini
hw.cpu.ncore=2
hw.ramSize=3072
hw.lcd.width=540
hw.lcd.height=1200
hw.lcd.density=210
skin.name=540x1200
skin.path=_no_skin
skin.dynamic=yes
disk.dataPartition.size=6442450944
```

```bash
./gradlew --no-daemon --console=plain --max-workers=3 \
  :core:database:assembleDebugAndroidTest -Ppersonalhub.cloudQa=true
apk=core/database/build/outputs/apk/androidTest/debug/database-debug-androidTest.apk
adb -s "$serial" install --no-streaming -t -r "$apk"
adb -s "$serial" shell pm path com.gernalix.personalhub.core.database.test
```

After a successful install and `pm path` readback, set `app_id` in the
history context to `com.gernalix.personalhub.core.database.test` and use the
same SHA-256 for `apk_sha256` and `test_apk_sha256`. This APK is both the
runner and its target.

```bash
python3 tools/android_connected_test_gate.py --history-context "$evidence/context.json" \
  --history-log "$evidence/wal.log" -- \
  timeout --signal=TERM --kill-after=15s 4m adb -s "$serial" shell am instrument -w -r \
  -e class 'com.gernalix.personalhub.core.database.LocalHistoryInverseDeviceTest#committedInverseAndProvenanceSurviveAFileBackedWalReopen' \
  com.gernalix.personalhub.core.database.test/androidx.test.runner.AndroidJUnitRunner
```

The test verifies a file-backed SQLite WAL reopen, compensation and
provenance. Use the full app QA APKs for app startup, Room open, navigation
and platform integration acceptance.

Google APIs ATD in software emulation resolved the Google Play Services
location component and returned an Activity startup measurement. The test
recorded ANRs during startup and instrumentation. The standard Android 14
Google APIs image with SwiftShader timed out on its first and second boots.
Consult the measurements before choosing a target for full-app QA or
geofence delivery.
