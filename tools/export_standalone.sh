#!/usr/bin/env bash
# Materialize a clean, portable Gradle project from exactly one committed Git tree.
set -euo pipefail
if (( $# < 1 || $# > 2 )); then
  echo "Usage: bash tools/export_standalone.sh NEW_DIRECTORY [product]" >&2
  exit 2
fi
root=$(git rev-parse --show-toplevel)
sha=$(git rev-parse --verify 'HEAD^{commit}')
dest=$(realpath -m -- "$1")
product=${2:-}
cd "$root"
if [[ -n "$product" ]]; then
  [[ "$product" =~ ^[a-z][a-z0-9_]*$ ]]
  git cat-file -e "$sha:standalone/apps/$product/product.properties"
fi
mkdir -- "$dest"
if [[ -z "$product" ]]; then
  git archive "$sha:standalone" | tar -xf - -C "$dest"
else
  mapfile -t common < <(git ls-tree --name-only "$sha:standalone" | grep -vx apps)
  git archive "$sha:standalone" -- "${common[@]}" | tar -xf - -C "$dest"
  git archive "$sha:standalone" -- "apps/$product" | tar -xf - -C "$dest"
fi
git archive "$sha" -- gradlew gradlew.bat gradle/wrapper | tar -xf - -C "$dest"
git archive --prefix=third_party/kage/ "$sha:core/database/third_party/kage" | tar -xf - -C "$dest"
printf '%s\n' "$sha" > "$dest/source-revision.txt"
printf 'Exported %s from %s\n' "${product:-all products}" "$sha"
