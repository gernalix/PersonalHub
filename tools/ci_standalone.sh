#!/usr/bin/env bash
set -euo pipefail
[[ "$GITHUB_ACTIONS" == true && "$RUNNER_ENVIRONMENT" == github-hosted ]]
[[ "$(jq -r '.repository.visibility' "$GITHUB_EVENT_PATH")" == public ]]
dest="$RUNNER_TEMP/IndependentApps"
bash tools/export_standalone.sh "$dest"
bash tools/export_standalone.sh "$RUNNER_TEMP/OneProduct" timer
(
  cd "$RUNNER_TEMP/OneProduct"
  test "$(find apps -name product.properties | wc -l)" -eq 1
  test -s apps/timer/product.properties
)
cd "$dest"
sha256sum --strict --check "$GITHUB_WORKSPACE/.github/ci/gradle-wrapper.sha256"
test "$(find apps -name product.properties | wc -l)" -eq 9
if grep -IRilE 'personal[ _-]?hub|\bPH\b|phbackup|hubcontext|hubmodule|:feature:|:contracts:' .; then
  echo 'Unexpected legacy dependency or branding in project' >&2
  exit 1
fi
bash ci/build.sh
# Exercise the specialized product with the same libraries and no sibling application present.
cd "$GITHUB_WORKSPACE"
one="$RUNNER_TEMP/SingleFinanceApp"
bash tools/export_standalone.sh "$one" soldi
(
  cd "$one"
  test "$(find apps -name product.properties | wc -l)" -eq 1
  test -s apps/soldi/product.properties
  bash ci/build.sh
)
echo "Standalone product and collection independently built from the same commit"
