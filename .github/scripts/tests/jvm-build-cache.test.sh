#!/usr/bin/env bash
#
# Tests for jvm-build-cache.sh: only entries stored after the marker are staged (never lock/GC files), and an install
# never replaces an entry the job already holds.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
script="$here/../jvm-build-cache.sh"
pass=0
fail=0
ok() { echo "ok: $1"; pass=$((pass + 1)); }
bad() { echo "FAIL: $1"; fail=$((fail + 1)); }

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
export GRADLE_BUILD_CACHE_DIR="$tmp/bc"
mkdir -p "$tmp/bc"
echo old >"$tmp/bc/aaaa"
touch -t 202001010000 "$tmp/bc/aaaa"
touch "$tmp/marker"
sleep 1
echo new >"$tmp/bc/bbbb"
echo lock >"$tmp/bc/bbbb.lock"
echo gc >"$tmp/bc/gc.properties"

out="$(bash "$script" stage "$tmp/marker" "$tmp/stage" 2>&1)"; rc=$?
[ "$rc" = 0 ] && [ -f "$tmp/stage/bbbb" ] && ok "a stored entry is staged" || bad "a stored entry is staged: $out"
[ ! -e "$tmp/stage/aaaa" ] && ok "an entry from before the marker is not staged" || bad "older entry staged"
[ ! -e "$tmp/stage/bbbb.lock" ] && [ ! -e "$tmp/stage/gc.properties" ] && ok "lock and GC files are not staged" || bad "lock/gc staged"

rm -rf "$tmp/bc2"
export GRADLE_BUILD_CACHE_DIR="$tmp/bc2"
mkdir -p "$tmp/bc2"
echo mine >"$tmp/bc2/bbbb"
out="$(bash "$script" install "$tmp/stage" 2>&1)"; rc=$?
[ "$rc" = 0 ] && [ "$(cat "$tmp/bc2/bbbb")" = mine ] && ok "install never replaces an existing entry" || bad "install replaced: $out"
echo cccc >"$tmp/stage/cccc"
bash "$script" install "$tmp/stage" >/dev/null 2>&1
[ -f "$tmp/bc2/cccc" ] && ok "install adds a missing entry" || bad "install missed cccc"

export GRADLE_BUILD_CACHE_DIR="$tmp/bc3"
mkdir -p "$tmp/bc3"
touch "$tmp/marker3"
out="$(bash "$script" stage "$tmp/marker3" "$tmp/stage3" 2>&1)"; rc=$?
[ "$rc" != 0 ] && grep -q "stored no entries" <<<"$out" && ok "an empty stage fails loudly" || bad "empty stage passed: $out"
bash "$script" install "$tmp/nope" >/dev/null 2>&1 && bad "install of a missing dir passed" || ok "install of a missing dir fails"

echo "$pass passed, $fail failed"
[ "$fail" = 0 ]
