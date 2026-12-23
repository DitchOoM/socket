#!/usr/bin/env bash
#
# Tests for scripts/android-device-verdict.py and .sh: when the adb link breaks, the emulator lane is green only if the
# device's own log accounts for every test. The fixture is a real run (API 36): 18 tests on the device, 0 failed, 15 heard.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../../.." && pwd)"
fixture="$here/fixtures/device-verdict"
pass=0
fail=0
ok() { echo "ok: $1"; pass=$((pass + 1)); }
bad() { echo "FAIL: $1"; shift; for l in "$@"; do printf '    %s\n' "$l"; done; fail=$((fail + 1)); }
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

fresh() { rm -rf "$tmp/c"; cp -R "$fixture" "$tmp/c"; }
ask() {
  python3 -I "$root/scripts/android-device-verdict.py" --results "$tmp/c/results" --logcat "$tmp/c/logcat.txt" \
    --journal "$tmp/c/adb-journal.txt" --evidence "$tmp/c/evidence.txt" 2>"$tmp/why"
}
edit() { sed -E -i.bak "$2" "$tmp/c/$1"; if cmp -s "$tmp/c/$1" "$tmp/c/$1.bak"; then bad "the case changed nothing: $2"; fi; rm -f "$tmp/c/$1.bak"; }

fresh
want='aFailingTestCarriesTheTimelineAsASuppressedExceptionAndKeepsItsOwnType(com.ditchoom.testsuite.quic.TraceRingTests)
aPassingTestAndATestWithNoConnectionsCarryNothing(com.ditchoom.testsuite.quic.TraceRingTests)
anEnabledRingMintsOneRingPerConnectionAndKeepsTheTestsOwnCapture(com.ditchoom.testsuite.quic.TraceRingTests)'
if out=$(ask) && [ "$out" = "$want" ]; then ok "the device finished every test: green, and the three unheard ones are named"; else bad "the real case was refused or misnamed" "$out" "$(cat "$tmp/why")"; fi
if grep -q 'run finished: 18 tests' "$tmp/c/evidence.txt"; then ok "the device's lines are kept"; else bad "no evidence kept"; fi

# A line the log holds twice (its reader resumed from its last line) is one line of the device's.
fresh; grep 'run started: 18' "$tmp/c/logcat.txt" >>"$tmp/c/logcat.txt.add"; cat "$tmp/c/logcat.txt.add" >>"$tmp/c/logcat.txt"
if ask >/dev/null; then ok "the same line twice is one line"; else bad "a resumed log was refused" "$(cat "$tmp/why")"; fi

red() { # red <what> <text of the reason>
  if ask >"$tmp/out"; then bad "green although $1" "$(cat "$tmp/out")"
  elif grep -qF -- "$2" "$tmp/why"; then ok "red: $1"
  else bad "red for another reason: $1" "$(cat "$tmp/why")"; fi
}
fresh; edit logcat.txt '/run finished: 18/d'; red "the device never said it finished" "0 times that the run finished"
fresh; edit logcat.txt 's/run finished: 18 tests/run finished: 17 tests/'; red "fewer tests finished than announced" "announced 18 tests and finished 17"
fresh; edit logcat.txt 's/run finished: 18 tests, 0 failed/run finished: 18 tests, 1 failed/'; red "a test failed on the device" "counted 1 failed"
fresh; edit logcat.txt 's/I TestRunner: finished: (anEnabledRing)/E TestRunner: failed: \1/'; red "the log names a failed test" "named a failure"
fresh; edit logcat.txt '/finished: anEnabledRing/d'; red "a test's end is missing" "started and not finished"
fresh; edit logcat.txt '/(started|finished): anEnabledRing/d'; red "a test is missing from the log" "names 17 started tests of 18"
fresh; edit logcat.txt '/run started: 18/d'; red "the start is missing" "0 times that a run started"
fresh; echo '12-23 03:29:29.716  6138  6150 I TestRunner: run started: 18 tests' >>"$tmp/c/logcat.txt"; red "the run started twice in one process" "2 times that a run started"
fresh; sed -E 's/6138( +6150|:)/7000\1/; s/03:29:2/03:29:3/' "$fixture/logcat.txt" | grep -E '7000' >>"$tmp/c/logcat.txt"; red "a second process ran the tests" "2 processes on the device"
fresh; printf '%s\n' '12-23 03:29:31.000   630   661 I ActivityManager: Start proc 7000:com.ditchoom.testsuite.test/u0a174 for added application com.ditchoom.testsuite.test' \
  '12-23 03:29:32.000  7000  7001 I TestRunner: run started: 18 tests' >>"$tmp/c/logcat.txt"; red "the package was started a second time" "a second time"
