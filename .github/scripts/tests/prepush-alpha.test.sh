#!/usr/bin/env bash
#
# Tests for scripts/prepush-alpha.sh's verdict: PASS only when both halves reported and every lane passed with tests
# run; a lane that ran no test is red; a half not run or never reported is INCOMPLETE, never PASS.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
script="$here/../../../scripts/prepush-alpha.sh"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
pass=0
fail=0

check() { # <name> <condition-status>
  if [ "$2" -eq 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; echo "$OUT"; fail=$((fail + 1)); fi
}

run() { # <out dir> <apple> <half>: sets OUT and RC
  RC=0
  OUT=$(LAPTOP_RUNNER="$tmp/mailbox" bash "$script" verdict "$1" "$2" "$3" 0 2>&1) || RC=$?
}

green="$tmp/green"
mkdir -p "$green/linux" "$green/apple"
printf 'cheap\tpass\t60\t\njni\tpass\t900\t\t1200\nandroid\tpass\t1500\t\t300\n' > "$green/linux/summary.tsv"
printf 'mac-jni\tpass\t800\t\t1100\nios-sim\tpass\t1300\t\t400\n' > "$green/apple/summary.tsv"
run "$green" reported both
[ "$RC" -eq 0 ] && grep -q 'VERDICT (test): PASS — linux 3 lanes, 1500 tests; apple 2 lanes, 1500 tests' <<<"$OUT"
check "both halves green with tests run: PASS with per-half counts" $?

zero="$tmp/zero"
cp -R "$green" "$zero"
printf 'mac-jni\tpass\t800\t\t1100\nios-sim\tpass\t10\t\t0\n' > "$zero/apple/summary.tsv"
run "$zero" reported both
[ "$RC" -eq 1 ] && grep -q 'FAIL.*red: apple:ios-sim' <<<"$OUT"
check "a lane that passed with zero tests run is red" $?

red="$tmp/red"
cp -R "$green" "$red"
printf 'cheap\tpass\t60\t\njni\tfail\t900\ta.B.c\t1200\n' > "$red/linux/summary.tsv"
run "$red" reported both
[ "$RC" -eq 1 ] && grep -q 'red: linux:jni' <<<"$OUT" && grep -q 'a.B.c' <<<"$OUT"
check "a failed lane fails the verdict and names its test" $?

# A red lane's bundle: the same failure block as CI's run summary (junit-summary.py + run-summary.py), its id, its
# cause and the command that reruns it alone, with the lane's own Gradle properties.
explained="$tmp/explained"
cp -R "$green" "$explained"
printf 'cheap\tpass\t60\t\nffm\tfail\t900\tcom.ditchoom.socket.EchoTests.echoesLarge\t1200\n' > "$explained/linux/summary.tsv"
mkdir -p "$explained/linux-evidence/ffm/mod-a/build/test-results/jvmTest"
cp "$here/fixtures/junit-summary/jvm-fail.xml" "$explained/linux-evidence/ffm/mod-a/build/test-results/jvmTest/TEST-EchoTests.xml"
echo "$explained/linux-evidence" > "$explained/linux/evidence-path"
run "$explained" reported both
[ "$RC" -eq 1 ] && grep -q 'Run summary' <<<"$OUT" &&
  grep -qF './gradlew :mod-a:jvmTest --tests "com.ditchoom.socket.EchoTests.echoesLarge" -PquicheJvmBackend=ffm' <<<"$OUT" &&
  grep -qF 'linux ffm' <<<"$OUT" && grep -qF 'expected:<5> but was:<4>' <<<"$OUT"
check "a red lane prints CI's failure block: id, cause, rerun line with the lane's properties" $?

[ -s "$explained/summary/linux-ffm/junit-summary.json" ]
check "the red lane's machine-readable record is kept in the evidence" $?

run "$green" reported both
! grep -q 'Run summary' <<<"$OUT"
check "a green verdict prints no failure summary" $?

run "$green" not-run linux
[ "$RC" -eq 3 ] && grep -q 'INCOMPLETE.*apple NOT RUN (--alien-only)' <<<"$OUT"
check "the Linux half alone is INCOMPLETE, never PASS" $?

lost="$tmp/lost"
mkdir -p "$lost/linux"
cp "$green/linux/summary.tsv" "$lost/linux/"
run "$lost" never-reported both
[ "$RC" -eq 3 ] && grep -q 'apple NEVER REPORTED' <<<"$OUT"
check "an Apple half that never reported is INCOMPLETE" $?

nolinux="$tmp/nolinux"
mkdir -p "$nolinux/apple"
cp "$green/apple/summary.tsv" "$nolinux/apple/"
run "$nolinux" reported both
[ "$RC" -eq 3 ] && grep -q 'linux NEVER REPORTED' <<<"$OUT"
check "a Linux half with no summary is INCOMPLETE" $?

echo "prepush-alpha.test.sh: $pass passed, $fail failed"
[ "$fail" -eq 0 ]
