#!/usr/bin/env bash
# Tests for .github/scripts/linux-native-coverage.py: every linuxX64Test task the build declares is run by the linux-native-tests job or
# named in linux-native-elsewhere.txt with a reason. The fixture is `./gradlew linuxX64Test -m` on alien; CI repeats that listing live,
# which is what catches a module added after the fixture.
set -uo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
py="$here/../linux-native-coverage.py"
wf="${LINUX_NATIVE_WORKFLOW:-$here/../../workflows/build-linux.yaml}"
else="$here/../../linux-native-elsewhere.txt"
known="$here/fixtures/linux-x64-test-tasks.txt"
tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
pass=0 fail=0
check() { if [ "$2" -eq 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; echo "$OUT"; fail=$((fail + 1)); fi; }
runit() { OUT="$(python3 -I "$py" "$@" 2>&1)"; RC=$?; }

runit "$known" "$wf" "$else"
check "the real workflow runs or lists every known linuxX64Test task" "$([ "$RC" -eq 0 ] && echo 0 || echo 1)"

printf '%s\n' ':newmodule:linuxX64Test SKIPPED' >>"$tmp/known"; cat "$known" >>"$tmp/known"
runit "$tmp/known" "$wf" "$else"
check "a new module nobody runs fails and is named" "$([ "$RC" -ne 0 ] && printf '%s' "$OUT" | grep -q ':newmodule:linuxX64Test exists but no job runs it' && echo 0 || echo 1)"

sed 's/ :address:linuxX64Test//' "$wf" >"$tmp/wf.yaml"
runit "$known" "$tmp/wf.yaml" "$else"
check "a module dropped from the job fails and is named" "$([ "$RC" -ne 0 ] && printf '%s' "$OUT" | grep -q ':address:linuxX64Test exists but' && echo 0 || echo 1)"

printf '%s\n' ':gone:linuxX64Test  # was a module' | cat - "$else" >"$tmp/else"
runit "$known" "$wf" "$tmp/else"
check "an elsewhere entry the build no longer has fails" "$([ "$RC" -ne 0 ] && printf '%s' "$OUT" | grep -q ':gone:linuxX64Test is listed' && echo 0 || echo 1)"

printf '%s\n' ':tcp:linuxX64Test  # also elsewhere' | cat - "$else" >"$tmp/else2"
runit "$known" "$wf" "$tmp/else2"
check "an entry that the job also runs fails" "$([ "$RC" -ne 0 ] && printf '%s' "$OUT" | grep -q 'both run by the job' && echo 0 || echo 1)"

sed 's/  # .*//' "$else" >"$tmp/else3"
runit "$known" "$wf" "$tmp/else3"
check "an entry without a reason fails" "$([ "$RC" -ne 0 ] && printf '%s' "$OUT" | grep -q 'without a reason' && echo 0 || echo 1)"

: >"$tmp/empty"
runit "$tmp/empty" "$wf" "$else"
check "a listing that was not produced on Linux fails instead of passing" "$([ "$RC" -ne 0 ] && printf '%s' "$OUT" | grep -q 'not produced on a Linux host' && echo 0 || echo 1)"

echo "passed=$pass failed=$fail"
[ "$fail" -eq 0 ]
