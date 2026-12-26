#!/usr/bin/env bash
# This script only touches the disposable Android 15 emulators provisioned by GitHub Actions.
set -euo pipefail
[[ "$GITHUB_ACTIONS" == true && "$RUNNER_ENVIRONMENT" == github-hosted ]]
[[ "$(jq -r '.repository.visibility' "$GITHUB_EVENT_PATH")" == public ]]
cd "$(dirname "$0")/.."
mapfile -t devices < <(adb devices | awk '$2 == "device" {print $1}')
[[ "${#devices[@]}" == 1 && "${devices[0]}" =~ ^emulator-[0-9]+$ ]]
export ANDROID_SERIAL="${devices[0]}"
[[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]]
[[ "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" == 35 ]]
run_suite() {
  local package="$1" minimum="$2" second="$3" result
  local -a selector=()
  if [[ -n "${4:-}" ]]; then
    [[ "$4" =~ ^[A-Za-z0-9._]+(,[A-Za-z0-9._]+)*$ ]]
    selector=(-e class "$4")
  fi
  result=$(adb shell am instrument -w "${selector[@]}" -e synthetic true -e second "$second" "$package.test/androidx.test.runner.AndroidJUnitRunner" | tr -d '\r')
  printf '%s\n' "$result"
  [[ "$result" =~ OK\ \(([0-9]+)\ tests?\) && "${BASH_REMATCH[1]}" -ge "$minimum" ]] || return 1
  ! grep -Eq 'FAILURES|INSTRUMENTATION_FAILED|Process crashed|Tests run: 0' <<<"$result"
}
wait_for_settings() {
  local package="$1" product="$2" label visible attempt
  label=$(sed -n 's/^name=//p' "$product/product.properties")
  # Catalog creation can finish while Compose still shows its loading state.
  # Wait for the correct product and the guide in the same accessibility tree.
  visible=false
  for attempt in {1..8}; do
    if adb exec-out uiautomator dump /dev/tty > "$RUNNER_TEMP/current-ui.xml" &&
        grep -Fq "package=\"$package\"" "$RUNNER_TEMP/current-ui.xml" &&
        grep -Fq "text=\"$label\"" "$RUNNER_TEMP/current-ui.xml" &&
        grep -Fq "Data setup guide" "$RUNNER_TEMP/current-ui.xml"; then
      visible=true
      break
    fi
    echo "Waiting for $label settings ($attempt)"
    sleep 0.5
  done
  if [[ "$visible" != true ]]; then
    echo "Settings failed to appear for $package" >&2
    grep -oE 'Opening settings|could not be opened safely|Try again|Data setup guide' "$RUNNER_TEMP/current-ui.xml" || true
    exit 1
  fi
}

review="$RUNNER_TEMP/settings-review"
mkdir -p "$review"
adb install qa/build/outputs/apk/debug/*.apk
adb install qa/build/outputs/apk/androidTest/debug/*.apk
failed=0
run_suite com.gernalix.settings.qa 10 false || failed=1
mapfile -t products < <(find apps -name product.properties -printf '%h\n' | sort)
adb shell mkdir -p /sdcard/Documents/IndependentTest
second=false
suites=0
special=0
expected_special=0
expected_common=${#products[@]}
for i in "${!products[@]}"; do
  if grep -q '^deviceSuite=' "${products[$i]}/product.properties"; then
    ((expected_special+=1))
  fi
done
for product in "${products[@]}"; do
  package="$(sed -n 's/^id=//p' "$product/product.properties").qa"
  [[ "$package" =~ ^[a-z][a-z0-9_.]+\.qa$ ]]
  adb install "$product"/build/outputs/apk/personal/debug/*.apk
  adb shell am start -W -n "$package/com.gernalix.common.settings.SettingsActivity"
  ready=false
  for _ in {1..60}; do
    if adb shell "run-as $package sh -c 'test -s no_backup/local-data/index.json'"; then
      ready=true
      break
    fi
    sleep 0.5
  done
  if [[ "$ready" != true ]]; then
    echo "$package did not initialize its private storage" >&2
    exit 1
  fi
  wait_for_settings "$package" "$product"
  adb exec-out screencap -p > "$review/${product##*/}-01-settings.png"
  adb shell am force-stop "$package"
  echo "$package opened its own profile catalog"
  if [[ -d "$product/build/outputs/apk/androidTest/personal/debug" ]]; then
    adb install "$product"/build/outputs/apk/androidTest/personal/debug/*.apk
    # All products exercise the same SAF destination. Run the common tests before any product fixtures.
    common=com.gernalix.qa.SettingsPreviewTest,com.gernalix.qa.SharedFolderTest
    run_suite "$package" 2 "$second" "$common" || failed=1
    second=true
    ((suites+=1))
    suite=$(sed -n 's/^deviceSuite=//p' "$product/product.properties")
    if [[ -n "$suite" ]]; then
      minimum=$(sed -n 's/^deviceTests=//p' "$product/product.properties")
      [[ "$minimum" =~ ^[1-9][0-9]*$ ]]
      run_suite "$package" "$minimum" false "$suite" || failed=1
      ((special+=1))
    fi
    while IFS= read -r name; do
      [[ "$name" =~ ^[0-9][0-9]-[a-z]+\.png$ ]] || continue
      adb exec-out run-as "$package" cat "cache/review/$name" > "$review/${product##*/}-$name"
    done < <(adb shell run-as "$package" ls cache/review | tr -d '\r')
  fi
done
(( special == expected_special && suites == expected_common ))
echo "Exercised independent automatic exports and restores for $suites packages on a common SAF tree"
(( failed == 0 ))
# A second pass uses logical 320dp, the system dark theme and larger text.
# These overrides apply only on this disposable runner.
adb shell cmd uimode night yes
adb shell wm size 640x1440
adb shell wm density 320
adb shell settings put system font_scale 1.30
for product in "${products[@]}"; do
  package="$(sed -n 's/^id=//p' "$product/product.properties").qa"
  adb shell am force-stop "$package"
  adb shell am start -W -n "$package/com.gernalix.common.settings.SettingsActivity"
  wait_for_settings "$package" "$product"
  adb exec-out screencap -p > "$review/${product##*/}-22-narrow.png"
  adb shell am force-stop "$package"
done
count=$(find "$review" -type f -name '*.png' -size +4k | wc -l)
for product in "${products[@]}"; do
  test -s "$review/${product##*/}-23-verified.png"
done
test -s "$review/${products[0]##*/}-24-tree.png"
(( count >= 3 * ${#products[@]} + 16 ))
echo "$count synthetic Android captures from ${#products[@]} independent packages"
