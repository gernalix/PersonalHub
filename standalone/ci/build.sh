#!/usr/bin/env bash
# Use only on a public GitHub repository with the standard hosted Ubuntu runner.
set -euo pipefail
[[ "$GITHUB_ACTIONS" == true && "$RUNNER_ENVIRONMENT" == github-hosted ]]
[[ "$(jq -r '.repository.visibility' "$GITHUB_EVENT_PATH")" == public ]]
cd "$(dirname "$0")/.."
mapfile -t products < <(find apps -name product.properties -printf '%h\n' | sort)
(( ${#products[@]} > 0 ))
tasks=()
for product in "${products[@]:0:2}"; do
  tasks+=(":apps:${product##*/}:assemblePersonalDebugAndroidTest")
done
./gradlew --no-daemon --warning-mode=summary --continue --max-workers=2 --console=plain \
  :backup:testDebugUnitTest :storage:testDebugUnitTest :settings-ui:testDebugUnitTest \
  :qa:assembleDebug :qa:assembleDebugAndroidTest assemblePersonalDebug bundlePlayRelease \
  "${tasks[@]}" :storage:lintDebug :backup:lintDebug :settings-ui:lintDebug :personal:lintDebug
python3 ci/check_packages.py
