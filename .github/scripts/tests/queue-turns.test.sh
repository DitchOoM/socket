#!/usr/bin/env bash
#
# scripts/QueueTurnCheck.java: its selftest, the real tree is clean, and in a copy of the production sources it fails when the turn is taken out
# of the JVM's accept loop, of `Unclaimed` and of Linux's accepts, and when a source makes a queue that no line speaks of.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../../.." && pwd)"
check="$root/scripts/QueueTurnCheck.java"
fail=0

out="$(java "$check" --selftest 2>&1)" || { echo "FAIL: selftest"; echo "$out"; exit 1; }
out="$(java "$check" "$root" 2>&1)" || { echo "FAIL: the real tree"; echo "$out"; exit 1; }

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
(cd "$root" && git ls-files -z -- '*Main/*.kt' '*Impl/*.kt' '*Shared/*.kt' scripts/queue-turns.txt \
  | while IFS= read -r -d '' f; do [ -f "$f" ] && printf '%s\0' "$f"; done | tar --null -cf - -T -) | tar -xf - -C "$tmp"
out="$(java "$check" "$tmp" 2>&1)" || { echo "FAIL: the copy"; echo "$out"; exit 1; }

for f in tcp/src/commonJvmMain/kotlin/com/ditchoom/tcp/AcceptLoop.kt tcp/src/linuxMain/kotlin/com/ditchoom/tcp/LinuxAccepting.kt \
  io/src/commonMain/kotlin/com/ditchoom/io/Unclaimed.kt; do
  perl -pi -e 's/^\s*if \(inARow\.turnDue\(\)\) inARow\.giveTurn\(\)\n//' "$tmp/$f"
done
mkdir -p "$tmp/http/src/commonMain/kotlin"
echo 'val waiting = Channel<Int>(Channel.UNLIMITED)' >"$tmp/http/src/commonMain/kotlin/Planted.kt"
out="$(java "$check" "$tmp" 2>&1)"; got=$?
[ "$got" = 1 ] || { echo "FAIL: exit $got"; fail=1; }
for said in "SelectorTcpListener.kt: its loop is said to be in" "LinuxAccepting.kt: is listed as giving a turn" "EpollTcpListener.kt: its loop is said to be in" \
  "Unclaimed.kt: is listed as giving a turn" "QuicOwned.kt: its loop is said to be in" "Planted.kt:1: takes from a queue of its own"; do
  grep -qF "$said" <<<"$out" || { echo "FAIL: not caught: $said"; echo "$out"; fail=1; }
done

[ "$fail" = 0 ] && echo "queue-turns: ok"
exit "$fail"
