#!/usr/bin/env bash
# Build all APKs in an upgrade path with one ephemeral QA certificate.
set -euo pipefail

widget_releases() {
  local current previous oldest through
  local -a releases
  # The release is the commit that introduced its NV, not the last development
  # commit before the next bump. Follow only the history of the candidate.
  mapfile -t releases < <(git log --first-parent --format=%H HEAD -- NV.txt)
  if (( ${#releases[@]} < 2 )); then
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
  case "$1" in
    widget-upgrade) printf '%s\n' "${releases[1]}" ;;
    widget-retained)
      oldest=${releases[-1]}
      through=${releases[1]}
      # With only two public releases, exercise the published app before the
      # candidate of the same NV. Later releases always go via the previous NV.
      if [[ "$oldest" == "$through" ]]; then through=${releases[0]}; fi
      printf '%s %s\n' "$oldest" "$through"
      ;;
    *) echo "Unknown widget upgrade path" >&2; return 1 ;;
  esac
}

supply_early_fixture() {
  local baseline=$1 old=$2 path=$3 release seed=HEAD
  # Only snapshots predating the test can borrow its first released version.
  # Never overwrite released configuration code with the candidate's picker.
  [[ ! -e "$old/$path" ]] || return 0
  while read -r release; do
    if git cat-file -e "$release:$path" 2>/dev/null; then seed=$release; break; fi
  done < <(git log --first-parent --reverse --format=%H HEAD -- NV.txt)
  git merge-base --is-ancestor "$baseline" "$seed" || {
    echo "Missing widget fixture in a release that should already contain it" >&2
    return 1
  }
  git show "$seed:$path" > "$old/$path"
}

build_qa() {
  local apk=app/build/outputs/apk analyzer="$ANDROID_HOME/cmdline-tools/latest/bin/apkanalyzer"
  local -a tasks=(:app:assembleQa)
  if [[ "$1" == test ]]; then tasks+=(:app:assembleQaAndroidTest); fi
  ./gradlew --no-daemon --console=plain --max-workers=2 "${tasks[@]}" \
    -Ppersonalhub.testBuildType=qa -Ppersonalhub.cloudQa=true -Ppersonalhub.cloudQaX86=true
  [[ "$("$analyzer" manifest application-id "$apk/qa/app-qa.apk")" == com.gernalix.personalhub.qa ]]
  [[ "$("$analyzer" manifest version-code "$apk/qa/app-qa.apk")" == "$(<NV.txt)" ]]
  if [[ "$1" == test ]]; then
    [[ "$("$analyzer" manifest application-id "$apk/androidTest/qa/app-qa-androidTest.apk")" == com.gernalix.personalhub.qa.test ]]
  fi
}

build_historical() (
  local sums=.github/ci/gradle-wrapper.sha256 original
  cd "$1"
  if [[ -f "$sums" ]]; then
    sha256sum --strict --check "$sums"
  else
    # The first snapshot predates the checksum list. Later wrapper updates
    # must not silently change which wrapper is trusted for that snapshot.
    original=$(git -C "$GITHUB_WORKSPACE" log --first-parent --reverse --format=%H -- "$sums" | sed -n '1p')
    git -C "$GITHUB_WORKSPACE" show "$original:$sums" | sha256sum --strict --check -
  fi
  build_qa "$2"
)

[[ "$GITHUB_ACTIONS" == true && "$RUNNER_ENVIRONMENT" == github-hosted ]]
[[ "$(git rev-parse --is-shallow-repository)" == false ]]
plan=$(widget_releases "$WIDGET_ROUTE")
read -r baseline through <<< "$plan"
old="$RUNNER_TEMP/widget-previous"
git worktree add --detach "$old" "$baseline"
test_path=app/src/androidTest/java/com/gernalix/personalhub/WidgetUpgradeDeviceTest.kt
test -s "$test_path"
supply_early_fixture "$baseline" "$old" "$test_path"
test -s "$old/$test_path"
path="NV $(<"$old/NV.txt") ($baseline)"
if [[ -n "$through" ]]; then
  middle="$RUNNER_TEMP/widget-through"
  git worktree add --detach "$middle" "$through"
  path+=" -> NV $(<"$middle/NV.txt") ($through)"
fi
printf 'Widget upgrade: %s -> NV %s (%s)\n' "$path" "$(<NV.txt)" "$GITHUB_SHA" | tee -a "$GITHUB_STEP_SUMMARY"
build_historical "$old" test
if [[ -n "$through" ]]; then build_historical "$middle" app; fi
build_qa test
