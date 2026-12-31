#!/usr/bin/env bash
#
# Body of the `run tests` step in .github/workflows/android_integration.yaml.
#
# WHY THIS IS A FILE AND NOT AN INLINE `script:` BLOCK
# ---------------------------------------------------
# `reactivecircus/android-emulator-runner@v2` does NOT hand its `script:` input to one shell.
# It splits the input on newlines and runs each line separately as `/usr/bin/sh -c '<line>'`.
# Two consequences, both of which bit run 31057524722 (both API lanes, after the tests had
# already passed):
#
#   * a multi-line construct is a syntax error — `if [ "$TEST_EXIT" != "0" ]; then` on its own
#     line died with `sh: 1: Syntax error: end of file unexpected (expecting "fi")` and failed
#     the step with exit 2;
#   * shell state does not survive to the next line, so `LOGCAT_FILE=` / `LOGCAT_PID=$!` /
#     `set +e` / `TEST_EXIT=$?` were all no-ops against a fresh shell.
#
# Invoking this file is a single line, so the whole body runs in ONE shell: variables persist,
# the backgrounded logcat streamer is a real child that `kill` can reach, and control flow works.
#
# Usage: android-emulator-tests.sh <api-level>

set -euo pipefail

API_LEVEL="${1:?usage: android-emulator-tests.sh <api-level>}"
# The part of the suite this run is: a slice of `quic` (the quiche module's instrumented tests: quic-device, quic-core, quic-edge-0 to -7, see
# android-test-outcomes.sh) or a part of `rest` (every other module's: rest-http, rest-wire, rest-websocket, rest-other), which the workflow runs on emulators of each API level at once
# because one cannot hold them inside the step's budget; `all`
# (the default, a developer's run) is both.
ANDROID_SHARD="${ANDROID_SHARD:-all}"

# A workflow-command message is one line; encode the rest (GitHub renders %0A as a newline).
gh_escape() {
  local s="$1"
  s="${s//'%'/%25}"
  s="${s//$'\r'/%0D}"
  s="${s//$'\n'/%0A}"
  printf '%s' "$s"
}

