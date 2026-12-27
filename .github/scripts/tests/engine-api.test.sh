#!/usr/bin/env bash
#
# scripts/EngineApiCheck.java: its selftest, the real tree is clean, and in a copy of the production source sets it fails, naming both sides,
# when a type that an @EngineApi interface shows goes back under an internal marker, and when a function that shows one is planted.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../../.." && pwd)"
check="$root/scripts/EngineApiCheck.java"
fail=0

out="$(java "$check" --selftest 2>&1)" || { echo "FAIL: selftest"; echo "$out"; exit 1; }
out="$(java "$check" "$root" 2>&1)" || { echo "FAIL: the real tree"; echo "$out"; exit 1; }

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
(cd "$root" && git ls-files -z -- 'src/*.kt' 'sans-io/src/*.kt' 'io/src/*.kt' 'udp/src/*.kt' \
  | while IFS= read -r -d '' f; do [ -f "$f" ] && printf '%s\0' "$f"; done | tar --null -cf - -T -) | tar -xf - -C "$tmp"
out="$(java "$check" "$tmp" 2>&1)" || { echo "FAIL: the copy"; echo "$out"; exit 1; }

perl -0pi -e 's/\@EngineApi\n(sealed interface LinkWaits)/\@InternalLinkLoopApi\n$1/' "$tmp/io/src/commonMain/kotlin/com/ditchoom/io/datagram/DatagramLink.kt"
printf '\n@EngineApi\nfun plantedSeat(link: DatagramLink): Seated = Seated.Yes\n' >> "$tmp/io/src/commonMain/kotlin/com/ditchoom/io/datagram/Via.kt"
out="$(java "$check" "$tmp" 2>&1)"; got=$?
if [ "$got" != 1 ] || ! grep -qF "property waits is under @EngineApi and shows com.ditchoom.io.datagram.LinkWaits" <<<"$out"; then
  echo "FAIL: a type that went back under an internal marker was not caught (exit $got)"; echo "$out"; fail=1
fi
if ! grep -qF "fun plantedSeat is under @EngineApi and shows com.ditchoom.io.datagram.Seated" <<<"$out"; then
  echo "FAIL: a planted function was not caught"; echo "$out"; fail=1
fi

[ "$fail" = 0 ] && echo "engine-api: ok"
exit "$fail"
