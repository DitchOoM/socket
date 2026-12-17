#!/usr/bin/env bash
#
# Runs :benchmark-android's Jetpack Microbenchmarks on the booted emulator three ways and prints them
# side by side:
#
#   R8          the release test APK minified by R8 (full mode) with AGP's default rules + the libraries'
#               consumer rules: what an app that ships with R8 runs.
#   R8-consumer the same, WITHOUT AGP's proguard-android-optimize.txt: only the libraries' consumer rules
#               keep quiche's JNI natives, so a pass proves quic's consumer-rules.pro is
#               enough on its own.
#   no-R8       minification off, for the with/without comparison.
#
# Every QUIC benchmark first completes an unmeasured round trip and asserts the JNI backend loaded, so a
# JNI binding R8 broke fails the run (UnsatisfiedLinkError) rather than producing numbers.
#
# Emulator numbers are regression signals only (androidx.benchmark.suppressErrors=EMULATOR).
#
# androidx.benchmark's method-tracing pass is off (profiling.mode=None): nothing reads its trace, and on
# the API 34 emulator the process dies with SIGSEGV or SIGILL in JIT code within seconds of a traced
# pass ending, in about 1 run in 130. API 29 and API 36 do not show it.
#
# Called from android_integration.yaml's emulator step as ONE line (the action runs each line in its own
# shell). Usage: android-benchmark.sh <api-level>
set -euo pipefail

API_LEVEL="${1:?usage: android-benchmark.sh <api-level>}"
OUT=bench-android
RESULTS=benchmarks/android-micro/build/outputs/connected_android_test_additional_output
mkdir -p "$OUT"

# The emulator is shut down here, bounded, whatever the outcome (scripts/emulator-shutdown.sh). Left to
# the action's own `adb emu kill`, a wedged emulator held this step until its timeout: run 42633798118
# finished its benchmarks at 14:35:43, got "OK: killing emulator, bye bye", and timed out at 14:52:16.
# shellcheck disable=SC2154 # status is assigned inside the trap
trap 'status=$?; bash scripts/emulator-shutdown.sh "$API_LEVEL" "$status"; exit "$status"' EXIT

# The Android natives come from the `natives` job, which this job needs (scripts/android-lane-inputs.sh).
# shellcheck source=scripts/android-lane-inputs.sh
source "$(dirname "${BASH_SOURCE[0]}")/android-lane-inputs.sh"
lane_inputs_fetch

run() { # <label> <gradle property args...>
  local label="$1"
  shift
  rm -rf "$RESULTS"
  adb logcat -c || true
  # Bounded, so a hung run is ended here, with its threads dumped and its logcat kept, and not by the step's timeout, which
  # leaves nothing. Three runs of ~5 minutes fit the step; one that takes 15 is hung.
  local rc=0
  timeout "${BENCH_RUN_TIMEOUT:-900}" ./gradlew :benchmark-android:connectedReleaseAndroidTest \
    -Pandroid.testInstrumentationRunnerArguments.androidx.benchmark.suppressErrors=EMULATOR \
    -Pandroid.testInstrumentationRunnerArguments.androidx.benchmark.profiling.mode=None \
    -PlinuxTargets=false --no-configuration-cache "$@" || rc=$?
  if [ "$rc" -ne 0 ]; then
    if [ "$rc" -eq 124 ]; then
      echo "::error title=Benchmark run hung ($label)::no result within ${BENCH_RUN_TIMEOUT:-900} s; the app's threads are in the logcat and native-threads files of the android-benchmark artifact"
      bash scripts/android-hang-dump.sh "$OUT" "$label" com.ditchoom.benchmark.android.test com.ditchoom.benchmark.android
    fi
    # Failure-only capture: AGP's report says only "Process crashed", and its own logcat file is not
    # kept. The crash buffer and the app's log say what crashed and where.
    adb logcat -d -b crash > "$OUT/logcat-crash-$label.txt" 2>&1 || true
    adb logcat -d -b main,system > "$OUT/logcat-$label.txt" 2>&1 || true
    # DropBox's print of the tombstone, readable without root: the crashing thread, its registers and
    # the memory around them. It is cut off inside the memory map and holds no other thread; the
    # nightly crash hunt keeps debuggerd's own files for that.
    adb shell dumpsys dropbox --print SYSTEM_TOMBSTONE > "$OUT/tombstone-$label.txt" 2>&1 || true
    echo "::error::$label: the benchmark run failed; logcat and tombstone are in the android-benchmark artifact (bench-android/logcat-*$label.txt, tombstone-$label.txt)"
    grep -E "FATAL|AndroidRuntime|Abort message|signal [0-9]+ \\(SIG" "$OUT/logcat-crash-$label.txt" "$OUT/logcat-$label.txt" | head -40 || true
    exit 1
  fi
  local json
  json="$(find "$RESULTS" -name '*benchmarkData.json' | head -1)"
  if [ -z "$json" ]; then
    echo "::error::$label: the benchmark run produced no benchmarkData.json under $RESULTS"
    exit 1
  fi
  cp "$json" "$OUT/$label.json"
}

run R8 -PbenchMinify=true
run R8-consumer -PbenchMinify=true -PbenchDefaultProguardFile=false
run no-R8 -PbenchMinify=false

summary="${GITHUB_STEP_SUMMARY:-/dev/stdout}"
python3 -I .github/scripts/bench-android-summary.py "Android microbenchmarks (emulator, API $API_LEVEL; signals, not results)" \
  "R8=$OUT/R8.json" "R8-consumer=$OUT/R8-consumer.json" "no-R8=$OUT/no-R8.json" | tee -a "$summary"