# One "  class.method: message" line per failed test in the result XML under $1.
failed_test_names() {
  local dir="$1" f
  for f in "$dir"/TEST-*.xml; do
    [ -f "$f" ] || continue
    awk '
      /<testcase / {
        name = $0; sub(/.* name="/, "", name); sub(/".*/, "", name)
        cls = $0; sub(/.* classname="/, "", cls); sub(/".*/, "", cls)
      }
      /<failure[ >]/ {
        msg = $0
        if (msg ~ /<failure message="/) { sub(/.*<failure message="/, "", msg); sub(/".*/, "", msg) } else { sub(/.*<failure>/, "", msg) }
        printf "  %s.%s: %s\n", cls, name, substr(msg, 1, 200)
      }' "$f"
  done
}

mkdir -p emulator-diagnostics

# ADB INSTALL GUARD: A STALLED TEST-APK INSTALL IS RECORDED, THEN RETRIED PUSHED
# ------------------------------------------------------------------------------
# The streamed `adb install` AGP's test engine runs has stalled on the API-24 emulator four times
# since the AGP 9.5.1 bump (runs 42324622569, 42382561575, 42434499783, 42513600114), and the
# engine cannot be given a deadline or install options (WATCHDOG below). So on CI the SDK's `adb`,
# which is the binary the engine runs, is replaced by scripts/adb-install-guard.sh. It passes every
# other command to the real adb, recording each in emulator-diagnostics/adb-journal.txt. It goes in
# first, so the journal also holds this script's own commands from `adb root` on. An install with no
# result after ADB_GUARD_STALL_S is recorded to emulator-diagnostics/install-stall-<n>.txt, killed,
# and retried once with `--no-streaming -r`. A recovered stall is reported as a ::warning:: below and
# its capture uploaded even on a green run, so every occurrence adds evidence.
#
# Only on GitHub Actions: on a workstation this would rewrite the developer's own SDK.
ADB_GUARD_STALL_S="${ANDROID_ADB_GUARD_STALL_S:-60}"
ADB_GUARD_RETRY_S="${ANDROID_ADB_GUARD_RETRY_S:-120}"
if [ "${GITHUB_ACTIONS:-}" = "true" ]; then
  SDK_ADB="${ANDROID_HOME:?ANDROID_HOME is not set}/platform-tools/adb"
  if [ ! -e "$SDK_ADB.real" ]; then
    mv "$SDK_ADB" "$SDK_ADB.real"
  fi
  sed -e "s#@REAL_ADB@#$SDK_ADB.real#" \
    -e "s#@DIAG_DIR@#$PWD/emulator-diagnostics#" \
    -e "s#@STALL_S@#$ADB_GUARD_STALL_S#" \
    -e "s#@RETRY_S@#$ADB_GUARD_RETRY_S#" \
    scripts/adb-install-guard.sh >"$SDK_ADB"
  chmod +x "$SDK_ADB"
  echo "adb install guard in place: $SDK_ADB -> $SDK_ADB.real (stall ${ADB_GUARD_STALL_S}s, retry ${ADB_GUARD_RETRY_S}s)"
fi

# No device command runs until the adbd that `adb root` restarted answers steadily (see the file).
# shellcheck source=scripts/android-adb-root.sh
source "$(dirname "${BASH_SOURCE[0]}")/android-adb-root.sh"
adb_root_settled "$API_LEVEL" 60

# Bluetooth off before the logcat below starts, so no airplane-mode test ends the Bluetooth stack's process
# (see the file). A Bluetooth left on is an error here, and its process's death is then reported below too.
# shellcheck source=scripts/android-bluetooth-off.sh
source "$(dirname "${BASH_SOURCE[0]}")/android-bluetooth-off.sh"
if BLUETOOTH_OFF=$(bluetooth_off_settled "$API_LEVEL" 30); then
  echo "$BLUETOOTH_OFF"
else
  echo "::error title=Bluetooth not off (API ${API_LEVEL})::$(gh_escape "$BLUETOOTH_OFF")"
fi

# Logcat is the diagnostics transport on Android. An instrumented test runs in the app process,
# so its stdout goes to logcat and NEVER reaches the Gradle-side test XML — which is why the
# API-35 AndroidHttp3LoopbackTest failure in run 31027926910 left a bare
# `QuicCloseException: connection closed` and nothing else. AndroidHttp3LoopbackTest
# (emitDiagnostics) writes its failure report to logcat under the `H3Loopback` tag.
#
# STREAMED to a file, not dumped at the end: :http3 runs early and three more modules'
# instrumented suites log for minutes after it, so a report sitting in the ring buffer can be
# evicted before any end-of-run `logcat -d`. A reader started here cannot lose it. The buffer is
# still grown + cleared as insurance for the streamer's own startup window. The reader is supervised
# (scripts/android-logcat-stream.sh): one that ends is started again from the last line written.
adb logcat -G 64M || true
adb logcat -c || true
LOGCAT_FILE="emulator-diagnostics/logcat-api${API_LEVEL}.txt"
LOGCAT_STREAM_RECORD="emulator-diagnostics/logcat-stream-api${API_LEVEL}.txt"
: >"$LOGCAT_FILE"
: >"$LOGCAT_STREAM_RECORD"
# shellcheck source=scripts/android-logcat-stream.sh
source "$(dirname "${BASH_SOURCE[0]}")/android-logcat-stream.sh"
logcat_stream_supervise "$LOGCAT_FILE" "$LOGCAT_STREAM_RECORD" &
LOGCAT_PID=$!

# THE HEAP THE TESTS GET
# ----------------------
# An app's heap is the zygote's, and the API 29 zygote can start before init sets dalvik.vm.heapsize, leaving every
# app the 16 MB fallback (see scripts/android-zygote-heap.sh). That is checked and repaired here, before any test. The
# properties and the zygote's reservation are kept for every run, in the job log and beside the logcat; the quiche
# test process also reports its own heap at start (HeapCheckedTestRunner).
# shellcheck source=scripts/android-zygote-heap.sh
source "$(dirname "${BASH_SOURCE[0]}")/android-zygote-heap.sh"
ensure_zygote_heap "$API_LEVEL"
HEAP_FILE="emulator-diagnostics/heap-api${API_LEVEL}.txt"
{
  if PROPS=$(adb shell getprop 2>&1); then
    grep -E 'dalvik\.vm\.heap|ro\.config\.low_ram|ro\.product\.ram|qemu\.dalvik' <<<"$PROPS" || echo "(getprop answered with no heap properties)"
  else
    echo "(getprop failed: $(head -c 200 <<<"$PROPS" | tr '\n' ' '))"
  fi
  echo "zygote heap reservation: $(reservation_text "$(zygote_heap_reservation)")"
  adb shell head -n 3 /proc/meminfo 2>/dev/null || true
} > "$HEAP_FILE"
echo "heap properties (API ${API_LEVEL}):"
sed 's/^/  /' "$HEAP_FILE"

# NO TEST RUNS ON AN EMULATOR WITHOUT A NETWORK
# ---------------------------------------------
# Every suite here needs the device's network, and one of them asserts on it directly. An emulator
# can finish booting and never attach one: run 36919027096 booted cold, its netsim Wi-Fi and its
# modem never brought a network up in the 2.5 minutes before the tests, and the first suite failed
# `defaultReportsTheEmulatorsNetworkState` — an environment fault reported as a library defect.
# So the device must report an active default network first. If it does not within the budget, its
# radios are cycled once (`svc wifi`/`svc data`, which re-attach a network within seconds); if it
# still has none, no test runs and the step fails as what it is, with the device's own connectivity
# and Wi-Fi state captured beside the logcat.
NETWORK_BUDGET_S="${EMULATOR_NETWORK_BUDGET_S:-60}"
NETWORK_FILE="emulator-diagnostics/no-network-api${API_LEVEL}.txt"

# 0 once `dumpsys connectivity` names an active default network, 1 if none within $1 seconds.
await_default_network() {
  local deadline=$((SECONDS + $1))
  until adb shell dumpsys connectivity 2>/dev/null | grep -qE '^Active default network: [0-9]+'; do
    if [ "$SECONDS" -ge "$deadline" ]; then
      return 1
    fi
    sleep 1
  done
}

NETWORK_READY=1
if ! await_default_network "$NETWORK_BUDGET_S"; then
  echo "::warning::emulator (API ${API_LEVEL}) had no active default network ${NETWORK_BUDGET_S}s after boot — cycling Wi-Fi and mobile data once"
  adb shell svc wifi disable || true
  adb shell svc data disable || true
  sleep 2
  adb shell svc wifi enable || true
  adb shell svc data enable || true
  if ! await_default_network "$NETWORK_BUDGET_S"; then
    NETWORK_READY=0
    {
      echo "Emulator (API ${API_LEVEL}) never attached a network: none ${NETWORK_BUDGET_S}s after boot, none ${NETWORK_BUDGET_S}s after cycling Wi-Fi and mobile data."
      echo "--- dumpsys connectivity ---"
      adb shell dumpsys connectivity 2>&1 | sed -n '1,120p' || true
      echo "--- dumpsys wifi (head) ---"
      adb shell dumpsys wifi 2>&1 | sed -n '1,80p' || true
    } >"$NETWORK_FILE"
    echo "::error title=Emulator has no network (API ${API_LEVEL})::No test ran: the emulator never attached a network, before or after cycling its radios. This is the emulator, not a test result. Capture: ${NETWORK_FILE}"
  fi
fi
echo "Emulator (API ${API_LEVEL}) default network: $(adb shell dumpsys connectivity 2>/dev/null | grep -E '^Active default network' || echo 'unknown')"

# Nor on an image with telephony whose modem attached no cellular network (see the file): the standby-link tests
# pin sockets to it, and without it they can only time out.
CELLULAR_FILE="emulator-diagnostics/no-cellular-api${API_LEVEL}.txt"
if [ "$NETWORK_READY" = "1" ]; then
  # shellcheck source=scripts/android-cellular-attached.sh
  source "$(dirname "${BASH_SOURCE[0]}")/android-cellular-attached.sh"
  if CELLULAR=$(cellular_attached_settled "$API_LEVEL" "${EMULATOR_CELLULAR_BUDGET_S:-60}" "$CELLULAR_FILE"); then
    echo "$CELLULAR"
  else
    NETWORK_READY=0
    echo "::error title=Emulator has no cellular network (API ${API_LEVEL})::$(gh_escape "No test ran. ${CELLULAR}. This is the emulator, not a test result. Capture: ${CELLULAR_FILE}")"
  fi
fi

# THE SHARED INPUTS ARE TAKEN HERE, AFTER THE BOOT
# -------------------------------------------------
# The natives, the quic-echo jar and the compiled Kotlin come from two jobs that build them once for
# every lane (see scripts/android-lane-inputs.sh). This job `needs` both, so here they are only
# downloaded, in seconds; no wait for them counts against the step's deadline. The quic-echo container
# needs the jar, so it comes up here too.
# ANDROID_LANE_INPUTS=caller (scripts/prepush.sh): the caller built the natives in this tree and
# runs the quic-echo harness itself, so nothing is downloaded and no container is started here.
case "${ANDROID_LANE_INPUTS:-download}" in
  download | caller) ;;
  *) echo "::error::ANDROID_LANE_INPUTS must be download or caller, got '${ANDROID_LANE_INPUTS}'"; exit 2 ;;
