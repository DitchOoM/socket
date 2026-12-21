#!/usr/bin/env bash
#
# Tests for scripts/prepush.sh's failed-test listing: JUnit XML newer than the lane's start marker,
# gtest-style K/N "[  FAILED  ]" lines, Android connected results, nothing from result files older than
# the marker; and the tests-ran count that makes a zero-test lane fail.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
script="$here/../../../scripts/prepush.sh"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
pass=0
fail=0

check() { # <name> <condition-status>
  if [ "$2" -eq 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; echo "$OUT"; fail=$((fail + 1)); fi
}

results="$tmp/wt/mod/build/test-results/jvmTest"
mkdir -p "$results"
cat > "$results/TEST-old.xml" <<'XML'
<testsuite name="a.Old" tests="1" failures="1"><testcase classname="a.Old" name="stale"><failure message="x"/></testcase></testsuite>
XML
touch -t 202001010000 "$results/TEST-old.xml"
touch -t 202101010000 "$tmp/marker"
cat > "$results/TEST-new.xml" <<'XML'
<testsuite name="a.New" tests="3" failures="1" errors="1">
  <testcase classname="a.New" name="passes"/>
  <testcase classname="a.New" name="fails"><failure message="boom">trace</failure></testcase>
  <testcase classname="a.New" name="errs"><error message="npe"/></testcase>
</testsuite>
XML
printf '%s\n' '[ RUN      ] b.Kn.ok' '[       OK ] b.Kn.ok (1 ms)' '[  FAILED  ] b.Kn.broken (12 ms)' '[  FAILED  ] 1 tests, listed below:' > "$tmp/lane.log"

OUT=$(bash "$script" failed-tests "$tmp/wt" "$tmp/marker" "$tmp/lane.log")
[ "$OUT" = "$(printf '%s\n' a.New.errs a.New.fails b.Kn.broken)" ]; check "failures and errors from new XML and the kexe log, sorted" $?

OUT=$(bash "$script" tests-ran "$tmp/wt" "$tmp/marker" "$tmp/lane.log")
[ "$OUT" = 5 ]; check "tests ran = new testcases plus kexe per-test results, not the kexe summary line" $?

many="$tmp/many/m/build/test-results/jvmTest"
mkdir -p "$many"
for i in $(seq 1 401); do echo "<testsuite><testcase classname=\"m.T$i\" name=\"t\"/></testsuite>" > "$many/TEST-m.T$i.xml"; done
OUT=$(bash "$script" tests-ran "$tmp/many" "$tmp/marker")
[ "$OUT" = 401 ]; check "tests ran sums every batch of a result list too long for one python call" $?

android="$tmp/wt/app/build/outputs/androidTest-results/connected/debug"
mkdir -p "$android"
echo '<testsuites tests="0" failures="0" errors="0" skipped="0" time="0.000" />' > "$android/TEST-avd.xml"
OUT=$(bash "$script" tests-ran "$tmp/wt/app" "$tmp/marker")
[ "$OUT" = 0 ]; check "an Android result that reached no device counts zero tests" $?
cat > "$android/TEST-avd.xml" <<'XML'
<testsuites><testsuite name="c.Dev" tests="1"><testcase classname="c.Dev" name="bad"><failure message="x"/></testcase></testsuite></testsuites>
XML
OUT=$(bash "$script" failed-tests "$tmp/wt/app" "$tmp/marker")
[ "$OUT" = c.Dev.bad ]; check "Android connected-test failures are listed" $?

OUT=$(bash "$script" failed-tests "$tmp/wt" "$tmp/marker")
! grep -q stale <<<"$OUT"; check "a result file older than the lane's start is not this run's" $?

: > "$results/TEST-new.xml"
OUT=$(bash "$script" failed-tests "$tmp/wt" "$tmp/marker")
grep -q 'unparseable result XML' <<<"$OUT"; check "a truncated result file is reported, not skipped" $?

OUT=$(bash "$script" lane-plan jdk17)
grep -q "PREPUSH_SUBSET_ONLY='[^']" <<<"$OUT" && ! grep -q PREPUSH_SUBSET_SKIPPED <<<"$OUT" \
  && grep -q -- '-PjvmTestLauncher=17 ' <<<"$OUT" && ! grep -q quicheJvmBackend <<<"$OUT" \
  && grep -q -- '-x :quic-quiche:coreAllocationTest -x :quic-quiche:jvmAllocationC1Test -x :quic-quiche:timingSensitiveTest -x :quic-quiche:jvmSimTest -x :quic-quiche:jvmDiagTest' <<<"$OUT"
check "jdk17 runs its named classes on a JDK 17 JNI worker, without jvmTest's finalizer suites" $?

OUT=$(bash "$script" lane-plan jdk17 | sed -n "s/.*PREPUSH_SUBSET_ONLY='\([^']*\)'.*/\1/p" | tr ',' '\n')
missing=""
while IFS= read -r p; do
  f="${p##*.}.kt"; dir="${p#\*.}"; dir="${dir%.*}"
  hit=$(find "$here/../../../quic-quiche/src" -name "$f" | grep -c -- "${dir//.//}" || true)
  [ "$hit" -gt 0 ] || missing+="$p "
done <<<"$OUT"
OUT="no source for: $missing"; [ -z "$missing" ]; check "every jdk17 class pattern names a test class in this tree" $?

for leg in ffm jdk25-ffm jni; do
  ! bash "$script" lane-plan "$leg" | grep -q PREPUSH_SUBSET_ONLY || narrowed+="$leg "
done; OUT="narrowed: ${narrowed:-}"; [ -z "${narrowed:-}" ]; check "only jdk17 narrows to named classes" $?

c1="$tmp/c1/xml"; mkdir -p "$c1"
cat > "$c1/TEST-h.xml" <<'XML'
<testsuite name="h.DatagramAllocationTest" tests="3"><testcase classname="com.x.http3.DatagramAllocationTest" name="aReceiveAllocatesNothing"><failure message="48 B"/></testcase><testcase classname="com.x.http3.DatagramAllocationTest" name="aSendAllocatesNothing"/><testcase classname="com.x.http3.DatagramAllocationTest" name="skippedOne"><skipped/></testcase></testsuite>
XML
OUT=$(bash "$script" c1-alloc-counts "$c1")
[ "$OUT" = "2 ran, 1 failed: DatagramAllocationTest.aReceiveAllocatesNothing" ]; check "the C1 line counts the gates that ran and names the red ones" $?
OUT=$(bash "$script" c1-alloc-counts "$tmp/c1/none")
[ "$OUT" = "no test ran (see the checks log)" ]; check "a C1 run that recorded nothing says so" $?

bash "$script" --lanes nope HEAD >/dev/null 2>&1; [ $? -eq 2 ]; check "an unknown lane is a usage error" $?
OUT=$(bash "$script" --mac-only --lanes jni HEAD 2>&1); [ $? -eq 2 ] && grep -q "Mac's lanes only" <<<"$OUT"
check "--mac-only refuses a Linux lane" $?

echo "$pass passed, $fail failed"
[ "$fail" -eq 0 ]
