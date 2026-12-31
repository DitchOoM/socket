#!/usr/bin/env bash
#
# scripts/OwnWorkCheck.java: its selftest, the real tree is clean, and in a copy of the production source sets it fails when the HTTP/2
# server's accept loop goes back to Dispatchers.Default and when a WebTransport session's scope loses its dispatcher.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../../.." && pwd)"
check="$root/scripts/OwnWorkCheck.java"
fail=0

out="$(java "$check" --selftest 2>&1)" || { echo "FAIL: selftest"; echo "$out"; exit 1; }
out="$(java "$check" "$root" 2>&1)" || { echo "FAIL: the real tree"; echo "$out"; exit 1; }

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
(cd "$root" && git ls-files -z -- '*Main/*.kt' '*Impl/*.kt' '*Shared/*.kt' scripts/own-work-allowed.txt \
  | while IFS= read -r -d '' f; do [ -f "$f" ] && printf '%s\0' "$f"; done | tar --null -cf - -T -) | tar -xf - -C "$tmp"
out="$(java "$check" "$tmp" 2>&1)" || { echo "FAIL: the copy"; echo "$out"; exit 1; }

perl -pi -e 's/SupervisorJob\(\) \+ config\.endWork/SupervisorJob() + Dispatchers.Default/' "$tmp/http/src/commonMain/kotlin/com/ditchoom/http/h2/server/Http2Serve.kt"
perl -pi -e 's/SupervisorJob\(\) \+ ownWork/SupervisorJob()/' "$tmp/webtransport/src/commonMain/kotlin/com/ditchoom/webtransport/ConnectWebTransport.kt"
out="$(java "$check" "$tmp" 2>&1)"; got=$?
if [ "$got" != 1 ] || ! grep -qE "Http2Serve.kt:[0-9]+: names Dispatchers.Default" <<<"$out"; then
  echo "FAIL: an accept loop on Dispatchers.Default was not caught (exit $got)"; echo "$out"; fail=1
fi
if ! grep -qE "ConnectWebTransport.kt:[0-9]+: makes a CoroutineScope with no dispatcher" <<<"$out"; then
  echo "FAIL: a scope without a dispatcher was not caught"; echo "$out"; fail=1
fi

[ "$fail" = 0 ] && echo "own-work: ok"
exit "$fail"