esac
if [ "$NETWORK_READY" = "1" ] && [ "${ANDROID_LANE_INPUTS:-download}" = download ]; then
  # shellcheck source=scripts/android-lane-inputs.sh
  source "$(dirname "${BASH_SOURCE[0]}")/android-lane-inputs.sh"
  lane_inputs_fetch with-build-cache
  LANE_INPUTS_TAKEN_S=$SECONDS
  # A container that will not come up (a pull that failed or stalled) must not stop the tests that do not need it: the run goes
  # on, the tests that reach quic-echo skip with their reason, and the run is red at the end whatever the tests answered.
  if ! bash test-harness/compose-up-retry.sh quic-echo; then
    HARNESS_UP_FAILED=1
    echo "::error title=quic-echo harness did not start (API ${API_LEVEL})::Docker could not pull or start the quic-echo container. The tests that do not need it still run; the run fails at the end."
  fi
fi

# A scheduling timeline of the device for the test run, in a RING: written out only if the run fails
# or hangs (see scripts/android-perfetto-ring.sh). API 29+ and PERFETTO_RING=1 only.
# shellcheck source=scripts/android-perfetto-ring.sh
source "$(dirname "${BASH_SOURCE[0]}")/android-perfetto-ring.sh"
PERFETTO_OUT_DIR="perfetto-ring"
if [ "$NETWORK_READY" = "1" ]; then
  perfetto_ring_start "$API_LEVEL" "$PERFETTO_OUT_DIR"
fi

# WATCHDOG: A HANG IS RECORDED AND ENDED HERE, NOT BY THE STEP TIMEOUT
# ------------------------------------------------------------------------
# When the step's own timeout ends a hung run, the runner kills this script with it, and nothing
# says what was hung. The job log stops at a `> Task ...:connectedDebugAndroidTest` header, because
# AGP 9.5's test engine prints no per-test progress. That happened in runs 42324622569,
# 42382561575 and 42434499783 (API 24, each at the :quic-quiche test APK's install).
#
# So the Gradle run is watched. It is declared hung when either:
#   * an APK install has run for INSTALL_STALL_S. A green install takes about 10 s here, dex2oat
#     included. The engine gives `adb install` no deadline: AGP 9.5.1 writes the install timeout
#     as `android-test.install-timeout-ms[<serial>]`, and the engine reads the key without the
#     serial, so `android.experimental.testOptions.installApkTimeout` has no effect. The ADB
#     INSTALL GUARD above handles a stalled install first (record, kill, one pushed retry, at most
#     ~3 min); this threshold is the backstop for when that did not end it.
#   * no test has started or finished for TEST_STALL_S. The longest test gives itself 120 s of
#     echoes; the longest gap between test events on the slowest API 29 runner seen (run
#     44484652562) was 54 s.
#   * the script has run for TEST_BUDGET_S: until the step's deadline (ANDROID_TESTS_STEP_DEADLINE,
#     set by the workflow) less CAPTURE_MARGIN_S, so a run that is slow but progressing finishes on a
#     slow runner. Green runs took 512-650 s after boot on API 29; the run above, on a runner 1.3x
#     slower by its own CORE-CPU line, was still finishing tests when a fixed 660 s ended it.
#     A run stopped here while tests still progress is reported OUT OF TIME, not hung, with how the
#     script's time split between taking the lane inputs and the tests: run 44683082787 (API 29)
#     spent 312 s of its 960 s waiting for the inputs (the job did not yet `need` their jobs), and
#     its "hang" named a test 1 s old.
# Then the device, host and test engine are captured to $HANG_FILE, a ::error:: annotation says
# what was hung, and Gradle is stopped. The script then shuts the emulator down as usual and fails.
# shellcheck source=scripts/android-test-watchdog.sh
source "$(dirname "${BASH_SOURCE[0]}")/android-test-watchdog.sh"
# shellcheck source=scripts/android-core-flight.sh
source "$(dirname "${BASH_SOURCE[0]}")/android-core-flight.sh"
INSTALL_STALL_S="${ANDROID_INSTALL_STALL_S:-300}"
TEST_STALL_S="${ANDROID_TEST_STALL_S:-300}"
# The capture, Gradle's stop and the emulator shutdown after a hang: up to about 2 min.
CAPTURE_MARGIN_S=150
TEST_BUDGET_S=$(test_run_budget "${ANDROID_TESTS_STEP_DEADLINE:-}" "$(date +%s)" "$CAPTURE_MARGIN_S" "${ANDROID_TEST_BUDGET_S:-660}")
TEST_BUDGET_S=$((SECONDS + TEST_BUDGET_S))
HANG_FILE="emulator-diagnostics/test-run-hang-api${API_LEVEL}.txt"
GRADLE_OUT_FILE="emulator-diagnostics/gradle-connected-api${API_LEVEL}.txt"
TEST_RUN_HUNG=0
# When the lane inputs were taken (set above), for the capture's time split; empty if they were not.
LANE_INPUTS_TAKEN_S="${LANE_INPUTS_TAKEN_S:-}"

# "<seconds> <command line>" of each APK install adb is running, oldest first. Only processes that
# ARE adb (or the adb install guard script, run by bash) count: a shell whose own command line
# merely mentions `adb ... install` is not an install. `etime` rather than `etimes` (Linux-only)
# so the script also runs against a local emulator on macOS.
running_installs() {
  ps -eo etime=,args= | awk '
    ($2 ~ /(^|\/)adb(\.real)?$/ || ($2 ~ /(^|\/)bash$/ && $3 ~ /(^|\/)adb$/)) &&
    / install( |-multiple )/ {
      n = split($1, t, /[-:]/)
      secs = t[n] + 60 * t[n - 1]
      if (n >= 3) secs += 3600 * t[n - 2]
      if (n >= 4) secs += 86400 * t[n - 3]
      $1 = ""
      print secs $0
    }' | sort -rn || true
}

# The last test the instrumentation started and has not finished, from the streamed logcat.
running_test() {
  awk '
    /TestRunner: started: / { sub(/.*TestRunner: started: /, ""); current = $0 }
    /TestRunner: finished: / { sub(/.*TestRunner: finished: /, ""); if ($0 == current) current = "" }
    END { if (current != "") print current }
  ' "$LOGCAT_FILE" 2>/dev/null || true
}

# The device directory the running instrumentation writes its additional test output to: `-e additionalTestOutputDir`.
instrumentation_output_dir() {
  ps -eo args= | awk '/[a]m instrument/ { for (i = 1; i < NF; i++) if ($i == "additionalTestOutputDir") { print $(i + 1); exit } }'
}

