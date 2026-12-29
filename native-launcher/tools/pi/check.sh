#!/bin/sh
# Independent integration check, never use the owner's Pi files or global npm installs.
set -eu
src="$(cd "$(dirname "$0")" && pwd)"
temp="$(mktemp -d "${TMPDIR:-/tmp}/gostex-pi.XXXXXXXX")"
trap 'rm -rf "$temp"' EXIT
export HOME="$temp" npm_config_cache="$temp/cache" npm_config_userconfig=/dev/null
unset NODE_OPTIONS NODE_PATH
mkdir "$temp/.gostex-pi"
cd "$temp/.gostex-pi"
cp "$src/package.json" "$src/package-lock.json" .
npm ci --ignore-scripts --no-audit --no-fund
node "$src/check.mjs"
