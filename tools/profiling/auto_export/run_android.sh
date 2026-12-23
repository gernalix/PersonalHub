#!/usr/bin/env bash
set -euo pipefail
umask 077

if (( $# < 3 )); then
  echo 'Usage: run_android.sh <live-emulator-serial> <isolated-core-test-apk> <new-evidence-dir> [instrumentation args...]' >&2
  exit 2
fi
serial=$1
apk=$(realpath "$2")
evidence=$(realpath -m "$3")
shift 3
repo=$(git -C "$(dirname "$0")" rev-parse --show-toplevel)
cd "$repo"
package=com.gernalix.personalhub.core.database.test.qa71
case "$serial" in emulator-[0-9]*) ;; *) exit 2 ;; esac
run_id=$(python3 -c 'import uuid; print(uuid.uuid4().hex)')
mkdir "$evidence"
: "${ANDROID_HOME:?Use the SDK of the verified Codex Cloud AVD}"
: "${PERSONALHUB_QA_HISTORY_DB:?Set the private PersonalHub QA history SQLite path}"
export PATH="$ANDROID_HOME/platform-tools:$PATH"

adb -s "$serial" emu avd name | tr -d '\r' > "$evidence/avd.txt"
grep -qx 'Pixel_8a' "$evidence/avd.txt"
adb -s "$serial" shell '
  for key in sys.boot_completed ro.build.version.sdk ro.product.name ro.build.fingerprint; do
    printf "%s=%s\n" "$key" "$(getprop "$key")"
  done
  service check package
  service check activity
  df -k /data
' > "$evidence/target.txt"
grep -qx 'sys.boot_completed=1' "$evidence/target.txt"
grep -qx 'ro.build.version.sdk=35' "$evidence/target.txt"
grep -qx 'ro.product.name=sdk_slim_x86_64' "$evidence/target.txt"
grep -qx 'Service package: found' "$evidence/target.txt"
grep -qx 'Service activity: found' "$evidence/target.txt"
awk '$NF=="/data/user/0" || $NF=="/data" { free=$4 }
     END { exit !(free >= 3000000) }' "$evidence/target.txt"
aapt=$(find "$ANDROID_HOME/build-tools" -type f -name aapt | sort -V | tail -1)
"$aapt" dump badging "$apk" > "$evidence/apk.txt"
grep -q "^package: name='$package'" "$evidence/apk.txt"

if [[ "${PH_ALREADY_INSTALLED:-0}" == 0 ]]; then
  timeout 180s adb -s "$serial" install --no-streaming -t -r "$apk" > "$evidence/install.txt" 2>&1
  grep -qx 'Success' "$evidence/install.txt"
fi
timeout 20s adb -s "$serial" shell pm path "$package" > "$evidence/installed-path.txt"
grep -q '^package:' "$evidence/installed-path.txt"
if [[ "${PH_ALREADY_INSTALLED:-0}" != 0 ]]; then
  remote_apk=$(sed -n 's/^package://p' "$evidence/installed-path.txt" | head -1)
  timeout 90s adb -s "$serial" shell sha256sum "$remote_apk" > "$evidence/installed-apk-sha256.txt"
  test "$(awk '{print $1}' "$evidence/installed-apk-sha256.txt")" = "$(sha256sum "$apk" | awk '{print $1}')"
fi
timeout 30s adb -s "$serial" shell dumpsys package "$package" > "$evidence/installed-package.txt"
python3 - "$apk" "$evidence" "$package" <<'PY'
import hashlib, json, pathlib, re, subprocess, sys
apk, evidence, package = sys.argv[1:]
directory = pathlib.Path(evidence)
with open(apk, "rb") as stream:
    checksum = hashlib.file_digest(stream, "sha256").hexdigest()
installed = (directory / "installed-package.txt").read_text()
version = int(re.search(r"\bversionCode=(\d+)", installed).group(1))
sha = subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip()
context = dict(device_kind="emulator", device_model="Android_ATD_built_for_x86_64",
               android_api=35, app_id=package, app_version=version, variant="core-debug-androidTest",
               apk_sha256=checksum, test_apk_sha256=checksum, environment="Codex Cloud", git_sha=sha)
(directory / "context.json").write_text(json.dumps(context, indent=2) + "\n")
PY

adb -s "$serial" logcat -T 1 -v raw PHExportCost:I '*:S' > "$evidence/logcat.log" 2>&1 &
logger=$!
trap 'kill "$logger" 2>/dev/null || true' EXIT

command=(timeout --signal=TERM --kill-after=15s "${PH_INSTRUMENT_TIMEOUT:-75m}" adb -s "$serial" shell am instrument -w -r
  -e class com.gernalix.personalhub.core.database.AutoExportCostDeviceTest
  -e autoExportCostAuthorized true -e runId "$run_id" "$@"
  "$package/androidx.test.runner.AndroidJUnitRunner")
printf '%q ' "${command[@]}" > "$evidence/command.txt"
printf '\n' >> "$evidence/command.txt"
set +e
python3 -B tools/android_connected_test_gate.py --history-context "$evidence/context.json" \
   --history-log "$evidence/instrumentation.log" -- "${command[@]}" > "$evidence/gate.log" 2>&1
status=$?
set -e
printf '%s\n' "$status" > "$evidence/exit.txt"
kill "$logger" 2>/dev/null || true
wait "$logger" 2>/dev/null || true
python3 - "$evidence" "$run_id" <<'PY'
import json, pathlib, sys
directory = pathlib.Path(sys.argv[1])
with (directory / "logcat.log").open(errors="replace") as log, (directory / "android.jsonl").open("x") as output:
    for line in log:
        try:
            row = json.loads(line)
        except ValueError:
            continue
        if row.get("run_id") == sys.argv[2]:
            print(json.dumps(row, separators=(",", ":")), file=output)
PY
exit "$status"