# One section of the capture: a heading, then the command's output, bounded so a wedged adb cannot
# hang the capture itself.
capture_section() {
  local title="$1" limit="$2"
  shift 2
  echo
  echo "--- $title ---"
  timeout "$limit" "$@" 2>&1 || echo "(exit $? — 124 means no answer within ${limit}s)"
}

capture_hang() {
  local why="$1" serial console_port pkg pid
  serial=$(adb get-serialno 2>/dev/null || true)
  console_port=${serial#emulator-}
  # The package of the instrumentation adb is running, if any: `am instrument ... <pkg>/<runner>`.
  pkg=$(ps -eo args= | awk '/[a]m instrument/ { n = split($NF, a, "/"); print a[1]; exit }')
  {
    echo "Instrumented test run $(test_run_stop_kind "$why") (API ${API_LEVEL}): $why"
    echo "captured $(date -u +%FT%TZ), ${SECONDS}s into the run-tests script"
    echo "the script's time, $(test_run_time_split "$LANE_INPUTS_TAKEN_S" "$SECONDS")"
    # Gradle starts these as soon as their APKs are built; each then waits for the device, so the
    # last one started is not necessarily the one on the device.
    echo "connected-test tasks Gradle has started, in order:" \
      $(grep -E '^> Task :[^ ]*connectedDebugAndroidTest$' "$GRADLE_OUT_FILE" 2>/dev/null | sed 's/^> Task //')
    echo "running test (from the streamed logcat): $(running_test)"
    echo "instrumentation package: ${pkg:-none running}"
    echo "last streamed logcat line: $(tail -1 "$LOGCAT_FILE" 2>/dev/null)"
    echo "the stream's reader ended $(logcat_stream_ends "$LOGCAT_STREAM_RECORD") time(s):"
    cat "$LOGCAT_STREAM_RECORD" 2>/dev/null || true

    echo
    echo "--- host: adb, Java and emulator processes ---"
    ps -eo pid,ppid,etime,stat,args | awk 'NR == 1 || /adb|java|qemu-system|gradle/' | cut -c1-400

    # The emulator console is served by qemu itself, outside adb: a banner here with no answer from
    # `adb shell` below puts the fault in adb or the guest, not in a dead emulator.
    if [ -n "$console_port" ] && [ "$console_port" != "$serial" ]; then
      capture_section "emulator console banner (port $console_port)" 5 \
        bash -c "exec 3<>/dev/tcp/127.0.0.1/$console_port; head -c 200 <&3"
    fi
    capture_section "adb devices" 10 adb devices -l
    echo
    echo "--- device answers adb shell ---"
    if timeout 15 adb shell echo alive 2>&1; then
      capture_section "device processes" 15 adb shell ps
      # A streamed install that stopped leaves its session directory (vmdl*.tmp) with a partial APK.
      capture_section "install sessions in /data/app" 15 adb shell 'ls -la /data/app; ls -la /data/app/vmdl*.tmp 2>/dev/null'
      capture_section "device logcat, last 400 lines (read directly, not from the stream)" 20 \
        adb logcat -d -t 400 -v threadtime
      if [ -n "$pkg" ]; then
        # SIGQUIT makes ART write every thread's Java stack. API 24 writes it to
        # /data/anr/traces.txt, but only into an existing file the app may write ("Unable to open
        # stack trace file ... Permission denied" otherwise), hence the touch. Later releases write
        # a new file in /data/anr themselves.
        pid=$(timeout 10 adb shell pidof "$pkg" 2>/dev/null | tr -d '\r' || true)
        if [ -n "$pid" ]; then
          capture_section "kill -3 $pkg (pid $pid)" 10 adb shell \
            "rm -f /data/anr/traces.txt; touch /data/anr/traces.txt && chmod 666 /data/anr/traces.txt; kill -3 $pid"
          sleep 3
          capture_section "Java stacks of $pkg" 20 adb shell 'cat "$(ls -t /data/anr/* | head -1)"'
          # The heap, the thread dump and the files the in-process stall watch wrote, before Gradle is killed and the
          # test engine no longer pulls the additional test output.
          # Each adb call in it has its own bound: `timeout` cannot run a shell function.
          echo
          echo "--- stalled run's device evidence ---"
          core_flight_pull_stalled "$pkg" "$pid" "$(instrumentation_output_dir)" "$(running_test)" \
            "build/outputs/connected_android_test_additional_output/stalled/$pkg"
        fi
      fi
    else
      # Every later device query would wait out its own timeout the same way.
      echo "(no answer within 15s: the remaining device queries are skipped)"
    fi

    # Where the test engine is: installing, waiting on `am instrument`, or collecting results.
    local engine
    for engine in $(pgrep -f 'android-test[.]adb-path' || true); do
      capture_section "test engine JVM $engine: thread stacks" 30 "${JAVA_HOME:-/usr}/bin/jstack" "$engine"
    done
  } >"$HANG_FILE" 2>&1
}

# Watches Gradle (pid $1) until it exits or is declared hung. On a hang: capture, annotate, stop it.
watch_test_run() {
  local gradle_pid="$1" install_age install_cmd why events seen=-1 progressed=$SECONDS
  local device_seen="" device_last verdict
  while kill -0 "$gradle_pid" 2>/dev/null; do
    why=""
    install_age=""
    read -r install_age install_cmd < <(running_installs | head -1) || true
    events=$(test_run_events "$LOGCAT_FILE")
    # An install is bounded by INSTALL_STALL_S, so the stall clock waits while one runs.
    if [ "$events" != "$seen" ] || [ -n "${install_age:-}" ]; then
      seen=$events
      progressed=$SECONDS
      # The stream carries the progress again, so its last event is the baseline once more.
      device_seen=""
    fi
    if [ -n "${install_age:-}" ] && [ "$install_age" -ge "$INSTALL_STALL_S" ]; then
      why="an APK install has not finished after ${install_age}s: ${install_cmd##* }"
    else
      why=$(test_run_hang "$SECONDS" $((SECONDS - progressed)) "$TEST_STALL_S" "$TEST_BUDGET_S" "$(running_test)")
    fi
    # A stall in the stream is a stall only if the device's own logcat agrees.
    if [[ "$why" == "no test started or finished"* ]]; then
      IFS=$'\t' read -r verdict device_last < <(device_stall_check "$LOGCAT_FILE" "$device_seen") || true
      if [ "$verdict" = "progress" ]; then
        echo "::warning title=Streamed logcat is behind the device (API ${API_LEVEL})::$(gh_escape "No test event reached the streamed logcat for $((SECONDS - progressed))s, but the device's own logcat has one: ${device_last}
The stream's reader ended $(logcat_stream_ends "$LOGCAT_STREAM_RECORD") time(s) (${LOGCAT_STREAM_RECORD}). The run goes on.")"
        device_seen=$device_last
        progressed=$SECONDS
        why=""
      else
        why="${why}; ${verdict}. The stream's reader ended $(logcat_stream_ends "$LOGCAT_STREAM_RECORD") time(s)"
      fi
    fi
    if [ -n "$why" ]; then
      TEST_RUN_HUNG=1
      capture_hang "$why"
      # While the device still answers: the ring up to the moment the run was declared hung.
      perfetto_ring_collect "$API_LEVEL" "$PERFETTO_OUT_DIR"
      echo "::group::Hung test run capture (API ${API_LEVEL}) -> ${HANG_FILE}"
      cat "$HANG_FILE"
      echo "::endgroup::"
      echo "::error title=Instrumented tests $(test_run_stop_kind "$why") (API ${API_LEVEL})::$(gh_escape "$why
The script's time, $(test_run_time_split "$LANE_INPUTS_TAKEN_S" "$SECONDS").
Full capture: ${HANG_FILE} (artifact android-test-reports-${API_LEVEL})")"
      # Cancels the build in the daemon. SIGKILL only if the client ignores that.
      kill "$gradle_pid" 2>/dev/null || true
      local deadline=$((SECONDS + 30))
      while kill -0 "$gradle_pid" 2>/dev/null && [ "$SECONDS" -lt "$deadline" ]; do
        sleep 1
      done
      kill -9 "$gradle_pid" 2>/dev/null || true
      return
    fi
    sleep 5
  done
}

# A MODULE THAT RAN NO TESTS: WHAT THE ENGINE, THE DEVICE AND THE RUNNER LOOKED LIKE
# -----------------------------------------------------------------------------------
# Run 42650305746 (API 24): :http3 printed "Running tests on devices", then 0.8 s later
# "Could not find test-result.pb", and nothing else. The emulator was alive (it answered the
# shutdown below), no install or instrumentation reached it, and the log had no "AndroidTestRunner
# failed": the engine failed before the device ran anything, and AGP 9.5.1 discards that
# exception (neither of its JUnit Platform listeners logs a failed engine). The job's later
# "error: no emulator detected" came from the cleanup step, after this script had shut it down.
# So this capture records what can still be seen: every adb command the engine ran and how each
# ended (ADB JOURNAL, scripts/adb-install-guard.sh), whether the device still answers, and the
# runner's memory and kernel log (an OOM kill would show there).
NO_TESTS_FILE="emulator-diagnostics/no-tests-ran-api${API_LEVEL}.txt"
ADB_JOURNAL="emulator-diagnostics/adb-journal.txt"

# shellcheck source=scripts/android-test-outcomes.sh
source "$(dirname "${BASH_SOURCE[0]}")/android-test-outcomes.sh"

abnormal_adb_commands() {
  local failed
  failed=$(failed_adb_commands "$ADB_JOURNAL")
  echo "${failed:-(none besides the expected non-zero exits, in $ADB_JOURNAL)}"
}

capture_no_tests_ran() {
  {
    echo "Modules with instrumented tests that ran none (API ${API_LEVEL}), captured $(date -u +%FT%TZ):"
    echo "$1"
    echo "--- Gradle lines about test results ---"
    grep -nE 'Running tests on devices|test-result.pb|AndroidTestRunner|connectedDebugAndroidTest|Failed to|FAILED' \
      "$GRADLE_OUT_FILE" 2>/dev/null | tail -60 || true
    echo
    echo "--- adb commands that ended abnormally ---"
    abnormal_adb_commands
    echo
    echo "--- adb journal, last 150 entries ---"
    tail -150 "$ADB_JOURNAL" 2>/dev/null || echo "(no journal at $ADB_JOURNAL)"
    capture_section "adb devices" 10 adb devices -l
    capture_section "device answers adb shell" 15 adb shell 'echo alive; getprop sys.boot_completed; getprop ro.build.version.sdk'
    capture_section "device storage" 15 adb shell df
    capture_section "device memory" 15 adb shell cat /proc/meminfo
    capture_section "device packages (test packages)" 15 adb shell pm list packages com.ditchoom
    capture_section "runner memory" 5 free -m
    capture_section "runner load" 5 cat /proc/loadavg
    capture_section "runner kernel log: OOM kills and segfaults" 10 \
      bash -c "sudo -n dmesg -T 2>&1 | grep -iE 'oom|killed process|out of memory|segfault|qemu' | tail -40"
    capture_section "runner processes by memory" 5 bash -c "ps -eo pid,rss,etime,args --sort=-rss | head -15 | cut -c1-300"
  } >"$NO_TESTS_FILE" 2>&1
}

# There is no `adb reverse tcp:<quic port>` here: QUIC is UDP and adb reverse only handles TCP.
# This lane runs on an EMULATOR, which is the one device kind with a built-in `10.0.2.2` alias for
# the host's loopback, so it can address the docker-published quic-echo container directly. That
# pairing — the compose file's fixed published port plus the emulator alias — is the only case where
# a constant is the contract rather than a guess; both halves are absent on a physical device, where
# `:quic-quiche:androidQuicIntegrationTest` computes a reachable host address, probes it, and
# carries it down instead. No argument is passed for the quic-echo endpoint below precisely so the
# device takes that documented docker fallback. See HarnessEndpoints.kt.
#
# Start the host-side NetworkControlServer BEFORE the tests so AndroidQuicMigrationTests' netem /
# resilience suite actually RUNS instead of recording a skip. The server binds an OS-ASSIGNED port
# (not the legacy 9998) and `adb reverse`s it — TCP, so the mapping genuinely applies — which puts it
# on the device's own loopback. The port is therefore unknowable in advance and must be carried to
# the device as an instrumentation argument; without that the suite resolved nothing and skipped, on
# the very lane that had just started the server. The server drives `adb shell su 0
# iptables/tc/settings` on the rooted emulator (the `adb root` above) to toggle UDP / latency /
# airplane-mode. This is issue #72 Task 1 — the docker quic-echo stays up for the connect + migration
# tests. Run as a separate Gradle invocation so its detached host JVM is alive before
# connectedAndroidTest starts.
TEST_EXIT=1
if [ "$NETWORK_READY" = "1" ]; then
  ./gradlew :quic-quiche:startNetworkControlServer 2>&1 | tee emulator-diagnostics/gradle-netctrl-api"${API_LEVEL}".txt
  echo "startNetworkControlServer build: $(grep -c 'FROM-CACHE$' emulator-diagnostics/gradle-netctrl-api"${API_LEVEL}".txt || true) tasks FROM-CACHE, $(grep -cE '^> Task .*[a-zA-Z]$' emulator-diagnostics/gradle-netctrl-api"${API_LEVEL}".txt || true) executed"

  NET_CTRL_PORT_FILE=quic-quiche/build/network-control-server.port
  NET_CTRL_PORT=$(cat "$NET_CTRL_PORT_FILE" 2>/dev/null || true)
  if [ -z "$NET_CTRL_PORT" ]; then
    echo "::error::startNetworkControlServer recorded no port at $NET_CTRL_PORT_FILE" >&2
    exit 1
  fi
  echo "Network control server reachable from the device at 127.0.0.1:$NET_CTRL_PORT (adb reverse tcp)"

  # An instrumented test process is forked from zygote and inherits the DEVICE's environment, so a
  # SOCKET_REQUIRE_ALL_TESTS set on this runner never reaches it. Forward it as an instrumentation
  # argument — the one channel that crosses — so the skip gate can actually fire on this lane if it is
  # ever switched on. (Unset today: this lane's skips are still being inventoried, not gated.)
  REQUIRE_ALL_ARG=""
  if [ -n "${SOCKET_REQUIRE_ALL_TESTS:-}" ]; then
    REQUIRE_ALL_ARG="-Pandroid.testInstrumentationRunnerArguments.SOCKET_REQUIRE_ALL_TESTS=${SOCKET_REQUIRE_ALL_TESTS}"
  fi
  # QUIC_TEST_TIME_SCALE crosses the same way, but the build hands it to every Android library's runner itself
  # (build.gradle.kts, "The test time scale, into the instrumented process"), so it needs nothing here.

  # Keep going past a test failure so the logcat dump below still happens: the emulator is torn down
  # at the end of this script, so a later workflow step cannot reach it. The test outcome is
  # preserved in TEST_EXIT and re-raised as this script's status.
  #
  # The run is watched rather than waited on (see WATCHDOG above), so a hang is recorded and ended
  # by this script instead of by the step timeout. Gradle's output is also kept in a file, so the
  # capture can list the connected-test tasks it had started.
  # The h2 TLS server AlpnInstrumentedTest dials on the host (10.0.2.2 from the emulator). A lane that
  # cannot start it fails here, not in a skip. CI also makes the test itself fail without the arguments.
  # shellcheck source=scripts/android-alpn-host.sh
  source "$(dirname "${BASH_SOURCE[0]}")/android-alpn-host.sh"
  trap alpn_host_stop EXIT
  ALPN_REQUIRED=0
  if [ "${GITHUB_ACTIONS:-}" = "true" ]; then ALPN_REQUIRED=1; fi
  if ! alpn_host_start; then
    echo "::error::the ALPN host server did not start" >&2
    exit 1
  fi

  set +e
  SHARD_TASKS=$(shard_gradle_tasks "$ANDROID_SHARD") || exit 2
  SHARD_ARGS=$(shard_runner_args "$ANDROID_SHARD") || exit 2
  echo "shard '${ANDROID_SHARD}' runs: ${SHARD_TASKS} ${SHARD_ARGS}"
  # shellcheck disable=SC2046,SC2086  # alpn_host_args prints separate -P words; SHARD_TASKS and SHARD_ARGS are separate tasks and options
  # --continue: the `rest` shard runs every other module's tests, and one failing module must not hide the rest.
  ./gradlew $SHARD_TASKS $SHARD_ARGS --continue \
    $(alpn_host_args) \
    -Pandroid.testInstrumentationRunnerArguments.deviceKind=emulator \
    -Pandroid.testInstrumentationRunnerArguments.netCtrlHost=127.0.0.1 \
    -Pandroid.testInstrumentationRunnerArguments.netCtrlPort="$NET_CTRL_PORT" \
    ${REQUIRE_ALL_ARG} > >(tee "$GRADLE_OUT_FILE") 2>&1 &
  GRADLE_PID=$!
  # The plugin uninstalls a test app, and the device's flight recordings with it, when its connected task ends; pull them
  # as they are written, not once after the whole run (scripts/android-core-flight.sh).
  # shellcheck source=scripts/android-core-flight.sh
  source "$(dirname "${BASH_SOURCE[0]}")/android-core-flight.sh"
  core_flight_follow_device build/outputs/connected_android_test_additional_output/repulled &
  FLIGHT_FOLLOW_PID=$!
  watch_test_run "$GRADLE_PID"
  wait "$GRADLE_PID"
  TEST_EXIT=$?
  kill "$FLIGHT_FOLLOW_PID" 2>/dev/null || true
  wait "$FLIGHT_FOLLOW_PID" 2>/dev/null || true
  set -e
  echo "connectedAndroidTest build: $(grep -c 'FROM-CACHE$' "$GRADLE_OUT_FILE" || true) tasks FROM-CACHE, $(grep -cE '^> Task .*[a-zA-Z]$' "$GRADLE_OUT_FILE" || true) executed (Kotlin compiles executed: $(grep -cE '^> Task .*:compile[A-Za-z]*Kotlin[A-Za-z]*$' "$GRADLE_OUT_FILE" || true))"

  # A MODULE THAT RAN NO TESTS IS A FAILURE, NOT A PASS
  # ----------------------------------------------------
  # AGP 9.5's test engine reports a module whose test APK did not install as a pass with zero tests.
  # Measured on a local API-24 emulator: `adb install` failed with INSTALL_FAILED_ALREADY_EXISTS, the
  # engine printed "AndroidTestRunner failed on emulator-5584" and a stack trace, wrote
  # `<testsuites tests="0">` and test-result-exit-code.txt = 0, and the build was SUCCESSFUL. Every
  # module with instrumented-test sources must therefore have a result file that counts at least
  # one test.
  # shellcheck source=scripts/android-device-verdict.sh
  source "$(dirname "${BASH_SOURCE[0]}")/android-device-verdict.sh"
  VOUCHED=""
  VOUCHED_TEXT=""
  if [ "$TEST_RUN_HUNG" = "0" ]; then
    TESTS_FAILED=""
    NOT_STARTED=""
    RAN_NOTHING=""
    while IFS= read -r module; do
      outcome=$(module_outcome "$module" "$GRADLE_OUT_FILE" "$TEST_EXIT")
      case "$outcome" in
        PASSED*) ;;
        FAILED*)
          # The adb link broke, and the device's own log shows that it ran every test to its end with none failed.
          verdict_file="emulator-diagnostics/device-verdict-${module//\//-}.txt"
          if unheard=$(device_vouches "$module" "$LOGCAT_FILE" emulator-diagnostics/adb-journal.txt "$verdict_file"); then
            VOUCHED="${VOUCHED}${module}"$'\n'
            VOUCHED_TEXT="${VOUCHED_TEXT}${module}: Gradle did not hear the end of these $(grep -c . <<<"$unheard") tests"$'\n'
            VOUCHED_TEXT="${VOUCHED_TEXT}$(sed 's/^/  /' <<<"$unheard")"$'\n'
            continue
          fi
          TESTS_FAILED="${TESTS_FAILED}${module} (${outcome#FAILED } tests failed; report: ${module}/build/reports/androidTests/connected/debug/index.html)"$'\n'
          # Name each failing test: the report is an artifact, the annotation is what a reader sees first.
          TESTS_FAILED="${TESTS_FAILED}$(failed_test_names "${module}/build/outputs/androidTest-results/connected/debug")"
          ;;
        NOT_STARTED) NOT_STARTED="${NOT_STARTED}${module}"$'\n' ;;
        RAN_NONE*) RAN_NOTHING="${RAN_NOTHING}${module} (tests=${outcome#RAN_NONE })"$'\n' ;;
      esac
    done < <(git ls-files -- 'src/androidInstrumentedTest/*' '*/src/androidInstrumentedTest/*' |
      modules_with_instrumented_tests | modules_of_shard "$ANDROID_SHARD")
    # A module that was never started, or started and reported nothing, fails the lane even when
    # Gradle exited 0.
    if [ -n "$RAN_NOTHING" ] || [ -n "$NOT_STARTED" ]; then
      TEST_EXIT=1
    fi
    # Green only when the vouched modules are all that was red. Whatever else failed keeps the lane red below.
    if [ -n "$VOUCHED" ]; then
      if [ -z "$TESTS_FAILED$RAN_NOTHING$NOT_STARTED" ] && [ "$TEST_EXIT" = "1" ] &&
        only_these_modules_failed "$GRADLE_OUT_FILE" <<<"$VOUCHED"; then
        TEST_EXIT=0
      fi
      echo "::warning title=adb link broke; the device finished the tests (API ${API_LEVEL})::$(gh_escape "The adb link broke while tests ran. The device's own log shows its run to the end: as many tests as it announced, 0 failed. Nothing was run again.
