#!/usr/bin/env bash
# Use only on a public GitHub repository with the standard hosted Ubuntu runner.
set -euo pipefail
[[ "$GITHUB_ACTIONS" == true && "$RUNNER_ENVIRONMENT" == github-hosted ]]
[[ "$(jq -r '.repository.visibility' "$GITHUB_EVENT_PATH")" == public ]]
cd "$(dirname "$0")/.."
mapfile -t products < <(find apps -name product.properties -printf '%h\n' | sort)
(( ${#products[@]} > 0 ))
tasks=()
for i in "${!products[@]}"; do
  product=${products[$i]}
  name="${product##*/}"
  if (( i < 2 )) || [[ -d "$product/src/androidTest" ]]; then
    tasks+=(":apps:$name:assemblePersonalDebugAndroidTest")
  fi
  if [[ -d "$product/src/test" ]]; then
    tasks+=(":apps:$name:testPersonalDebugUnitTest" ":apps:$name:lintPersonalDebug")
  fi
done
./gradlew --no-daemon --continue --max-workers=2 --console=plain \
  :backup:testDebugUnitTest :storage:testDebugUnitTest :settings-ui:testDebugUnitTest \
  :qa:assembleDebug :qa:assembleDebugAndroidTest assemblePersonalDebug bundlePlayRelease \
  "${tasks[@]}" :storage:lintDebug :backup:lintDebug :settings-ui:lintDebug :personal:lintDebug
python3 ci/check_packages.py
