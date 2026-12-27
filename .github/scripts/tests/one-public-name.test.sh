#!/usr/bin/env bash
#
# scripts/OnePublicNameCheck.java: its selftest, the real tree is clean, a planted second module for a public name fails naming it, a
# third module on an allowed name fails, and a stale allow-list line fails.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../../.." && pwd)"
check="$root/scripts/OnePublicNameCheck.java"
fail=0

out="$(java "$check" --selftest 2>&1)" || { echo "FAIL: selftest"; echo "$out"; exit 1; }
out="$(java "$check" "$root" 2>&1)" || { echo "FAIL: the real tree"; echo "$out"; exit 1; }

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
mkdir -p "$tmp/scripts"
(cd "$root" && git ls-files -- '*/api/macos/*.klib.api' 'api/macos/*.klib.api' ':!docs' | tar -cf - -T -) | tar -xf - -C "$tmp"
cp "$root/scripts/one-public-name-allowed.txt" "$tmp/scripts/"

dump="$(ls "$tmp"/quic/api/macos/*.klib.api | head -1)"
printf '\nfinal class com.ditchoom.quic/Origin { // x\n}\nfinal class com.ditchoom.quic/PlantedName { // x\n}\n' >> "$dump"
other="$(ls "$tmp"/udp/api/macos/*.klib.api | head -1)"
printf '\nfinal class com.ditchoom.udp/PlantedName { // x\n}\n' >> "$other"
out="$(java "$check" "$tmp" 2>&1)"; got=$?
if [ "$got" != 1 ] || ! grep -qF "PlantedName is a public top-level name in 2 modules" <<<"$out"; then
  echo "FAIL: a planted double was not caught (exit $got)"; echo "$out"; fail=1
fi
if ! grep -qF "Origin is public in" <<<"$out"; then
  echo "FAIL: a third module on an allowed name was not caught"; echo "$out"; fail=1
fi

cp "$root/scripts/one-public-name-allowed.txt" "$tmp/scripts/"
echo "RetiredName quic,udp a double that is gone" >> "$tmp/scripts/one-public-name-allowed.txt"
(cd "$root" && git show "HEAD:quic/api/macos/quic.klib.api") > "$dump"
(cd "$root" && git show "HEAD:udp/api/macos/udp.klib.api") > "$other"
out="$(java "$check" "$tmp" 2>&1)"; got=$?
if [ "$got" != 1 ] || ! grep -qF "RetiredName is no longer public in two modules" <<<"$out"; then
  echo "FAIL: a stale allow-list line was not caught (exit $got)"; echo "$out"; fail=1
fi

[ "$fail" = 0 ] && echo "one-public-name: ok"
exit "$fail"