${VOUCHED_TEXT}
The device's lines: emulator-diagnostics/device-verdict-*.txt (artifact device-verdict-${API_LEVEL}-${ANDROID_SHARD})")"
      if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then
        {
          echo "### Warning: the adb link broke, the device finished the tests (API ${API_LEVEL}, ${ANDROID_SHARD})"
          echo
          echo "Gradle did not hear the end of the tests below. The device's own log has their end, with 0 failed. Nothing was run again."
          echo
          echo '```'
          echo "$VOUCHED_TEXT"
          echo '```'
        } >>"$GITHUB_STEP_SUMMARY"
      fi
    fi
    if [ -n "$TESTS_FAILED" ]; then
      echo "::error title=Instrumented tests failed (API ${API_LEVEL})::$(gh_escape "Modules whose tests ran and failed:
${TESTS_FAILED}${NOT_STARTED:+
Not started, because Gradle stopped at the failure above:
${NOT_STARTED}}")"
    elif [ -n "$NOT_STARTED" ]; then
      echo "::error title=Instrumented tests did not start (API ${API_LEVEL})::$(gh_escape "Gradle stopped before these modules' tests began; no module reported a test failure, so look at Gradle's own failure above:
${NOT_STARTED}")"
    fi
    if [ -n "$RAN_NOTHING" ]; then
      capture_no_tests_ran "$RAN_NOTHING"
      echo "::group::Capture: modules that ran no tests (API ${API_LEVEL}) -> ${NO_TESTS_FILE}"
      cat "$NO_TESTS_FILE"
      echo "::endgroup::"
      echo "::error title=Instrumented tests did not run (API ${API_LEVEL})::$(gh_escape "These modules started their tests and reported none:
