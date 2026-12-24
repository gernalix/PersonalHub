#!/usr/bin/env bash
# Build the previous public release and this candidate with one ephemeral QA certificate.
set -euo pipefail

previous_release() {
  local current previous
  local -a releases
  # The release is the commit that introduced its NV, not the last development
  # commit before the next bump. Follow only the history of the candidate.
  mapfile -t releases < <(git log --first-parent --max-count=2 --format=%H HEAD -- NV.txt)
  if (( ${#releases[@]} != 2 )); then
    echo "Missing public widget upgrade baseline (full NV history required)" >&2
    return 1
  fi
  current=$(git show "${releases[0]}:NV.txt")
  previous=$(git show "${releases[1]}:NV.txt")
  [[ "$current" =~ ^[1-9][0-9]*$ && "$previous" =~ ^[1-9][0-9]*$ &&
     "$current" == "$(<NV.txt)" && "$current" -eq $((previous + 1)) ]] || {
    echo "Widget compatibility requires consecutive release numbers" >&2
    return 1
  }
  printf '%s\n' "${releases[1]}"
}

build_qa() {
  local apk=app/build/outputs/apk analyzer="$ANDROID_HOME/cmdline-tools/latest/bin/apkanalyzer"
  ./gradlew --no-daemon --console=plain --max-workers=2 :app:assembleQa :app:assembleQaAndroidTest \
    -Ppersonalhub.testBuildType=qa -Ppersonalhub.cloudQa=true -Ppersonalhub.cloudQaX86=true
  [[ "$("$analyzer" manifest application-id "$apk/qa/app-qa.apk")" == com.gernalix.personalhub.qa ]]
  [[ "$("$analyzer" manifest version-code "$apk/qa/app-qa.apk")" == "$(<NV.txt)" ]]
  [[ "$("$analyzer" manifest application-id "$apk/androidTest/qa/app-qa-androidTest.apk")" == com.gernalix.personalhub.qa.test ]]
}

[[ "$GITHUB_ACTIONS" == true && "$RUNNER_ENVIRONMENT" == github-hosted ]]
baseline=$(previous_release)
old="$RUNNER_TEMP/widget-previous"
git worktree add --detach "$old" "$baseline"
# NV 120 and 121 predate this test. Only supply the instrumentation source.
# Newer releases carry their own seed so a change to the candidate cannot mask
# a change to the old configuration format.
test_path=app/src/androidTest/java/com/gernalix/personalhub/WidgetUpgradeDeviceTest.kt
if [[ ! -f "$old/$test_path" && "$(<"$old/NV.txt")" -le 121 ]]; then
  cp "$test_path" "$old/$test_path"
fi
test -s "$old/$test_path"
printf 'Widget upgrade: NV %s (%s) -> NV %s (%s)\n' \
  "$(<"$old/NV.txt")" "$baseline" "$(<NV.txt)" "$GITHUB_SHA" | tee -a "$GITHUB_STEP_SUMMARY"
(
  cd "$old"
  # The first public snapshot has the same wrapper but predates the checksum list.
  sums=.github/ci/gradle-wrapper.sha256
  if [[ ! -f "$sums" ]]; then sums="$GITHUB_WORKSPACE/$sums"; fi
  sha256sum --strict --check "$sums"
  build_qa
)
build_qa
