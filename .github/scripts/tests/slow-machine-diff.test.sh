#!/usr/bin/env bash
#
# Tests for slow-machine-diff.py: a test that passes on the ordinary run and fails on the slow one is listed with both times and the limit the
# failure names; a test red in both runs, or green in both however much slower, is not a speed change; a skipped test is not a verdict;
# an empty run on either side is refused (exit 2) and never read as "no change"; --report-only never fails the lane.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
script="$here/../slow-machine-diff.py"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
pass=0
fail=0

suite() { # <dir> <name=verdict:seconds[:message]>...
  local dir="$1"; shift
  mkdir -p "$dir/mod/build/test-results/jvmTest"
  {
    echo '<?xml version="1.0" encoding="UTF-8"?><testsuite name="S">'
    local spec name rest verdict secs msg
    for spec in "$@"; do
      name="${spec%%=*}"; rest="${spec#*=}"
      verdict="${rest%%:*}"; rest="${rest#*:}"
      secs="${rest%%:*}"; msg=""; [ "$rest" = "$secs" ] || msg="${rest#*:}"
      case "$verdict" in
        PASS) echo "<testcase classname=\"com.x.S\" name=\"$name\" time=\"$secs\"/>" ;;
        FAIL) echo "<testcase classname=\"com.x.S\" name=\"$name\" time=\"$secs\"><failure message=\"$msg\">trace</failure></testcase>" ;;
        SKIP) echo "<testcase classname=\"com.x.S\" name=\"$name\" time=\"$secs\"><skipped/></testcase>" ;;
      esac
    done
    echo '</testsuite>'
  } >"$dir/mod/build/test-results/jvmTest/TEST-S.xml"
}
expect() { if grep -qF -- "$3" <<<"$2"; then pass=$((pass + 1)); else fail=$((fail + 1)); printf 'FAIL %s: missing\n    %s\n  in:\n%s\n' "$1" "$3" "$2"; fi; }
refute() { if grep -qF -- "$3" <<<"$2"; then fail=$((fail + 1)); printf 'FAIL %s: unexpected\n    %s\n' "$1" "$3"; else pass=$((pass + 1)); fi; }

suite "$tmp/o" "handshakes=PASS:9.1" "slowerButGreen=PASS:1" "alwaysRed=FAIL:2:boom" "skipped=PASS:1" "fastRead=PASS:0.4"
suite "$tmp/s" "handshakes=FAIL:10.2:Timed out after 10s waiting for the handshake" "slowerButGreen=PASS:40" "alwaysRed=FAIL:3:boom" "skipped=SKIP:0" "fastRead=FAIL:15:no data within 15 s"

out="$(python3 "$script" --ordinary "$tmp/o" --slow "$tmp/s")"
rc=$?
[ "$rc" -eq 1 ] && pass=$((pass + 1)) || { fail=$((fail + 1)); echo "FAIL exit code with a change: $rc"; }
expect "changed test with both times and the limit" "$out" '| `com.x.S.handshakes` | PASS 9.1 s | FAIL 10.2 s | 10 s |'
expect "second changed test" "$out" '| `com.x.S.fastRead` | PASS 0.4 s | FAIL 15.0 s | 15 s |'
refute "slower but green is not listed" "$out" "slowerButGreen"
refute "red in both is not listed" "$out" "alwaysRed"
refute "a skip is not a verdict" "$out" "skipped"
expect "counts" "$out" "5 tests compared; 1 red in both runs"

python3 "$script" --ordinary "$tmp/o" --slow "$tmp/s" --report-only >/dev/null
[ $? -eq 0 ] && pass=$((pass + 1)) || { fail=$((fail + 1)); echo "FAIL --report-only exits 0"; }

suite "$tmp/same" "handshakes=PASS:30" "slowerButGreen=PASS:60" "alwaysRed=FAIL:3:boom" "skipped=PASS:1" "fastRead=PASS:9"
out="$(python3 "$script" --ordinary "$tmp/o" --slow "$tmp/same")"
[ $? -eq 0 ] && pass=$((pass + 1)) || { fail=$((fail + 1)); echo "FAIL exit code without a change"; }
expect "no change line" "$out" "No verdict changed on the slow machine"

mkdir -p "$tmp/empty"
python3 "$script" --ordinary "$tmp/o" --slow "$tmp/empty" >/dev/null 2>&1
[ $? -eq 2 ] && pass=$((pass + 1)) || { fail=$((fail + 1)); echo "FAIL an empty slow run must exit 2"; }
python3 "$script" --ordinary "$tmp/empty" --slow "$tmp/s" >/dev/null 2>&1
[ $? -eq 2 ] && pass=$((pass + 1)) || { fail=$((fail + 1)); echo "FAIL an empty ordinary run must exit 2"; }

if [ "$fail" -ne 0 ]; then echo "$fail failed, $pass passed"; exit 1; fi
echo "ok: $pass checks"