${RAN_NOTHING}
If the log has 'AndroidTestRunner failed', the run on the device failed (an install, for example). If not, the test engine failed before the device ran anything and AGP discarded the exception. adb commands that ended abnormally (newest last):
$(abnormal_adb_commands | tail -20)
Full capture: ${NO_TESTS_FILE} (artifact android-test-reports-${API_LEVEL})")"
    fi
  fi

  if [ "$TEST_RUN_HUNG" = "1" ]; then
    TEST_EXIT=1
    # The Gradle daemon is still cancelling the hung build, so a second Gradle invocation would queue
    # behind it or start a cold daemon. Stop the control server the way stopNetworkControlServer does:
    # by the PID it recorded. Its `adb reverse` mapping dies with the emulator.
    NET_CTRL_PID=$(cat quic-quiche/build/network-control-server.pid 2>/dev/null || true)
    if [ -n "$NET_CTRL_PID" ]; then
      kill "$NET_CTRL_PID" 2>/dev/null || true
    fi
  else
    ./gradlew :quic-quiche:stopNetworkControlServer || true
  fi
fi

# The test engine's adb link broke before any test APK was installed: said apart from a module that
# ran and reported nothing, with the capture the guard took at that moment.
# shellcheck source=scripts/adb-link-loss.sh
source "$(dirname "${BASH_SOURCE[0]}")/adb-link-loss.sh"
if lost_link=$(engine_lost_adb_link emulator-diagnostics/adb-journal.txt); then
  echo "::error title=Test engine lost its adb link (API ${API_LEVEL})::$(gh_escape "The test engine lost its adb link while collecting device info, before any install. No test ran; its device queries ended with status 255:
