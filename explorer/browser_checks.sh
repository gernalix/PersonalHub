#!/usr/bin/bash
set -euo pipefail

repo="$(cd -- "${BASH_SOURCE[0]%/*}/.." && pwd -P)"
runtime="$HOME/.local/share/web-auth-broker"
packages="$runtime/packages"
lock="$runtime/.dependency-update.lock"

case "${1:-}" in
    fixtures) command=(-m unittest discover -s "$repo/explorer/tests") ;;
    verify) command=(-m explorer.verify_browser) ;;
    *) printf 'Usage: %s {fixtures|verify} [args]\n' "$0" >&2; exit 2 ;;
esac
shift

if [[ ! -r "$packages/playwright/sync_api/__init__.py" || ! -f "$lock" || -L "$lock" ]]; then
    printf 'Il runtime Playwright di Web Auth Broker non è disponibile.\n' >&2
    exit 1
fi

exec /usr/bin/flock --shared --nonblock --conflict-exit-code 75 --no-fork "$lock" \
    /usr/bin/env "PYTHONPATH=$packages:$repo" /usr/bin/python3 -s -P -B "${command[@]}" "$@"
