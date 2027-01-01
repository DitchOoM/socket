#!/usr/bin/env bash
#
# Tests for test-limit-ends.py: a test whose time is within the margin of 5, 10, 20, 30 or 60 s is red unless the known list names it with a
# reason; a time just outside the margin, or between limits, is not; a line added to the list since the base is red, a line with no reason is
# red, a stale line is only listed; --tasks keeps the other platforms' results out; a run with no result is refused (exit 2).
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
script="$here/../test-limit-ends.py"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
pass=0
fail=0

suite() { # <dir> <task> <name=seconds>...
  local dir="$1" task="$2"; shift 2
  mkdir -p "$dir/mod/build/test-results/$task"
  {
    echo '<?xml version="1.0" encoding="UTF-8"?><testsuite name="S">'
    for spec in "$@"; do echo "<testcase classname=\"com.x.S\" name=\"${spec%%=*}[jvm]\" time=\"${spec#*=}\"/>"; done
    echo '</testsuite>'
  } >"$dir/mod/build/test-results/$task/TEST-S.xml"
}
expect() { if grep -qF -- "$3" <<<"$2"; then pass=$((pass + 1)); else fail=$((fail + 1)); printf 'FAIL %s: missing\n    %s\n  in:\n%s\n' "$1" "$3" "$2"; fi; }
refute() { if grep -qF -- "$3" <<<"$2"; then fail=$((fail + 1)); printf 'FAIL %s: unexpected\n    %s\n  in:\n%s\n' "$1" "$3" "$2"; else pass=$((pass + 1)); fi; }
code() { if [ "$2" = "$3" ]; then pass=$((pass + 1)); else fail=$((fail + 1)); printf 'FAIL %s: exit %s, wanted %s\n' "$1" "$2" "$3"; fi; }

suite "$tmp/r" jvmTest "atTen=10.01" "justBefore=9.86" "justAfter=10.16" "atFive=4.9" "atSixty=60.1" "between=15" "quick=0.02" "atThirty=29.9"
suite "$tmp/r" jsNodeTest "onlyOnJs=10.0"
: >"$tmp/none"

out="$(python3 "$script" --root "$tmp/r" --known "$tmp/none")"; rc=$?
code "unknown tests are red" "$rc" 1
for t in atTen justBefore atFive atSixty atThirty onlyOnJs; do expect "red: $t" "$out" "com.x.S.$t took"; done
for t in justAfter between quick; do refute "not red: $t" "$out" "com.x.S.$t took"; done
expect "names the limit" "$out" "within 0.15 s of the 10 s limit"

out="$(python3 "$script" --root "$tmp/r" --tasks '^jvm' --known "$tmp/none")"
refute "--tasks keeps another platform out" "$out" "onlyOnJs"

cat >"$tmp/known" <<'K'
# the tests that end at a limit
com.x.S.atTen | 10 | the limit is what it proves
com.x.S.justBefore | 10 | a server nobody started is waited for
com.x.S.atFive | 5 | real work
com.x.S.atSixty | 60 | real work
com.x.S.atThirty | 30 | real work
com.x.S.gone | 10 | a stale line
K
out="$(python3 "$script" --root "$tmp/r" --tasks '^jvm' --known "$tmp/known")"; rc=$?
code "listed tests pass" "$rc" 0
refute "a stale line is not red" "$out" "RED"
out="$(python3 "$script" --root "$tmp/r" --tasks '^jvm' --known "$tmp/known" --list)"
expect "--list names the stale line" "$out" "known, no longer at its limit here: com.x.S.gone"

cp "$tmp/known" "$tmp/base"; echo "com.x.S.fresh | 10 | added after the base" >>"$tmp/known"
out="$(python3 "$script" --root "$tmp/r" --tasks '^jvm' --known "$tmp/known" --base-file "$tmp/base")"; rc=$?
code "a line added since the base is red" "$rc" 1
expect "names the added line" "$out" "com.x.S.fresh was added to the known list"
sed -i.bak '/fresh/d' "$tmp/known"
python3 "$script" --root "$tmp/r" --tasks '^jvm' --known "$tmp/known" --base-file "$tmp/base" >/dev/null; code "no new line is green" "$?" 0
sed -i.bak '/gone/d' "$tmp/known"
python3 "$script" --root "$tmp/r" --tasks '^jvm' --known "$tmp/known" --base-file "$tmp/base" >/dev/null; code "a removed line is green" "$?" 0

printf 'com.x.S.atTen | 10 |\n' >"$tmp/noreason"
out="$(python3 "$script" --root "$tmp/r" --tasks '^jvm' --known "$tmp/noreason")"
expect "a line with no reason is red" "$out" "com.x.S.atTen is on the known list with no reason"

out="$(python3 "$script" --root "$tmp/r" --known "$tmp/none" --report-only)"; rc=$?
code "--report-only never fails" "$rc" 0
expect "--report-only still names them" "$out" "com.x.S.atTen took"

mkdir -p "$tmp/empty"
python3 "$script" --root "$tmp/empty" --known "$tmp/none" >/dev/null 2>&1; code "no result is refused" "$?" 2

echo "test-limit-ends: $pass passed, $fail failed"
[ "$fail" -eq 0 ]