${lost_link}
Capture taken at that moment (server and emulator process state, device state, adb transport trace): emulator-diagnostics/adb-link-loss-*.txt (artifact android-test-reports-${API_LEVEL})")"
fi
# The link broke while a module's tests ran: the run's "failed to complete" and the app's "Process
# crashed" that follow are the engine uninstalling the APK after it lost the output stream.
if lost_run=$(instrumentation_lost_adb_link emulator-diagnostics/adb-journal.txt); then
  # A warning on a lane that the device's own log made green (above); an error on any other.
  lost_run_level=error
  if [ "$TEST_EXIT" = "0" ]; then lost_run_level=warning; fi
  echo "::${lost_run_level} title=adb link broke during the instrumented run (API ${API_LEVEL})::$(gh_escape "The adb link to the emulator broke while tests ran, ending the instrumentation's output stream with status 255:
${lost_run}
The engine then reported the run incomplete and uninstalled the test APK, which kills a test process that still runs: the incomplete run and the app crash are consequences of the lost link. A test that failed just before it is a failure of its own.
Capture taken at that moment (adb server, emulator and adbd processes, guest and host CPU pressure, adbd threads): emulator-diagnostics/adb-link-loss-*.txt (artifact android-test-reports-${API_LEVEL})")"
fi

# Every install the guard recorded, recovered or not.
for stall in emulator-diagnostics/install-stall-*.txt; do
  [ -e "$stall" ] || continue
  echo "::warning title=Test APK install stalled (API ${API_LEVEL})::$(gh_escape "$(grep -m1 '^apk: ' "$stall")
