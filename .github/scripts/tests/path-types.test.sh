#!/usr/bin/env bash
#
# scripts/PathTypesCheck.java: its selftest, the real tree is clean, a planted `path: String` in a published module fails and in a module
# that is never published does not, and a line of the allow-list that excuses nothing fails.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../../.." && pwd)"
check="$root/scripts/PathTypesCheck.java"
fail=0

out="$(java "$check" --selftest 2>&1)" || { echo "FAIL: selftest"; echo "$out"; exit 1; }
out="$(java "$check" "$root" 2>&1)" || { echo "FAIL: the real tree"; echo "$out"; exit 1; }

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
(cd "$root" && git ls-files -z -- '*Main/*.kt' '*/main/*.kt' '*Impl/*.kt' '*gradle.properties' socket-bom/published-artifacts.txt scripts/path-types-allowed.txt \
  | while IFS= read -r -d '' f; do [ -f "$f" ] && printf '%s\0' "$f"; done | tar --null -cf - -T -) | tar -xf - -C "$tmp"

printf '\nclass PlantedFile(val directory: String)\n' >> "$tmp/quic/src/commonMain/kotlin/com/ditchoom/quic/trace/QlogDirectory.kt"
mkdir -p "$tmp/quic-quiche-sim/src/jvmMain/kotlin"
printf 'class PlantedInTheSimulation(val path: String)\n' > "$tmp/quic-quiche-sim/src/jvmMain/kotlin/Planted.kt"
echo '*|RetiredName.path|a name that is gone' >> "$tmp/scripts/path-types-allowed.txt"
out="$(java "$check" "$tmp" 2>&1)"; got=$?
if [ "$got" != 1 ] || ! grep -qF "property PlantedFile.directory is a String" <<<"$out"; then
  echo "FAIL: a planted path was not caught (exit $got)"; echo "$out"; fail=1
fi
if ! grep -qF "excuses nothing any more: *|RetiredName.path" <<<"$out"; then
  echo "FAIL: a stale allow-list line was not caught"; echo "$out"; fail=1
fi
if [ "$(grep -c 'is a String' <<<"$out")" != 1 ]; then
  echo "FAIL: something that is not published was reported"; echo "$out"; fail=1
fi

[ "$fail" = 0 ] && echo "path-types: ok"
exit "$fail"
