#!/usr/bin/env bash
set -euo pipefail

# The app's physical-device/SAF import tests are not emulator-CI tests. Keep
# those tests intact; execute every self-contained emulator case explicitly.
mapfile -t devices < <(adb devices | awk '$2 == "device" { print $1 }')
if (( ${#devices[@]} != 1 )) || [[ "${devices[0]:-}" != emulator-* ]]; then
  echo "Expected exactly one booted emulator and no physical device" >&2
  exit 1
fi
serial=${devices[0]}
# Device identity is diagnostic only; native emulator-only guards remain required.
adb -s "$serial" shell getprop ro.product.model
adb -s "$serial" shell getprop ro.hardware
runner=com.gernalix.personalhub.qa.test/androidx.test.runner.AndroidJUnitRunner

capture_failure() {
  local test_name=$1
  if [[ "$test_name" == WidgetUpgradeDeviceTest#* ]]; then
    adb -s "$serial" logcat -d -v brief -s WidgetUpgradeQA:I || true
  fi
  local diagnostics=build/ci-instrumentation-diagnostics
  mkdir -p "$diagnostics"
  printf '%s\n' "$test_name" > "$diagnostics/test-case.txt"
  python3 -c 'import sys; from pathlib import Path; sys.path.insert(0,"tools"); from android_ui_summary import _dump_xml; Path(sys.argv[2]).write_text(_dump_xml(sys.argv[1]))' "$serial" "$diagnostics/window.xml" || true
  adb -s "$serial" exec-out screencap -p > "$diagnostics/screen.png" || true
  adb -s "$serial" logcat -d -b crash > "$diagnostics/crash.log" || true
  adb -s "$serial" shell dumpsys activity lastanr > "$diagnostics/last-anr.txt" || true
  adb -s "$serial" shell dumpsys dropbox --print data_app_anr > "$diagnostics/app-anr-dropbox.txt" || true
  adb -s "$serial" shell dumpsys dropbox --print system_app_anr > "$diagnostics/system-app-anr-dropbox.txt" || true
  adb -s "$serial" logcat -d -b system -v threadtime > "$diagnostics/system.log" || true
  adb -s "$serial" shell dumpsys meminfo > "$diagnostics/meminfo.txt" || true
  for module in PEOPLE SUBSTANCES WORDPULSE; do
    for extension in xml png; do
      local exact=/sdcard/Android/data/com.gernalix.personalhub.qa/files/module-search-startup-$module.$extension
      if adb -s "$serial" shell test -f "$exact"; then
        adb -s "$serial" pull "$exact" "$diagnostics/" >/dev/null || true
      fi
    done
  done
}

# These exact APKs were prepared before emulator boot by the workflow. Never
# start a redundant Gradle JVM while the device is finishing its first boot.
test -s app/build/outputs/apk/qa/app-qa.apk
test -s app/build/outputs/apk/androidTest/qa/app-qa-androidTest.apk
wait_for_broadcast_idle() {
  if ! timeout --signal=TERM --kill-after=5s 90s adb -s "$serial" shell cmd activity wait-for-broadcast-idle; then
    capture_failure "$1"
    return 1
  fi
}
assert_clean_boot() {
  local result
  if ! result=$(adb -s "$serial" shell dumpsys activity lastanr); then
    capture_failure emulator_boot_anr_readback
    return 1
  fi
  if [[ "$result" != *'<no ANR has occurred since boot>'* ]]; then
    echo 'Emulator boot did not provide an ANR-free baseline; app tests were not started' >&2
    capture_failure emulator_first_boot_system_anr
    return 1
  fi
}
assert_ci_display() {
  local actual_size actual_density
  if ! actual_size=$(adb -s "$serial" shell wm size) || \
     ! actual_density=$(adb -s "$serial" shell wm density); then
    capture_failure emulator_display_readback
    return 1
  fi
  printf '%s\n%s\n' "$actual_size" "$actual_density"
  if [[ "$actual_size" != *'Physical size: 720x1600'* || \
        "$actual_density" != *'Physical density: 280'* ]]; then
    echo 'CI display preparation was not applied; app tests were not started' >&2
    capture_failure emulator_display_mismatch
    return 1
  fi
}
assert_ci_display
wait_for_broadcast_idle emulator_first_boot
if ! assert_clean_boot; then
  # The runner unlocks the newly booted launcher before its first window can
  # draw on some hosted VMs. Recover infrastructure once, before installing
  # either QA package. Later ANRs and every test failure still fail directly.
  boot_anr=$(timeout 5s adb -s "$serial" shell dumpsys activity lastanr)
  if [[ "${GITHUB_ACTIONS:-false}" != true || "$boot_anr" != *'com.android.launcher3'* ]]; then
    exit 1
  fi
  old_boot=$(adb -s "$serial" shell cat /proc/sys/kernel/random/boot_id | tr -d '\r')
  test -n "$old_boot"
  adb -s "$serial" reboot
  deadline=$((SECONDS + 180))
  ready=false
  while (( SECONDS < deadline )); do
    new_boot=$(timeout 5s adb -s "$serial" shell cat /proc/sys/kernel/random/boot_id 2>/dev/null | tr -d '\r' || true)
    completed=$(timeout 5s adb -s "$serial" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true)
    if [[ -n "$new_boot" && "$new_boot" != "$old_boot" && "$completed" == 1 ]]; then
      ready=true
      break
    fi
    sleep 2
  done
  if [[ "$ready" != true ]]; then
    capture_failure emulator_reboot_timeout
    exit 1
  fi
  wait_for_broadcast_idle emulator_reboot
  assert_ci_display
  assert_clean_boot
fi
# Fresh QA APKs are unminified and have no installed ART profile. Compile them
# before instrumentation: otherwise interpreting first-database creation while
# the Google image finishes booting can exhaust Android's process-start limit
# before the runner executes even its first test. Keep this preparation scoped
# to the two isolated QA packages, bounded and fail-closed (never retry a test).
prepare_qa_compilation() {
  local package_name result
  for package_name in com.gernalix.personalhub.qa com.gernalix.personalhub.qa.test; do
    if ! result=$(timeout --signal=TERM --kill-after=5s 3m \
      adb -s "$serial" shell cmd package compile -m speed -f "$package_name" 2>&1); then
      printf 'QA compilation failed: %s\n%s\n' "$package_name" "$result" >&2
      capture_failure "compile_$package_name"
      return 1
    fi
    if [[ "$result" != 'Success' ]]; then
      printf 'Unexpected QA compilation result: %s\n%s\n' "$package_name" "$result" >&2
      capture_failure "compile_$package_name"
      return 1
    fi
    printf 'Prepared ART compilation: %s\n' "$package_name"
  done
}
run_app_test() {
  local test_name=$1 result
  shift
  if ! result=$(python3 tools/android_connected_test_gate.py -- \
    timeout --signal=TERM --kill-after=15s 3m \
    adb -s "$serial" shell am instrument -w -r \
    -e class "com.gernalix.personalhub.$test_name" "$@" "$runner" 2>&1); then
    printf 'Instrumentation command failed: %s\n%s\n' "$test_name" "$result" >&2
    capture_failure "$test_name"
    return 1
  fi
  if [[ "$result" != *'OK (1 test)'* || "$result" == *'INSTRUMENTATION_STATUS_CODE: -'* ]]; then
    printf 'Instrumentation failed: %s\n%s\n' "$test_name" "$result" >&2
    capture_failure "$test_name"
    return 1
  fi
  printf 'PASS %s\n' "$test_name"
}

run_widget_upgrade() {
  local old="$RUNNER_TEMP/widget-previous" package=com.gernalix.personalhub.qa
  local previous="$old/app/build/outputs/apk" installed
  [[ "$GITHUB_ACTIONS" == true && "$RUNNER_ENVIRONMENT" == github-hosted && "$serial" == emulator-* ]]
  [[ "$WIDGET_ROUTE" == widget-upgrade || "$WIDGET_ROUTE" == widget-retained ]]
  installed=$(adb -s "$serial" shell pm list packages "$package")
  [[ -z "$installed" ]] || { echo "Widget upgrade requires a fresh QA package" >&2; return 1; }
  adb -s "$serial" install "$previous/qa/app-qa.apk"
  adb -s "$serial" install "$previous/androidTest/qa/app-qa-androidTest.apk"
  wait_for_broadcast_idle widget_previous_install
  prepare_qa_compilation
  assert_clean_boot
  run_app_test 'WidgetUpgradeDeviceTest#bindOnPreviousVersion'
  echo "- Bound all providers on NV $(<"$old/NV.txt"). Kept T intact and blanked its sibling and Timer widgets." >> "$GITHUB_STEP_SUMMARY"

  # Do not stop or clear the package before replacement. The production receivers
  # must rebuild the host views without the aid of a foreground launch.
  if [[ "$WIDGET_ROUTE" == widget-retained ]]; then
    adb -s "$serial" install -r "$RUNNER_TEMP/widget-through/app/build/outputs/apk/qa/app-qa.apk"
    wait_for_broadcast_idle widget_intermediate_upgrade
    assert_clean_boot
  fi
  adb -s "$serial" install -r app/build/outputs/apk/qa/app-qa.apk
  wait_for_broadcast_idle widget_upgrade
  adb -s "$serial" install -r app/build/outputs/apk/androidTest/qa/app-qa-androidTest.apk
  wait_for_broadcast_idle widget_test_upgrade
  prepare_qa_compilation
  assert_clean_boot
  run_app_test 'WidgetUpgradeDeviceTest#existingWidgetsWorkAfterUpgrade' -e widgetSource "$(<"$old/NV.txt")"
  echo '- T showed a failure for a refused intake and a missing History event. One successful "T added" matched one 2 mg intake in History, Substances History and Manage intakes.' | tee -a "$GITHUB_STEP_SUMMARY"
  echo '- Verified the second substance, stock, Timer event, macro and session on their original bindings.' >> "$GITHUB_STEP_SUMMARY"
  adb -s "$serial" shell am force-stop "$package"
  run_app_test 'WidgetUpgradeDeviceTest#actionsSurviveProcessRestart'
  assert_clean_boot
  adb -s "$serial" logcat -d -v brief -s WidgetUpgradeQA:I
  echo '- Restarted the Android 15 process and checked History again. Opening the app restored blank widgets without repeating actions.' | tee -a "$GITHUB_STEP_SUMMARY"
}

if [[ "${1:-}" == widget-upgrade ]]; then
  run_widget_upgrade
  exit 0
fi

adb -s "$serial" install -r app/build/outputs/apk/qa/app-qa.apk >/dev/null
adb -s "$serial" install -r app/build/outputs/apk/androidTest/qa/app-qa-androidTest.apk >/dev/null
wait_for_broadcast_idle instrumentation_package_installation
prepare_qa_compilation
wait_for_broadcast_idle instrumentation_package_compilation
assert_clean_boot

run_import_cycles() {
  local cycle
  # A committed import freezes the old process. Preserve the QA database
  # between all three passes and stop immediately if any pass fails.
  for cycle in 1 2 3; do
    if (( cycle > 1 )); then
      adb -s "$serial" shell am force-stop com.gernalix.personalhub.qa
    fi
    printf 'QA import cycle %s/3\n' "$cycle"
    run_app_test "$1"
  done
}

app_tests=(
  'WorkflowyNavigationEmulatorTest#projectionReadsRoomAndExportedLinkChecksTheMountedProfile'
  'HubSearchFieldDeviceTest#delayedFilterAcknowledgementsPreserveMiddleEditsAndCursor'
  'HubSearchFieldDeviceTest#restorationRetainsTheMiddleCursorAndReplaysTheFilterDraft'
  'HubSearchFieldDeviceTest#clearButtonEmptiesSearchAndReturnsFocusToField'
  'ModuleSearchCursorQaDeviceTest#peopleKeepsTheCursorAcrossLiveContactFiltering'
  'ModuleSearchCursorQaDeviceTest#substancesKeepsTheCursorAcrossLiveStatusRefreshes'
  'ModuleSearchCursorQaDeviceTest#wordPulseKeepsTheCursorAcrossLiveSearchResults'
  'PlacesSearchDraftDeviceTest#searchKeepsEditsWhileDerivedResultsAreDelayedAndAfterStateRestoration'
  'PlacesEditorLocationDeviceTest#rapidAndroidInputPreservesAllPlaceEditorFields'
  'PlacesEditorLocationDeviceTest#savedPlacesHaveNoCatalogOrImportActions'
  'PlacesEditorLocationDeviceTest#obsoleteDownloadsAndOptInsAreRemovedWithoutChangingAddressOrVisitPreferences'
  'PlacesEmulatorQaDeviceTest#liveSearchCombinesNameAddressNotesTagsAndTheSelectedTagFilter'
  'HistoryAndPatchReviewDeviceTest#scopedAndGlobalRecordsFindOldIntakeAndOpenExactCanonicalRegistration'
  'HistoryAndPatchReviewDeviceTest#supportedUndoRestoresSyntheticPlaceAndRecordsCompensation'
  'UndoContextPersistenceDeviceTest#undoContextLinksCompensatingActivityAndClearsTransientRow'
  'HistorySearchInputQaDeviceTest#afternoonDeepLinkKeepsItsBoundsAndFindsProductTransactions'
  'SinceWhenAutonomyDeviceTest#pendingFailedLegacyImportDoesNotBlockCanonicalCreateEditOrHubAccess'
  'DatabaseVaultLegacyTableValidationTest#inertLegacyTableIsAllowedButUnexpectedTriggerIsRejected'
  'LegacySyncJournalSchemaDeviceTest#legacySyncJournalSchemaPersistsAcrossReopen'
  'LargePeoplePhotoValidationQaTest#largeOriginalPhotoValidatesAndWrongDigestIsStillRejected'
  'GlobalDatabaseInstrumentedTest#roomAndTimerWritesScheduleAndProduceExportWithoutPolling'
  'GlobalDatabaseInstrumentedTest#cleanIdleStartupHasRecoveryButNoDirtyPollingThread'
  'GlobalDatabaseInstrumentedTest#repeatedImportsDeleteOrphansButProtectAPendingRollbackCopy'
  'QuickEventWidgetClickDeviceTest#twoWidgetEventTapsCreateOneEntryEach'
  'SubstancesWidgetHostDeviceTest#twoWidgetInstancesTargetAndRecordTwoSubstancesOnceEach'
  'SubstancesWidgetHostDeviceTest#blankBoundWidgetIsRehydratedWithoutRecordingAnIntake'
  'HubDiscoverabilityEpisodesEmulatorTest#homeSearchEpisodesAndFatigueAreReachableFromUi'
  'HubTemporalDeferredQaDeviceTest#homeSearchEpisodesAndFatigueAreReachableFromUi'
)
for test_name in "${app_tests[@]}"; do
  if [[ "$test_name" == 'GlobalDatabaseInstrumentedTest#repeatedImportsDeleteOrphansButProtectAPendingRollbackCopy' ]]; then
    run_import_cycles "$test_name"
    continue
  fi
  run_app_test "$test_name"
  if [[ "$test_name" == 'SubstancesWidgetHostDeviceTest#blankBoundWidgetIsRehydratedWithoutRecordingAnIntake' ]]; then
    run_app_test 'SubstancesWidgetPersistenceQaDeviceTest#prepareOwnedWidgetBeforeProcessRestart'
    # Only the isolated QA process is stopped; keep its existing widget binding.
    adb -s "$serial" shell am force-stop com.gernalix.personalhub.qa
    run_app_test 'SubstancesWidgetPersistenceQaDeviceTest#existingWidgetRecoversOnNormalForegroundWithoutRecording'
    run_app_test 'SubstancesWidgetPersistenceQaDeviceTest#prepareOwnedWidgetBeforeProcessRestart'
    adb -s "$serial" install -r app/build/outputs/apk/qa/app-qa.apk >/dev/null
    wait_for_broadcast_idle widget_package_replacement
    run_app_test 'SubstancesWidgetPersistenceQaDeviceTest#existingWidgetRecoversAfterSystemBroadcastWithoutRecording'
  fi
  if [[ "$test_name" == 'HistoryAndPatchReviewDeviceTest#scopedAndGlobalRecordsFindOldIntakeAndOpenExactCanonicalRegistration' ]]; then
    # Upgrade a synthetic, populated clone, not the production package. Reinstall
    # triggers MY_PACKAGE_REPLACED while keeping all 719+ recorded fixtures.
    adb -s "$serial" logcat -c
    adb -s "$serial" install -r app/build/outputs/apk/qa/app-qa.apk >/dev/null
    run_app_test 'HistoryUpgradeDeviceTest#upgradeBroadcastNeverWaitsForAnOccupiedDatabase'
    run_app_test 'HistoryUpgradeDeviceTest#restoredCloneRetainsRealisticHistoryAndPagesResponsively'
    if adb -s "$serial" logcat -d -v brief -s ActivityManager:E AndroidRuntime:E \
      | grep -E 'ANR in com[.]gernalix[.]personalhub[.]qa'; then
      echo 'Clone update caused an ANR' >&2
      exit 1
    fi
  fi
done

# Library instrumentation uses the same emulator, never concurrently.
# Keep the connected-test gate's status. Report only names, error types and line numbers.
# Raw diagnostics and assertion values do not belong in public job logs.
run_library_tests() {
  local result=0
  python3 tools/android_connected_test_gate.py -- \
    timeout --signal=TERM --kill-after=2m 22m ./gradlew --no-daemon --console=plain --warning-mode=all --max-workers=1 \
    "$@" -Ppersonalhub.allowCiEmulatorDebug=true || result=$?
  python3 -I - "$result" "$@" <<'PY'
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

def identifier(value):
    return value if re.fullmatch(r"[A-Za-z0-9_.$]{1,200}", value) else "unknown"

status = int(sys.argv[1])
modules = [arg[1:].rsplit(":", 1)[0].replace(":", "/") for arg in sys.argv[2:]
           if arg.startswith(":") and arg.endswith(":connectedDebugAndroidTest")]
if not modules:
    raise SystemExit("Missing connected test task")
for module in modules:
    folder = Path(module, "build/outputs/androidTest-results/connected/debug")
    passed = failed = skipped = 0
    for report in sorted(folder.rglob("TEST-*.xml")):
        root = ET.parse(report).getroot()
        for case in root.iter("testcase"):
            name = identifier(case.get("classname", "")) + "#" + identifier(case.get("name", ""))
            problem = next((child for child in case if child.tag in {"failure", "error"}), None)
            if problem is not None:
                failed += 1
                detail = "\n".join((problem.get("type", ""), problem.get("message", ""), problem.text or ""))
                kind = re.search(r"\b[\w.]+(?:Error|Exception)\b", detail)
                line = re.search(r"\b\w+Test\.kt:\d+\b", detail)
                print("FAILED", name, kind[0] if kind else "failure", line[0] if line else "")
            elif case.find("skipped") is not None:
                skipped += 1
                print("SKIPPED", name)
            else:
                passed += 1
        if any(int(suite.get(key, 0)) for suite in root.iter("testsuite") for key in ("errors", "failures")):
            status = status or 1
    print(f"Connected {module}: {passed} passed, {failed} failed, {skipped} skipped")
    if failed or not passed:
        status = status or 1
raise SystemExit(status)
PY
}

# One class requires the owner's physical Pixel and a separate authorization.
# Its assertions and identity checks remain intact. Emulator rollback is tested
# independently in PlaceGeofenceOverlapDeviceTest.
run_library_tests \
  :feature:luoghi:connectedDebugAndroidTest \
  :feature:multitimetracker:connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.notClass=com.gernalix.luoghi.capsules.geofence.PlaceGeofenceAtomicPixelDeviceTest

# Canonical export/restore and patch safety use an isolated library-test package.
run_library_tests \
  :core:database:connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=com.gernalix.personalhub.core.database.capsules.gitdata.GitDataRestoreDeviceTest

# The foreground Timer test owns an empty QA20 database and exact alarms.
# Build it after all consumers of the default QA outputs, on the same fresh VM.
run_timer_undo() {
  local package=com.gernalix.personalhub.qa20
  local runner=com.gernalix.personalhub.qa20.test/androidx.test.runner.AndroidJUnitRunner
  local installed
  [[ "${GITHUB_ACTIONS:-false}" == true && "$serial" == emulator-* ]] || return 1
  installed=$(adb -s "$serial" shell pm list packages "$package") || return 1
  if [[ -n "$installed" ]]; then
    echo "The isolated Timer fixture requires a fresh QA20 package" >&2
    return 1
  fi
  timeout --signal=TERM --kill-after=1m 15m ./gradlew --no-daemon --console=plain --max-workers=1 \
    :app:assembleQa :app:assembleQaAndroidTest -Ppersonalhub.testBuildType=qa \
    -Ppersonalhub.qaSuffix=.qa20 -Ppersonalhub.cloudQa=true -Ppersonalhub.cloudQaX86=true
  adb -s "$serial" install app/build/outputs/apk/qa/app-qa.apk
  adb -s "$serial" install app/build/outputs/apk/androidTest/qa/app-qa-androidTest.apk
  wait_for_broadcast_idle timer_qa20_installation
  adb -s "$serial" shell appops set "$package" SCHEDULE_EXACT_ALARM allow
  run_app_test 'TimerSessionUndoDeviceTest#foregroundUndoCancelsStartAndRestoresStoppedChainSessionAndOriginalAlarm'
}
run_timer_undo
