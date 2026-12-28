#!/usr/bin/env bash
#
# The guard turns red on a file that a real merge left with its marks, and stays green for a heading underlined with equals signs, for marks
# inside a line, and for this repository.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
script="$here/../merge-marks-guard.sh"
root="$(cd "$here/../../.." && pwd)"
pass=0
fail=0

check() { # <name> <expected-exit> <actual-exit> <output> <needle>
  if [ "$2" != "$3" ] || ! grep -qF -- "$5" <<<"$4"; then
    echo "FAIL: $1: expected exit $2 and '$5', got exit $3"; echo "$4" | sed 's/^/    /'
    fail=$((fail + 1)); return
  fi
  echo "ok: $1"; pass=$((pass + 1))
}

out="$(bash "$script" "$root" 2>&1)"; rc=$?
check "this repository holds no marks of a merge" 0 "$rc" "$out" "ok:"

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
g() { git -C "$tmp" -c user.name=t -c user.email=t@example.invalid -c commit.gpgsign=false "$@" >/dev/null 2>&1; }
run() { OUT="$(bash "$script" "$tmp" 2>&1)"; RC=$?; }

g init -q -b one
printf 'Title\n=======\n\nA line with <<<<<<< in it.\n' > "$tmp/notes.md"
g add -A; g commit -m base
run
check "an underlined heading and marks inside a line are clean" 0 "$RC" "$OUT" "ok:"

g checkout -b two; printf 'two\n' >> "$tmp/notes.md"; g commit -am two
g checkout one; printf 'one\n' >> "$tmp/notes.md"; g commit -am one
if g merge two; then echo "FAIL: the planted merge had no conflict"; fail=$((fail + 1)); fi
run
check "a merge that stopped is red" 1 "$RC" "$OUT" "notes.md:5:"
g add -A; g commit -m merged
run
check "the same file, committed, is red" 1 "$RC" "$OUT" "FAIL: a merge was committed with its marks"

echo "$pass ok, $fail failed"
[ "$fail" -eq 0 ]