fresh; echo '12-23 03:29:29.700  6138  6150 F libc    : Fatal signal 6 (SIGABRT), code -1 in tid 6150 (x), pid 6138 (y)' >>"$tmp/c/logcat.txt"; red "the process crashed" "crashed"
fresh; echo '12-23 03:29:29.700  6138  6160 E AndroidRuntime: FATAL EXCEPTION: worker' >>"$tmp/c/logcat.txt"; red "a thread's exception ended the process" "crashed"
fresh; edit adb-journal.txt 's/rc=255/rc=1/'; red "adb did not break" "adb did not break"
fresh; grep 'start pid=26598' "$fixture/adb-journal.txt" >>"$tmp/c/adb-journal.txt"; red "the instrumentation was started twice" "started 2 times"
fresh; edit results/TEST-emulator.xml 's/Test failed with status -1/java.lang.AssertionError: expected 1/'; red "a test failed with a message of its own" "for a reason of its own"
fresh; edit results/TEST-emulator.xml 's/Test run failed to complete\. Expected 18 tests, received 15/Test run failed to complete. Instrumentation run failed due to Process crashed./'; red "Gradle says the process crashed" "for a reason of its own"
fresh; edit results/TEST-emulator.xml 's/name="onlyTheLastFewConnectionsAreKept"/name="aTestOfAnotherBuild"/'; red "Gradle has a test the device has not" "Gradle has tests the device does not"
fresh; edit results/TEST-emulator.xml 's/Expected 18 tests/Expected 19 tests/'; red "Gradle expected more tests" "Gradle expected 19"
fresh; rm "$tmp/c/logcat.txt"; red "there is no log" "No such file"
fresh; : >"$tmp/c/logcat.txt"; red "the log is empty" "0 processes on the device"

# The lane: the very block of android-emulator-tests.sh, over a module that broke this way.
block=$(sed -n '/^  # shellcheck source=scripts\/android-device-verdict.sh$/,/^  if \[ "\$TEST_RUN_HUNG" = "1" \]; then$/p' "$root/scripts/android-emulator-tests.sh" | sed '$d')
if [ "$(wc -l <<<"$block")" -gt 40 ]; then ok "the lane's block was found"; else bad "the lane's block was not found"; fi
lane() { # lane <gradle exit> <extra modules...>; runs in a directory laid out like the lane's
  rm -rf "$tmp/lane"; mkdir -p "$tmp/lane/emulator-diagnostics" "$tmp/lane/testsuite/build/outputs/androidTest-results/connected"
  cp -R "$tmp/c/results" "$tmp/lane/testsuite/build/outputs/androidTest-results/connected/debug"
  cp "$tmp/c/logcat.txt" "$tmp/lane/logcat.txt"; cp "$tmp/c/adb-journal.txt" "$tmp/lane/emulator-diagnostics/"; cp "$tmp/c/gradle.txt" "$tmp/lane/gradle.txt"
  {
    echo "set -euo pipefail"
    echo "source '$root/scripts/android-test-outcomes.sh'"
    sed -n '/^gh_escape() {$/,/^}$/p; /^failed_test_names() {$/,/^}$/p' "$root/scripts/android-emulator-tests.sh"
    echo "capture_no_tests_ran() { :; }; sleep() { :; }; git() { :; }; modules_with_instrumented_tests() { cat; }"
    echo "modules_of_shard() { printf '%s\n' testsuite ${*:2}; }"
    echo "TEST_EXIT=$1; TEST_RUN_HUNG=0; API_LEVEL=36; ANDROID_SHARD=rest; GRADLE_OUT_FILE=gradle.txt; LOGCAT_FILE=logcat.txt; NO_TESTS_FILE=/dev/null; GITHUB_STEP_SUMMARY=summary.md; ADB_JOURNAL=emulator-diagnostics/adb-journal.txt"
    # BASH_SOURCE of the real script: its helpers are beside it.
    sed "s#\"\$(dirname \"\${BASH_SOURCE\[0\]}\")/#\"$root/scripts/#" <<<"$block"
    echo 'echo "TEST_EXIT=$TEST_EXIT"'
  } >"$tmp/lane/run.sh"
  (cd "$tmp/lane" && bash run.sh 2>&1)
}
fresh; out=$(lane 1)
if grep -qx 'TEST_EXIT=0' <<<"$out" && grep -q '^::warning title=adb link broke' <<<"$out" && ! grep -q '^::error' <<<"$out" &&
  grep -q 'anEnabledRingMints' "$tmp/lane/summary.md" && [ -s "$tmp/lane/emulator-diagnostics/device-verdict-testsuite.txt" ]; then
  ok "the lane is green with a warning that names the tests, in the summary too"
else bad "the lane did not turn green with its warning" "$out"; fi
fresh; edit logcat.txt '/run finished: 18/d'; out=$(lane 1)
if grep -qx 'TEST_EXIT=1' <<<"$out" && grep -q '^::error title=Instrumented tests failed' <<<"$out" && ! grep -q '^::warning' <<<"$out"; then ok "the lane stays red when the device's end is missing"; else bad "the lane was not red" "$out"; fi
fresh; echo '> Task :tcp:connectedDebugAndroidTest FAILED' >>"$tmp/c/gradle.txt"; out=$(lane 1)
if grep -qx 'TEST_EXIT=1' <<<"$out"; then ok "the lane stays red when another task failed too"; else bad "another task's failure was hidden" "$out"; fi
fresh; out=$(lane 1 udp)
if grep -qx 'TEST_EXIT=1' <<<"$out"; then ok "the lane stays red when another module never started"; else bad "a module that never ran was hidden" "$out"; fi
fresh; out=$(lane 143)
if grep -qx 'TEST_EXIT=143' <<<"$out"; then ok "the lane stays red when Gradle was killed"; else bad "a killed Gradle was hidden" "$out"; fi

echo "$pass passed, $fail failed"
[ "$fail" = 0 ]