$(grep -m1 '^wchar ' "$stall")
$(grep -m1 '^=> the device received\|^all .* blocks match' "$stall")
$(grep -m1 '^RESULT: ' "$stall")
Capture: $stall (artifact install-stall-${API_LEVEL})")"
done

# The ring: written and pulled only for a run that failed or hung (a hang already collected it above;
# a second collect is a no-op), thrown away for a green one. The emulator is shut down below, so
# this is the last moment the device can be read.
if [ "$TEST_EXIT" != "0" ]; then
  perfetto_ring_collect "$API_LEVEL" "$PERFETTO_OUT_DIR"
else
  perfetto_ring_discard "$API_LEVEL"
fi

# Stop the streamer and let it flush before anything reads the file.
kill "$LOGCAT_PID" 2>/dev/null || true
wait "$LOGCAT_PID" 2>/dev/null || true

# What failed core tests wrote into the pulled additional test output under core-flight/: a .trace file per connection,
# the coroutine evidence, and the first failed tests' heap dumps, whose suspended coroutines are listed before the dumps
# are gzipped for the upload.
if [ "$TEST_EXIT" != "0" ]; then
  # shellcheck source=scripts/android-core-flight.sh
  source "$(dirname "${BASH_SOURCE[0]}")/android-core-flight.sh"
  # The plugin's pull can have been cut short by the lane's own stop; the device still has the whole directory.
  core_flight_repull_device build/outputs/connected_android_test_additional_output/repulled || true
  core_flight_gather . core-flight || true
  core_flight_analyze_heaps . core-flight "$API_LEVEL" || true
  core_flight_compress_heaps core-flight || true
fi

# A process that died is named from the logcat: its package, signal, thread, abort message and the test
# it had started last. One of ours dying fails the run even when every test reported a pass.
# shellcheck source=scripts/android-process-death.sh
source "$(dirname "${BASH_SOURCE[0]}")/android-process-death.sh"
if ! report_process_deaths "$LOGCAT_FILE" "$API_LEVEL" && [ "$TEST_EXIT" = "0" ]; then
  TEST_EXIT=1
fi

# Prove the transport on EVERY run, including green ones. The report is only READ on failure and
# the artifact is only uploaded on failure, so a streamer that silently captured nothing would go
# unnoticed until the next occurrence of the ~1-in-120 flake this lane exists to diagnose — burning
# the occurrence, which is the exact outcome this whole change is meant to prevent. A green run that
# prints 0 lines here says the transport is broken, immediately and for free.
#
# Guarded with `[ -s ]` rather than `$(wc -l <"$file" 2>/dev/null)`: under this script's
# `set -euo pipefail` a missing file makes the redirect fail, which fails the assignment and exits
# the script — turning a run whose tests PASSED red. That is the same class of bug as the `if` that
# broke run 31057524722, so it is spelled out instead of being rediscovered.
LOGCAT_LINES=0
if [ -s "$LOGCAT_FILE" ]; then
  LOGCAT_LINES=$(wc -l <"$LOGCAT_FILE" | tr -d ' ')
fi
LOGCAT_STREAM_ENDS=$(logcat_stream_ends "$LOGCAT_STREAM_RECORD")
echo "logcat capture (API ${API_LEVEL}): ${LOGCAT_LINES} lines -> ${LOGCAT_FILE}; the reader ended and was restarted ${LOGCAT_STREAM_ENDS} time(s)"
if [ "$LOGCAT_LINES" = "0" ]; then
  echo "::warning::logcat capture is EMPTY — the Android H3Loopback failure-diagnostics transport is broken"
fi
if [ "$LOGCAT_STREAM_ENDS" != "0" ]; then
  echo "::warning title=Logcat reader restarted (API ${API_LEVEL})::$(gh_escape "The streamed logcat's reader ended ${LOGCAT_STREAM_ENDS} time(s) and was resumed from its last line each time:
$(head -c 1500 "$LOGCAT_STREAM_RECORD")")"
fi

# Per-connection CPU of the core's concurrent echo test (CoreServerEchoTests prints it on pass and fail), inline so
# API levels compare from one run's job logs.
echo "=== core CPU per connection (API ${API_LEVEL}) ==="
grep -F "CORE-CPU" "$LOGCAT_FILE" || echo "(no CORE-CPU line)"
echo "=== end core CPU per connection ==="
# Per-test durations of the quiche suite, inline on every run (green too): the result XML is uploaded only on
# failure, and comparing API levels needs the time each test took, not just the step's wall clock.
echo "=== quiche suite per-test seconds, slowest 40 (API ${API_LEVEL}) ==="
for f in quic-quiche/build/outputs/androidTest-results/connected/debug/TEST-*.xml; do
  [ -f "$f" ] || continue
  awk '/<testcase / {
      name = $0; sub(/.* name="/, "", name); sub(/".*/, "", name)
      cls = $0; sub(/.* classname="/, "", cls); sub(/".*/, "", cls); sub(/.*\./, "", cls)
      t = $0; sub(/.* time="/, "", t); sub(/".*/, "", t)
      printf "%9.3f %s.%s\n", t, cls, name
    }' "$f"
done | sort -rn | awk '{ total += $1; if (NR <= 40) print } END { printf "%9.3f TOTAL (%d tests)\n", total, NR }'
echo "=== end quiche suite per-test seconds ==="
# The guest's clocksource and what the kernel logged about it: on an HPET clocksource (the API 28/29 images) every
# clock read traps to the host. Apps may not read it, so the script prints it.
echo "=== guest clocksource (API ${API_LEVEL}) ==="
timeout 20 adb shell "cat /sys/devices/system/clocksource/clocksource0/current_clocksource /sys/devices/system/clocksource/clocksource0/available_clocksource" || true
timeout 20 adb shell "dmesg 2>/dev/null | grep -iE 'clocksource|tsc' | tail -40" || true
echo "=== end guest clocksource ==="

if [ "$TEST_EXIT" != "0" ]; then
  # Inline in the job log too — a failure should be readable without downloading artifacts.
  echo "=== H3Loopback failure diagnostics (logcat, API ${API_LEVEL}) ==="
  grep -F "H3Loopback" "$LOGCAT_FILE" ||
    echo "(no H3Loopback report — the failing test was not AndroidHttp3LoopbackTest; see the uploaded logcat + test reports)"
  echo "=== end H3Loopback failure diagnostics ==="
fi

# The harness that did not come up fails the run after its tests have run, so they were not stopped by it.
if [ "${HARNESS_UP_FAILED:-0}" = 1 ] && [ "$TEST_EXIT" = "0" ]; then
  TEST_EXIT=1
fi

# EMULATOR SHUTDOWN, BOUNDED: scripts/emulator-shutdown.sh (shared with android-benchmark.sh).
bash scripts/emulator-shutdown.sh "$API_LEVEL" "$TEST_EXIT"

exit "$TEST_EXIT"
