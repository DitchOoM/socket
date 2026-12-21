#!/usr/bin/env bash
#
# The REAL-BYTES guard turns red on a planted recording of real bytes (tracked, or new and not yet added, binary body and all),
# and stays green for a scrubbed one, a facts file, a document that only quotes the label, and a file in an ignored folder.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
script="$here/../real-bytes-guard.sh"
root="$(cd "$here/../../.." && pwd)"
pass=0
fail=0

check() { # <name> <expected-exit> <actual-exit> <output> <needle>
  local name="$1" want="$2" got="$3" out="$4" needle="$5"
  if [ "$want" != "$got" ] || ! grep -qF -- "$needle" <<<"$out"; then
    echo "FAIL: $name — expected exit $want and '$needle', got exit $got"; echo "$out" | sed 's/^/    /'
    fail=$((fail + 1)); return
  fi
  echo "ok: $name"; pass=$((pass + 1))
}

out="$(bash "$script" "$root" 2>&1)"; rc=$?
check "this repository holds no recording of real bytes" 0 "$rc" "$out" "ok:"

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
git -C "$tmp" init -q
printf 'build/\n' > "$tmp/.gitignore"
mkdir -p "$tmp/src/test/recordings" "$tmp/build"

run() { OUT="$(bash "$script" "$tmp" 2>&1)"; RC=$?; }

run
check "an empty repository is clean" 0 "$RC" "$OUT" "ok:"

# A file the way the writer makes it: a text first line, then a binary body.
printf 'socket-recording v5 REAL-BYTES do not share\nbegan unknown\n---\n\000\001\377\376END\n' > "$tmp/src/test/recordings/orders.rec"
run
check "a new recording of real bytes (not yet added) turns it red" 1 "$RC" "$OUT" "src/test/recordings/orders.rec: a recording of real bytes"
git -C "$tmp" add -A
run
check "the same file, tracked, is red" 1 "$RC" "$OUT" "FAIL: 1 recording(s)"

git -C "$tmp" rm -qf src/test/recordings/orders.rec
printf 'socket-recording v3 REAL-BYTES do not share\nmachine echo/1\n' > "$tmp/old.rec"
run
check "an older version of the file is red too" 1 "$RC" "$OUT" "old.rec"
rm "$tmp/old.rec"

printf 'socket-recording v5 SCRUBBED check before sharing\nbegan unknown\n---\n' > "$tmp/scrubbed.rec"
printf 'socket-recording v5 FACTS\nend 0\n' > "$tmp/facts.rec"
printf 'socket-recording v5 SYNTHETIC test tools only, no user data\nbegan unknown\n---\n' > "$tmp/synthetic.rec"
printf '# Recordings\n\nThe first line of a file of real bytes reads:\n\nsocket-recording v5 REAL-BYTES do not share\n' > "$tmp/doc.md"
printf 'socket-recording v5 REAL-BYTES do not share\n' > "$tmp/build/ignored.rec"
run
check "scrubbed, synthetic, facts, a quoting document and an ignored folder are clean" 0 "$RC" "$OUT" "ok:"

printf 'x\nsocket-recording v5 REAL-BYTES do not share\n' > "$tmp/second-line.rec"
run
check "the label on a later line is not a recording" 0 "$RC" "$OUT" "ok:"

OUT="$(bash "$script" "$(mktemp -d)" 2>&1)"; RC=$?
check "a folder that is no git work tree is refused" 2 "$RC" "$OUT" "not a git work tree"

echo "$pass passed, $fail failed"
[ "$fail" -eq 0 ]
