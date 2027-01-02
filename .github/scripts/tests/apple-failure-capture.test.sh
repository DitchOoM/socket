#!/usr/bin/env bash
#
# Tests for apple-failure-capture.sh against REAL failures: a C program that segfaults (the crash
# reporter writes a real .ips), and one that hangs (a real `sample` of a live process). The
# platform-neutral half (the .ips parser, the marker window, hs_err collection, the watchdog's kill)
# also runs on the Linux runner that executes every .github/scripts test; the Darwin half skips
# itself there and says so. Optional simulator half: CAPTURE_TEST_SIMULATOR_UDID=<booted udid>.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
script="$here/../apple-failure-capture.sh"
pass=0
fail=0
ok() { echo "ok: $1"; pass=$((pass + 1)); }
bad() { echo "FAIL: $1"; [ -n "${2:-}" ] && printf '    %s\n' "$2"; fail=$((fail + 1)); }
expect() { # <name> <needle> <haystack>
  if grep -qF -- "$2" <<<"$3"; then ok "$1"; else bad "$1 — missing '$2'" "$(head -c 1500 <<<"$3")"; fi
}
refute() { # <name> <needle> <haystack>
  if grep -qF -- "$2" <<<"$3"; then bad "$1 — unexpected '$2'" "$(head -c 1500 <<<"$3")"; else ok "$1"; fi
}

work="$(mktemp -d)"
# Every wait in `collect` is bounded by the script's own inputs: the xctrace save wait, the recorders' last look at `stop`,
# the crash-report wait, `log show` and the stack dump. All of them with this file's settings add up to well under
# COLLECT_BOUND, so a collect still running then is a regression (a wait lost its bound) and must fail the run, not stall it.
COLLECT_BOUND=240
# Run a command for at most <secs> without a `timeout` binary (macOS has none); 124 when the bound cut it short.
run_bounded() {
  local secs="$1" pid killer rc
  shift
  "$@" &
  pid=$!
  ( sleep "$secs"; kill "$pid" 2>/dev/null; sleep 2; kill -9 "$pid" 2>/dev/null ) >/dev/null 2>&1 &
  killer=$!
  wait "$pid" 2>/dev/null
  rc=$?
  kill "$killer" 2>/dev/null
  wait "$killer" 2>/dev/null
  # 143/137: killed by the bound above (the command's own failures are small codes).
  { [ "$rc" = 143 ] || [ "$rc" = 137 ]; } && rc=124
  return "$rc"
}
bounded_collect() {
  local t0=$SECONDS rc
  run_bounded "$COLLECT_BOUND" "$script" collect "$@"
  rc=$?
  # Often called inside $(...), where `bad` could not count: leave a file for the end of the run.
  [ "$rc" = 124 ] && { echo "collect ran past its bound of ${COLLECT_BOUND}s ($((SECONDS - t0))s): a wait in the script has no deadline" >>"$work/collect-timeouts"; echo "collect timed out after ${COLLECT_BOUND}s"; }
  return "$rc"
}
cleanup() {
  [ -n "${HANG_PID:-}" ] && kill "$HANG_PID" 2>/dev/null
  # A run killed before its `collect` would leave the rings it started recording into a deleted directory.
  local rp d
  for d in "$work"/cap*; do
    [ -d "$d/ring" ] && touch "$d/ring/stop"
    for rp in "$d"/ring.pid "$d"/ring/loop-*.pid; do [ -f "$rp" ] && kill "$(cat "$rp")" 2>/dev/null; done
  done
  rm -rf "$work"
}
trap cleanup EXIT
# Names unique to this run: the watchdog kills by exact name and the tests must never touch a real
# test.kexe or Gradle worker that happens to be running on the same machine.
uniq="cp$$"
export CAPTURE_NATIVE_NAME="$uniq"
export CAPTURE_JVM_PATTERN="no-such-jvm-worker-$$"
# Search only this test's folders for JVM crash logs, never the machine's /tmp or $TMPDIR.
mkdir -p "$work/spill"
export CAPTURE_JVM_SPILL_DIRS="$work/spill"
export CAPTURE_KILL_PATTERNS="$CAPTURE_JVM_PATTERN"
export CAPTURE_CRASH_WAIT_SECONDS=3
export CAPTURE_LOG_SHOW_SECONDS=20
export CAPTURE_MINUTE_SECONDS=1 # a "minute" of the watchdog budget is one second here
diag="$work/DiagnosticReports"
mkdir -p "$diag"
export CAPTURE_DIAG_DIRS="$diag"
real_home="$HOME"
export HOME="$work/home" # keeps ~/Library/Logs/CoreSimulator lookups inside the sandbox
mkdir -p "$HOME"

# ── 1. the .ips parser: exception, faulting thread, image names ──────────────────────────────────
cat >"$work/fixture.ips" <<'EOF'
{"app_name":"test.kexe","timestamp":"2026-11-11 10:00:00.00 +0000","bug_type":"309"}
{"procName":"test.kexe","pid":4242,"captureTime":"2026-11-11 10:00:00.0000 +0000","exception":{"type":"EXC_BAD_ACCESS","signal":"SIGSEGV","subtype":"KERN_INVALID_ADDRESS at 0x0000000000000010"},"termination":{"namespace":"SIGNAL","indicator":"Segmentation fault: 11"},"faultingThread":1,"usedImages":[{"name":"test.kexe"},{"name":"libsystem_platform.dylib"}],"threads":[{"frames":[]},{"queue":"com.apple.network.connections","frames":[{"imageIndex":1,"imageOffset":1000},{"imageIndex":0,"symbol":"kfun:com.ditchoom.socket.AppleSystemChainTrustTests#evaluate","symbolLocation":88}]}]}
EOF
out="$("$script" summarize-ips "$work/fixture.ips" 2>&1)"
expect "ips: signal and exception type" "EXC_BAD_ACCESS SIGSEGV" "$out"
expect "ips: the faulting thread is the one printed" "crashed thread 1" "$out"
expect "ips: frames carry image names and symbols" "test.kexe                    kfun:com.ditchoom.socket.AppleSystemChainTrustTests#evaluate+88" "$out"
expect "ips: an unsymbolicated frame prints its offset" "0x3e8" "$out"
printf 'not json at all\n' >"$work/garbage.ips"
out="$("$script" summarize-ips "$work/garbage.ips" 2>&1)"
expect "ips: garbage is reported, not fatal" "could not parse" "$out"

# ── 2. the marker window: a report older than the marker is NOT collected ────────────────────────
touch -t 202001010000 "$diag/old.ips"
cp "$work/fixture.ips" "$diag/old.ips"
touch -t 202001010000 "$diag/old.ips"
"$script" start "$work/cap1" 0 0 >/dev/null
sleep 1
cp "$work/fixture.ips" "$diag/new.ips"
mkdir -p "$work/ws"
printf '# SIGSEGV (0xb) at pc=0x0000, pid=7, tid=8\n# Problematic frame:\n# C  [libquiche.so+0x10]\n' >"$work/ws/hs_err_pid7.log"
out="$(GITHUB_WORKSPACE="$work/ws" bounded_collect "$work/cap1" "$work/out1" 2>&1)"
[ -f "$work/out1/crash-reports/new.ips" ] && ok "collect: a report written after the marker is kept" || bad "collect: new.ips missing" "$out"
[ ! -e "$work/out1/crash-reports/old.ips" ] && ok "collect: a report older than the marker is left out" || bad "collect: old.ips leaked into the artifact"
expect "collect: the crashed thread is in the job log" "crashed thread 1" "$out"
[ -f "$work/out1/jvm/hs_err_pid7.log" ] && ok "collect: hs_err from the workspace is kept" || bad "collect: hs_err missing" "$out"
expect "collect: hs_err summary names the problematic frame" "Problematic frame" "$out"
[ -s "$work/out1/network-state.txt" ] && ok "collect: network state written" || bad "collect: no network-state.txt"
[ -s "$work/out1/MANIFEST.txt" ] && ok "collect: manifest written" || bad "collect: no manifest"

# A clean window (nothing crashed) says so and still succeeds.
"$script" start "$work/cap2" 0 0 >/dev/null
out="$(GITHUB_WORKSPACE="$work/empty" bounded_collect "$work/cap2" "$work/out2" 2>&1)"
rc=$?
expect "collect: no crash report is reported as such" "no crash report was written" "$out"
[ "$rc" -eq 0 ] && ok "collect: exit 0 when there is nothing to collect" || bad "collect: exit $rc"

# ── 3. the size cap drops logs, never crash reports ──────────────────────────────────────────────
"$script" start "$work/cap3" 0 0 >/dev/null
sleep 1
cp "$work/fixture.ips" "$diag/new3.ips"
mkdir -p "$work/out3/logs"
head -c 3000000 /dev/urandom >"$work/out3/logs/big.bin"
out="$(CAPTURE_TOTAL_CAP_KB=500 GITHUB_WORKSPACE="$work/empty" bounded_collect "$work/cap3" "$work/out3" 2>&1)"
[ ! -e "$work/out3/logs/big.bin" ] && [ -f "$work/out3/crash-reports/new3.ips" ] && ok "cap: over the total cap the biggest log goes, the crash report stays" || bad "cap: wrong file dropped" "$out"

# ── 3b. only OUR processes' reports are errors; OS noise is listed, kept, and does not fail ─────
"$script" start "$work/cap3b" 0 0 >/dev/null
sleep 1
printf 'noise\n' >"$diag/healthd-2026-11-19-101010.diag"
out="$(GITHUB_STEP_SUMMARY="$work/summary3b" GITHUB_WORKSPACE="$work/empty" bounded_collect "$work/cap3b" "$work/out3b" 2>&1)"
case "$out" in *"::error title=Crash report"*) bad "ours-only: healthd.diag failed the capture" "$out" ;; *) ok "ours-only: a healthd report is not an error" ;; esac
expect "ours-only: healthd is announced as informational" "::notice title=Other reports" "$out"
expect "ours-only: healthd is in the job summary" "healthd-2026-11-19-101010.diag" "$(cat "$work/summary3b" 2>/dev/null)"
[ -f "$work/out3b/crash-reports/healthd-2026-11-19-101010.diag" ] && ok "ours-only: the other report is still uploaded" || bad "ours-only: healthd report not in bundle"
"$script" start "$work/cap3c" 0 0 >/dev/null
sleep 1
printf 'noise\n' >"$diag/healthd-2026-11-19-101011.diag"
printf 'ours\n' >"$diag/test.kexe-2026-11-19-101012.ips"
out="$(GITHUB_STEP_SUMMARY="$work/summary3c" GITHUB_WORKSPACE="$work/empty" bounded_collect "$work/cap3c" "$work/out3c" 2>&1)"
expect "ours-only: a test.kexe report is an error" "::error title=Crash report::1 crash/hang report(s) written during this job: test.kexe-2026-11-19-101012.ips" "$out"
rm -f "$diag"/healthd-* "$diag"/test.kexe-*

# ── 4. the hang watchdog: stacks first, then (kill=1) the process ends ───────────────────────────
if command -v cc >/dev/null 2>&1; then
  mkdir -p "$work/bin"
  printf '#include <unistd.h>\nvoid spin_here(void){sleep(300);}\nint main(void){spin_here();return 0;}\n' >"$work/hang.c"
  cc -g -o "$work/bin/$uniq" "$work/hang.c" 2>/dev/null
fi
if [ -x "$work/bin/$uniq" ]; then
  "$work/bin/$uniq" &
  HANG_PID=$!
  sleep 1
  "$script" start "$work/cap4" 3 1 >/dev/null
  # budget = 3 s; allow the 10 s poll plus the stack dump
  for _ in $(seq 1 40); do [ -e "$work/cap4/watchdog-fired" ] && break; sleep 1; done
  [ -e "$work/cap4/watchdog-fired" ] && ok "watchdog: fired at its budget while the process was alive" || bad "watchdog: never fired" "$(cat "$work/cap4/watchdog.log" 2>/dev/null)"
  sleep 1
  if kill -0 "$HANG_PID" 2>/dev/null; then bad "watchdog: kill=1 left the process running"; else ok "watchdog: kill=1 ended the hung process after the dump"; fi
  HANG_PID=""
  out="$(bounded_collect "$work/cap4" "$work/out4" 2>&1)"
  if [ "$(uname -s)" = Darwin ]; then
    sample_file="$(ls "$work"/out4/hang/sample-"$uniq"-*.txt 2>/dev/null | head -1)"
    [ -n "$sample_file" ] && ok "hang: a sample of the live process was captured" || bad "hang: no sample file" "$out"
    expect "hang: the stuck frame is named in the sample" "spin_here" "$(cat "$sample_file" 2>/dev/null)"
    expect "hang: the call graph is printed in the job log" "spin_here" "$out"
  else
    echo "skip: sample/spindump halves need macOS (uname: $(uname -s))"
  fi
  # kill=0: the watchdog must dump and leave the process alone (the JVM lanes' step timeout kills).
  "$work/bin/$uniq" &
  HANG_PID=$!
  sleep 1
  "$script" start "$work/cap5" 2 0 >/dev/null
  for _ in $(seq 1 40); do [ -e "$work/cap5/watchdog-fired" ] && break; sleep 1; done
  if [ -e "$work/cap5/watchdog-fired" ] && kill -0 "$HANG_PID" 2>/dev/null; then ok "watchdog: kill=0 dumps and leaves the process alone"; else bad "watchdog: kill=0 misbehaved"; fi
  # A later test step of the same job: the watchdog above already fired, so its step's hang would meet a spent watchdog. A re-armed
  # one counts from the re-arm, keeps the earlier stacks apart, and its own firing is the verdict collect words.
  [ -d "$work/cap5/hang" ] && ok "rearm: the first watchdog's stacks exist before the re-arm" || bad "rearm: no stacks from the first watchdog"
  "$script" rearm "$work/cap5" 2 0 >/dev/null
  [ -d "$work/cap5/hang-earlier" ] && [ ! -d "$work/cap5/hang" ] && ok "rearm: the earlier stacks are kept apart, the next watchdog starts clean" || bad "rearm: the earlier stacks were not moved"
  [ ! -e "$work/cap5/watchdog-fired" ] && ok "rearm: the spent watchdog no longer stands for the new one" || bad "rearm: watchdog-fired survived the re-arm"
  for _ in $(seq 1 40); do [ -e "$work/cap5/watchdog-fired" ] && break; sleep 1; done
  if [ -e "$work/cap5/watchdog-fired" ] && [ -d "$work/cap5/hang" ]; then ok "rearm: the new watchdog fired at its own budget with stacks of its own"; else bad "rearm: the new watchdog never fired" "$(cat "$work/cap5/watchdog.log" 2>/dev/null)"; fi
  bounded_collect "$work/cap5" "$work/out5" >/dev/null 2>&1
  [ -d "$work/out5/hang-earlier" ] && [ -d "$work/out5/hang" ] && ok "rearm: collect keeps both rounds of stacks" || bad "rearm: collect lost a round of stacks" "$(ls "$work/out5" 2>/dev/null)"
  "$script" rearm "$work/no-such-capture" 1 0 >/dev/null 2>&1 && ok "rearm: with no capture started it does nothing and does not fail" || bad "rearm: failed with no capture"
  kill "$HANG_PID" 2>/dev/null
  wait "$HANG_PID" 2>/dev/null
  HANG_PID=""
  # No live process at the budget: nothing to dump, nothing to kill.
  "$script" start "$work/cap6" 1 1 >/dev/null
  sleep 14
  [ ! -e "$work/cap6/watchdog-fired" ] && grep -q "no test process alive" "$work/cap6/watchdog.log" && ok "watchdog: idle at the budget does nothing" || bad "watchdog: fired with nothing to dump" "$(cat "$work/cap6/watchdog.log" 2>/dev/null)"

  # ── silence instead of a clock (job 158031824246: a 20-minute clock ended a step whose tests were passing) ──
  export CAPTURE_QUIET_POLL=1
  quiet_start() { "$script" start "$work/$1" 0 1 none "$2" "$work/$1.log" >/dev/null; } # <name> <quiet, in seconds here>
  live() { "$work/bin/$uniq" & HANG_PID=$!; }
  end_live() { kill "$HANG_PID" 2>/dev/null; wait "$HANG_PID" 2>/dev/null; HANG_PID=""; }
  # A step that goes on talking for four times the limit is left alone.
  : >"$work/q1.log"; live; quiet_start q1 5
  for n in $(seq 1 20); do echo "TEST SUCCESS a.A.t$n (1ms)" >>"$work/q1.log"; sleep 1; done
  if [ ! -e "$work/q1/watchdog-fired" ] && kill -0 "$HANG_PID" 2>/dev/null; then ok "silence: a step that keeps printing is not ended, however long it takes"; else bad "silence: a talking step was ended" "$(cat "$work/q1/watchdog.log" 2>/dev/null)"; fi
  # The same step falls silent: sampled, ended, named.
  for _ in $(seq 1 60); do kill -0 "$HANG_PID" 2>/dev/null || break; sleep 1; done
  if kill -0 "$HANG_PID" 2>/dev/null; then bad "silence: a silent step was not ended" "$(cat "$work/q1/watchdog.log" 2>/dev/null)"; else ok "silence: the same step is ended once it prints nothing"; fi
  q1pid=$HANG_PID; end_live
  out="$(bounded_collect "$work/q1" "$work/outq1" 2>&1)"
  expect "silence: what was stopped is named" "::error title=Stopped by our hang watchdog::apple-failure-capture.sh stopped $work/bin/$uniq (pid $q1pid): the step had printed nothing for " "$out"
  expect "silence: with the limit and the last line" "s (the limit is 5 s); its last line: TEST SUCCESS a.A.t20 (1ms)" "$out"
  # No log: the step's output is not where the watchdog looks, so its silence says nothing.
  live; quiet_start q2 3; sleep 9
  if [ ! -e "$work/q2/watchdog-fired" ] && kill -0 "$HANG_PID" 2>/dev/null; then ok "silence: without the step's log nothing is ended"; else bad "silence: ended without a log"; fi
  touch "$work/q2/stop"; end_live
  # An old log (a link before it, or another module's tests) does not count against a test process that has just started.
  : >"$work/q3.log"; touch -t 202001010000 "$work/q3.log"; quiet_start q3 6; sleep 8; live; sleep 3
  if [ ! -e "$work/q3/watchdog-fired" ] && kill -0 "$HANG_PID" 2>/dev/null; then ok "silence: it counts from the start of the test process, not from an older line"; else bad "silence: a process that had just started was ended"; fi
  touch "$work/q3/stop"; end_live
  if [ "$(uname -s)" = Darwin ]; then # the stacks take seconds only where `sample` runs
    # The step goes on while its stacks are taken: it was slow, so it is left alone, and it is still watched afterwards.
    : >"$work/q4.log"; live; quiet_start q4 4
    for _ in $(seq 1 40); do [ -s "$work/q4/watchdog.log" ] && break; sleep 0.2; done
    for _ in $(seq 1 60); do echo "TEST START a.A.slow" >>"$work/q4.log"; [ -e "$work/q4/watchdog-quiet" ] && break; sleep 0.5; done
    if kill -0 "$HANG_PID" 2>/dev/null && grep -q "nothing stopped" "$work/q4/watchdog.log"; then ok "silence: a step that goes on during the evidence is not ended"; else bad "silence: ended although it went on" "$(tail -3 "$work/q4/watchdog.log")"; fi
    for _ in $(seq 1 60); do kill -0 "$HANG_PID" 2>/dev/null || break; sleep 1; done
    if kill -0 "$HANG_PID" 2>/dev/null; then bad "silence: it was not watched any more after that"; else ok "silence: and is still ended if it falls silent for good"; fi
    touch "$work/q4/stop"; end_live
  fi
  unset CAPTURE_QUIET_POLL
else
  echo "skip: no C compiler for the hang half"
fi

# ── 5. a REAL crash: the segfault's own .ips from the system crash reporter (macOS) ──────────────
if [ "$(uname -s)" = Darwin ] && command -v cc >/dev/null 2>&1; then
  printf 'int main(void){volatile int *p = 0; *p = 1; return 0;}\n' >"$work/crash.c"
  # The executable name is unique per run: macOS stops writing reports for a name that has crashed
  # repeatedly (this Mac: a binary called plain "crash" got NO .ips from any run once ~25 of them sat
  # in DiagnosticReports, while a fresh name was reported within 1-2 s every time, loaded or not).
  crash_bin="crash$uniq"
  cc -g -o "$work/$crash_bin" "$work/crash.c"
  export CAPTURE_DIAG_DIRS="$real_home/Library/Logs/DiagnosticReports:/Library/Logs/DiagnosticReports"
  export CAPTURE_CRASH_WAIT_SECONDS=30 # a loaded Mac writes the report seconds after the death
  "$script" start "$work/cap7" 0 0 >/dev/null
  sleep 1
  "$work/$crash_bin" 2>/dev/null
  # Ground truth independent of the script under test: did the system write a report at all?
  for _ in $(seq 1 30); do
    ls "$real_home"/Library/Logs/DiagnosticReports/"$crash_bin"-*.ips >/dev/null 2>&1 && break
    sleep 1
  done
  if ls "$real_home"/Library/Logs/DiagnosticReports/"$crash_bin"-*.ips >/dev/null 2>&1; then
    out="$(bounded_collect "$work/cap7" "$work/out7" 2>&1)"
    expect "real crash: the segfault is found and its signal printed" "EXC_BAD_ACCESS SIGSEGV" "$out"
    if grep -Eq "^ +[0-9]+ +$crash_bin +main\+" <<<"$out"; then ok "real crash: the faulting frame is main in the crashed binary"; else bad "real crash: no '$crash_bin main' frame" "$(head -c 1500 <<<"$out")"; fi
    ls "$work"/out7/crash-reports/"$crash_bin"-*.ips >/dev/null 2>&1 && ok "real crash: the .ips is in the artifact" || bad "real crash: no .ips copied"
  else
    echo "skip: real-crash half: macOS wrote no report for $crash_bin within 30 s (load $(uptime | sed 's/.*averages: //'), $(ls "$real_home"/Library/Logs/DiagnosticReports | grep -c '\.ips$') .ips present); the system reporter declined, not the capture script"
  fi
  # Back to the sandbox for the rest: the later sections have nothing to wait 30 s for (a collect with no report waits
  # CAPTURE_CRASH_WAIT_SECONDS), and on a Mac the whole script ran for more than ten minutes.
  export CAPTURE_DIAG_DIRS="$diag"
  export CAPTURE_CRASH_WAIT_SECONDS=3
else
  echo "skip: the real-crash half needs macOS and a C compiler"
fi

# ── 6. a booted simulator, when the caller provides one ──────────────────────────────────────────
if [ -n "${CAPTURE_TEST_SIMULATOR_UDID:-}" ] && [ "$(uname -s)" = Darwin ]; then
  udid="$CAPTURE_TEST_SIMULATOR_UDID"
  export CAPTURE_DIAG_DIRS="$real_home/Library/Logs/DiagnosticReports"
  export HOME="$real_home"
  "$script" start "$work/cap8" 0 0 >/dev/null
  sleep 1
  sdk="$(xcrun --sdk iphonesimulator --show-sdk-path)"
  xcrun --sdk iphonesimulator cc -arch arm64 -isysroot "$sdk" -mios-simulator-version-min=16.0 -g -o "$work/crash-sim" "$work/crash.c"
  xcrun simctl spawn "$udid" "$work/crash-sim" >/dev/null 2>&1
  out="$(bounded_collect "$work/cap8" "$work/out8" "$udid" 2>&1)"
  expect "simulator: a crash inside the simulator lands in the HOST's DiagnosticReports" "crashed thread 0" "$out"
  [ -s "$work/out8/logs/unified-log-simulator.txt.gz" ] && ok "simulator: 'simctl spawn log show' returned the simulator's own log" || bad "simulator: no simulator log"
else
  echo "skip: no CAPTURE_TEST_SIMULATOR_UDID (simulator half)"
fi

# ── 7. the timeline ring: `sample` snapshots and Time Profiler recordings of a live test binary ──
# (macOS only: `sample` and `xctrace` are Apple tools). The binary burns CPU in a named frame so a
# snapshot has something to name.
if [ "$(uname -s)" = Darwin ] && command -v cc >/dev/null 2>&1; then
  printf '#include <unistd.h>\nvolatile unsigned long x;\nvoid burn_in_the_ring_test(void){for(;;)x++;}\nint main(void){burn_in_the_ring_test();return 0;}\n' >"$work/burn.c"
  cc -g -O0 -o "$work/bin/$uniq" "$work/burn.c" 2>/dev/null
  # No failure file anywhere unless a case plants one: the checkout's own build/core-flight must not freeze the ring.
  mkdir -p "$work/no-flights"
  export CAPTURE_RING_SAMPLE_INTERVAL=1 CAPTURE_RING_SAMPLE_KEEP=3 CAPTURE_FLIGHT_ROOT="$work/no-flights"
  "$work/bin/$uniq" &
  HANG_PID=$!
  "$script" start "$work/cap9" 0 0 sample >/dev/null
  sleep 14
  out="$(bounded_collect "$work/cap9" "$work/out9" 2>&1)"
  n=$(ls "$work"/out9/ring/pid-*-sample-*.txt.gz 2>/dev/null | wc -l | tr -d ' ')
  [ "$n" -gt 0 ] && [ "$n" -le 3 ] && ok "ring/sample: only the newest $n of many snapshots are kept (ring of 3)" || bad "ring/sample: $n snapshots" "$out"
  expect "ring/sample: a snapshot names the burning frame" "burn_in_the_ring_test" "$(gunzip -c "$(ls "$work"/out9/ring/pid-*-sample-*.txt.gz | head -1)" 2>/dev/null)"
  # Each snapshot comes with its threads' states, and the ticks log beside them.
  all=$(ls "$work"/out9/ring/*.gz 2>/dev/null | wc -l | tr -d ' ')
  expect "ring/sample: the log says how much was kept" "ring: $all file(s)" "$out"
  [ -n "$(ls "$work"/out9/ring/pid-*-threads-*.txt.gz 2>/dev/null)" ] && ok "ring/sample: threads' states kept beside the snapshots" || bad "ring/sample: no threads file"
  [ -s "$work/out9/ring/README.txt" ] && ok "ring/sample: README written" || bad "ring/sample: no README"
  # The machine's own line, taken by a loop apart from the snapshots: pressure, swap, free and compressed pages, load, and its duration.
  m="$(gunzip -c "$work"/out9/ring/ring-machine.log.gz 2>/dev/null)"
  expect "ring/machine: a line names the memory pressure" "pressure=" "$m"
  expect "ring/machine: a line names swap in use" "swapused=" "$m"
  expect "ring/machine: a line names free and compressed pages" "compressed=" "$m"
  expect "ring/machine: a line names the paging counters" "swapouts=" "$m"
  expect "ring/machine: a line names the load" "load=" "$m"
  expect "ring/machine: a line names the busiest processes" "top=" "$m"
  expect "ring/machine: a line says how long it took" "took=" "$m"
  [ "$(printf '%s\n' "$m" | grep -c took=)" -ge 3 ] && ok "ring/machine: a line each interval, not one per snapshot of a held process" || bad "ring/machine: too few lines" "$m"
  kill "$HANG_PID" 2>/dev/null; wait "$HANG_PID" 2>/dev/null; HANG_PID=""
  # A failed test's failure file freezes the window before it: those snapshots survive the ring rolling on after it,
  # each with its threads' states and the ticks log, and a later failure past RING_FREEZE_KEEP is only logged.
  mkdir -p "$work/ws/mod/build/core-flight/SomeTests"
  "$work/bin/$uniq" &
  HANG_PID=$!
  CAPTURE_FLIGHT_ROOT="$work/ws" CAPTURE_RING_FREEZE_KEEP=1 "$script" start "$work/cap9f" 0 0 sample >/dev/null
  sleep 5
  echo "planted" >"$work/ws/mod/build/core-flight/SomeTests/stalls.failure.txt"
  sleep 3
  echo "planted" >"$work/ws/mod/build/core-flight/SomeTests/later.failure.txt"
  sleep 8
  out="$(bounded_collect "$work/cap9f" "$work/out9f" 2>&1)"
  frozen=$(ls "$work"/out9f/ring/pid-*-frozen-01-stalls-sample-*.txt.gz 2>/dev/null | wc -l | tr -d ' ')
  [ "$frozen" -gt 0 ] && ok "ring/freeze: $frozen snapshot(s) from before the failure are kept apart" || bad "ring/freeze: nothing frozen" "$(ls "$work"/out9f/ring 2>&1)"
  expect "ring/freeze: the frozen window says which failure" "stalls.failure.txt" "$(gunzip -c "$work"/out9f/ring/pid-*-frozen-01-stalls-FROZEN.txt.gz 2>/dev/null)"
  expect "ring/freeze: each snapshot keeps its threads' states" "STATE" "$(gunzip -c "$(ls "$work"/out9f/ring/pid-*-frozen-01-stalls-threads-*.txt.gz | head -1)" 2>/dev/null | tr '[:lower:]' '[:upper:]')"
  [ -n "$(ls "$work"/out9f/ring/pid-*-frozen-01-stalls-ticks.log.gz 2>/dev/null)" ] && ok "ring/freeze: the ticks log is frozen too" || bad "ring/freeze: no ticks log"
  [ -z "$(ls "$work"/out9f/ring/pid-*-frozen-02-* 2>/dev/null)" ] && ok "ring/freeze: no more than RING_FREEZE_KEEP windows" || bad "ring/freeze: a second window was frozen"
  kill "$HANG_PID" 2>/dev/null; wait "$HANG_PID" 2>/dev/null; HANG_PID=""
  # cap: nothing fits under 1 byte, and the log says so
  "$work/bin/$uniq" &
  HANG_PID=$!
  "$script" start "$work/cap10" 0 0 sample >/dev/null
  sleep 8
  out="$(CAPTURE_RING_CAP_BYTES=1 bounded_collect "$work/cap10" "$work/out10" 2>&1)"
  expect "ring/cap: dropped files are named in the log" "TRUNCATED" "$out"
  kill "$HANG_PID" 2>/dev/null; wait "$HANG_PID" 2>/dev/null; HANG_PID=""
  # A `sample` that takes too long is cut short and is the last: it holds its target, which fails the test it watches.
  mkdir -p "$work/slowbin"
  printf '#!/bin/sh\necho x >>"%s"\nexec sleep 30\n' "$work/slow-samples" >"$work/slowbin/sample"
  chmod +x "$work/slowbin/sample"
  "$work/bin/$uniq" & HANG_PID=$!
  PATH="$work/slowbin:$PATH" CAPTURE_RING_SAMPLE_HOLD=2 CAPTURE_RING_SAMPLE_INTERVAL=1 "$script" start "$work/cap9s" 0 0 sample >/dev/null
  sleep 12
  out="$(bounded_collect "$work/cap9s" "$work/out9s" 2>&1)"
  kill "$HANG_PID" 2>/dev/null; HANG_PID=""
  n=$(wc -l <"$work/slow-samples" 2>/dev/null | tr -d " ")
  [ "$n" = 1 ] && ok "ring/slow: a process whose snapshot ran over is not sampled again" || bad "ring/slow: ${n:-0} samples of a slow process"
  expect "ring/slow: the ticks say why the stacks stop" "no more stacks" "$(gunzip -c "$work"/out9s/ring/pid-*-ticks.log.gz 2>/dev/null)"
  n=$(ls "$work"/out9s/ring/pid-*-threads-*.txt.gz 2>/dev/null | wc -l | tr -d " ")
  [ "$n" -gt 2 ] && ok "ring/slow: threads' states go on ($n)" || bad "ring/slow: $n threads files"


  # A ring whose directory is gone (its run was killed before `collect`, the workspace was cleaned) ends by itself: an
  # orphan of this kind once ran for three days. Bound: its two-second look plus one interval plus a probe/snapshot hold.
  "$work/bin/$uniq" & HANG_PID=$!
  CAPTURE_RING_SAMPLE_INTERVAL=1 "$script" start "$work/cap14" 0 0 sample >/dev/null
  rp="$(cat "$work/cap14/ring.pid")"
  sleep 4
  rm -rf "$work/cap14"
  t0=$SECONDS
  while kill -0 "$rp" 2>/dev/null && [ $((SECONDS - t0)) -lt 30 ]; do sleep 1; done
  if kill -0 "$rp" 2>/dev/null; then bad "ring/orphan: the ring is still looping 30 s after its directory was removed"; kill "$rp" 2>/dev/null; else ok "ring/orphan: a ring whose directory is gone ends by itself ($((SECONDS - t0)) s)"; fi
  kill "$HANG_PID" 2>/dev/null; wait "$HANG_PID" 2>/dev/null; HANG_PID=""

  # no ring requested: nothing recorded, nothing uploaded
  "$script" start "$work/cap11" 0 0 >/dev/null
  out="$(bounded_collect "$work/cap11" "$work/out11" 2>&1)"
  [ ! -d "$work/out11/ring" ] && ok "ring/none: a lane without a ring uploads no ring" || bad "ring/none: a ring directory appeared"
  # Another job's (or another copy of this test's) xctrace recording on the same Mac is neither waited for nor killed by our collect.
  ( exec -a "xctrace record --template Time Profiler foreign-$uniq" sleep 120 ) &
  FOREIGN_PID=$!
  sleep 1
  "$script" start "$work/cap13" 0 0 sample >/dev/null
  t0=$SECONDS
  CAPTURE_RING_XCTRACE_SAVE_WAIT=60 bounded_collect "$work/cap13" "$work/out13" >/dev/null 2>&1
  if kill -0 "$FOREIGN_PID" 2>/dev/null && [ $((SECONDS - t0)) -lt 40 ]; then ok "ring/foreign: another job's xctrace recording is left running and not waited for"; else bad "ring/foreign: our collect waited for or killed a recording that is not ours ($((SECONDS - t0)) s)"; fi
  kill "$FOREIGN_PID" 2>/dev/null; wait "$FOREIGN_PID" 2>/dev/null
  # Time Profiler, when this machine lets xctrace attach (it may need a developer-tools authorisation)
  "$work/bin/$uniq" &
  HANG_PID=$!
  CAPTURE_RING_XCTRACE_WINDOW=6 "$script" start "$work/cap12" 0 0 xctrace >/dev/null
  # Until a window has been saved (not a fixed sleep: a loaded Mac attaches and saves slowly), at most 90 s.
  for _ in $(seq 1 90); do ls -d "$work"/cap12/ring/pid-*/xctrace-*.trace/Trace1.run >/dev/null 2>&1 && break; sleep 1; done
  out="$(CAPTURE_RING_XCTRACE_WINDOW=6 bounded_collect "$work/cap12" "$work/out12" 2>&1)"
  if ls "$work"/out12/ring/ 2>/dev/null | grep -q 'xctrace-.*\.tar\.\|xctrace-.*\.tgz'; then
    ok "ring/xctrace: a Time Profiler recording of the live process is compressed into the artifact"
    t="$(ls "$work"/out12/ring/pid-*-xctrace-*.tar.* | head -1)"
    mkdir -p "$work/unpack"
    case "$t" in *.zst) zstd -dc "$t" | tar -xf - -C "$work/unpack" ;; *) tar -xzf "$t" -C "$work/unpack" ;; esac
    tr_dir="$(ls -d "$work"/unpack/*.trace | head -1)"
    prof="$(xcrun xctrace export --input "$tr_dir" --xpath '/trace-toc/run[@number="1"]/data/table[@schema="time-profile"]' 2>/dev/null)"
    if [ "$(grep -c '<row' <<<"$prof")" -eq 0 ]; then
      # xctrace itself failed to attach ("Recording failed with errors": the kperf counters are one per machine, "could not lock kperf" when another xctrace session, a sibling job or test run, holds them) and saved a trace with no
      # samples: that is the tool, not the capture, and the log of the attempt is printed with the reason.
      echo "skip: xctrace saved a recording with no samples: $(tr '\n' ' ' <"$(ls "$work"/cap12/ring/pid-*/"$(basename "$tr_dir" .trace)".log 2>/dev/null | head -1)" 2>/dev/null | head -c 600)"
    else
      expect "ring/xctrace: the recording shows the burning frame" "burn_in_the_ring_test" "$(grep -o 'burn_in_the_ring_test' <<<"$prof" | head -1)"
      if ! grep -q 'burn_in_the_ring_test' <<<"$prof"; then
        # What the recording holds instead: which processes and functions, and the recording itself, so that one miss is enough to explain it.
        kept="${RUNNER_TEMP:-${TMPDIR:-/tmp}}/xctrace-without-the-frame-$$"
        mkdir -p "$kept" && cp "$t" "$work"/cap12/ring/pid-*/*.log "$kept/" 2>/dev/null
        printf '%s\n' "$prof" >"$kept/time-profile.xml"
        echo "evidence: $(grep -c '<row' <<<"$prof") samples; the recording, its log and the exported table are in $kept"
        echo "evidence: processes: $(grep -oE '<process id="[0-9]+" fmt="[^"]*"' <<<"$prof" | sed 's/.*fmt="//; s/"$//' | sort -u | tr '\n' ';' | head -c 600)"
        echo "evidence: functions: $(grep -oE '<frame id="[0-9]+" name="[^"]*"' <<<"$prof" | sed 's/.*name="//; s/"$//' | sort | uniq -c | sort -rn | head -25 | tr -s ' ' | tr '\n' ';' | head -c 1500)"
      fi
    fi
  else
    echo "skip: xctrace could not record on this machine: $(cat "$work"/cap12/ring/pid-*/*.log 2>/dev/null | tail -2 | tr '\n' ' ')"
  fi
  kill "$HANG_PID" 2>/dev/null; wait "$HANG_PID" 2>/dev/null; HANG_PID=""
else
  echo "skip: the ring half needs macOS and a C compiler"
fi

# ── 13. the budget message: tests still progressing vs a test that never ended ────────────────────
progress="$here/../gradle-test-progress.py"
if command -v python3 >/dev/null 2>&1; then
  mk() { # <file> <epoch-of-last-line> <lines...>: stamps each line 1 s apart, the last at <epoch>
    local f="$1" end="$2" n i; shift 2; n=$#; i=0; : >"$f"
    for l in "$@"; do
      printf '%s %s\n' "$(date -u -r $((end - n + 1 + i)) '+%Y-%m-%dT%H:%M:%S.000Z' 2>/dev/null || date -u -d "@$((end - n + 1 + i))" '+%Y-%m-%dT%H:%M:%S.000Z')" "$l" >>"$f"
      i=$((i + 1))
    done
  }
  now="$(date +%s)"
  mk "$work/prog-run.log" $((now - 21)) "TEST SUCCESS a.A.one (5ms)" "TEST START a.A.two" "TEST SUCCESS a.A.two (7ms)" "TEST START a.A.three"
  mk "$work/prog-stuck.log" $((now - 600)) "TEST SUCCESS a.A.one (5ms)" "TEST START a.A.two" "TEST START a.A.three" "TEST SUCCESS a.A.three (9ms)"
  out="$(python3 -I "$progress" last "$work/prog-run.log" --now "$now")"
  expect "progress: a test started 21 s ago is progressing, naming it" "state=progressing age=21 last=START a.A.three unfinished=a.A.three" "$out"
  out="$(python3 -I "$progress" last "$work/prog-stuck.log" --now "$now")"
  expect "progress: 600 s of silence is silent, naming the test that never ended" "state=silent age=600 last=SUCCESS a.A.three unfinished=a.A.two" "$out"
  printf 'no events here\n2026-11-22T16:00:00.000Z Starting a Gradle Daemon\n' >"$work/prog-none.log"
  out="$(python3 -I "$progress" last "$work/prog-none.log")"
  expect "progress: no test line is reported as none (no match is not an error)" "state=none" "$out"
  out="$(printf 'TEST START x.Y.z\nTEST SUCCESS x.Y.z (1ms)\n' | python3 -I "$progress" stamp "$work/stamped.log")"
  expect "progress/stamp: stdin reaches stdout unchanged" "TEST START x.Y.z" "$out"
  out="$(python3 -I "$progress" last "$work/stamped.log")"
  expect "progress/stamp: the stamped copy is readable by last" "state=progressing" "$out"

  # through collect: a fired watchdog is worded by what the stamped log says
  for kind in run stuck; do
    mkdir -p "$work/cap13$kind"
    : >"$work/cap13$kind/marker"; date +%s >"$work/cap13$kind/start.epoch"; echo "kill=1 budget=15" >"$work/cap13$kind/watchdog-fired"
    out="$(CAPTURE_TEST_PROGRESS_LOG="$work/prog-$kind.log" bounded_collect "$work/cap13$kind" "$work/out13$kind" 2>&1)"
    case "$kind" in
      run) expect "budget message: progressing says it is the budget, not a hang" "::error title=Out of time, tests progressing::" "$out" ;;
      stuck) expect "budget message: silence keeps the hang title with the age and the stuck test" "no test started or finished for 6" "$out"
             expect "budget message: the stuck test is named" "unfinished test: a.A.two" "$out" ;;
    esac
  done
  # A lane whose watchdog only dumps (kill=0) went on past its budget and ended on its own: run 47740678716's macOS
  # JVM lanes failed on their tests at 18 min of a 15 min budget, and the error blamed the budget.
  mkdir -p "$work/cap13advisory"; : >"$work/cap13advisory/marker"; date +%s >"$work/cap13advisory/start.epoch"; echo "kill=0 budget=15" >"$work/cap13advisory/watchdog-fired"
  out="$(CAPTURE_TEST_PROGRESS_LOG="$work/prog-run.log" bounded_collect "$work/cap13advisory" "$work/out13advisory" 2>&1)"
  expect "budget message: a watchdog that does not kill says the step ended on its own" "::warning title=Past the watchdog budget::tests were still running normally when the 15 min budget passed; this lane's watchdog does not end the step, so the step ended on its own" "$out"
  refute "budget message: a watchdog that does not kill never blames the budget" "Out of time" "$out"
  # Run 51134408944, macOS FFM: the first test step's log was old because its step had ended; the second step's tests were running.
  mkdir -p "$work/two/cap13two"; : >"$work/two/cap13two/marker"; date +%s >"$work/two/cap13two/start.epoch"; echo "kill=0 budget=15" >"$work/two/cap13two/watchdog-fired"
  cp "$work/prog-stuck.log" "$work/two/gradle-test-step.log"; touch -t 202001010000 "$work/two/gradle-test-step.log"; cp "$work/prog-run.log" "$work/two/gradle-root-test-step.log"
  out="$(bounded_collect "$work/two/cap13two" "$work/two/out" 2>&1)"
  expect "budget message: the running step's log is read, not an earlier step's" "::warning title=Past the watchdog budget::tests were still running normally" "$out"
  mkdir -p "$work/cap13quiet"; : >"$work/cap13quiet/marker"; date +%s >"$work/cap13quiet/start.epoch"; echo "kill=0 budget=15" >"$work/cap13quiet/watchdog-fired"
  out="$(CAPTURE_TEST_PROGRESS_LOG="$work/prog-stuck.log" bounded_collect "$work/cap13quiet" "$work/out13quiet" 2>&1)"
  expect "budget message: a silent step whose watchdog stops nothing is a warning" "::warning title=Quiet at the watchdog budget::" "$out"
  refute "budget message: and it does not claim that anything was stopped" "Stopped by our hang watchdog" "$out"
  mkdir -p "$work/cap13plain"; : >"$work/cap13plain/marker"; date +%s >"$work/cap13plain/start.epoch"; echo "kill=1 budget=15" >"$work/cap13plain/watchdog-fired"
  out="$(CAPTURE_TEST_PROGRESS_LOG="$work/does-not-exist.log" bounded_collect "$work/cap13plain" "$work/out13plain" 2>&1)"
  expect "budget message: a job with no stamped log keeps the plain hang message" "::error title=Stopped by our hang watchdog::a test process was still running at the budget; its stacks are in" "$out"
else
  echo "skip: the budget-message half needs python3"
fi

# ── a hung JVM worker: its threads, heap histogram, recording and (heap nearly full) heap are kept ─────────────────
if command -v javac >/dev/null 2>&1 && command -v jcmd >/dev/null 2>&1; then
  mkdir -p "$work/jvmprobe"
  cat >"$work/jvmprobe/CaptureJvmProbe.java" <<'J'
import java.util.ArrayList;
import java.util.List;
public class CaptureJvmProbe {
    static final List<byte[]> KEEP = new ArrayList<>();
    public static void main(String[] args) throws Exception {
        for (int i = 0; i < 112 * 64; i++) KEEP.add(new byte[1 << 14]);
        System.out.println("full");
        Thread.sleep(600_000);
    }
}
J
  javac -d "$work/jvmprobe" "$work/jvmprobe/CaptureJvmProbe.java"
  java -Xmx128m -XX:StartFlightRecording=settings=default -cp "$work/jvmprobe" CaptureJvmProbe "capture-probe-$$" >"$work/jvmprobe/out.txt" 2>&1 &
  JVM_PROBE=$!
  for _ in $(seq 1 100); do grep -q '^full$' "$work/jvmprobe/out.txt" && break; sleep 0.1; done
  mkdir -p "$work/cap14"; : >"$work/cap14/marker"; date +%s >"$work/cap14/start.epoch"
  CAPTURE_JVM_PATTERN="capture-probe-$$" CAPTURE_KILL_PATTERNS="capture-probe-$$" "$script" watch "$work/cap14" 0 0 >/dev/null 2>&1
  kill "$JVM_PROBE" 2>/dev/null
  for f in jvm-threads histogram jfr-hang heap; do
    found=$(find "$work/cap14/hang" -name "*${f}*" -size +0 2>/dev/null | head -1)
    if [ -n "$found" ]; then ok "watchdog: a hung JVM leaves its $f"; else bad "watchdog: a hung JVM left no $f" "$(ls "$work/cap14/hang" 2>&1; cat "$work/cap14/watchdog.log" 2>/dev/null)"; fi
  done
else
  echo "skip: the JVM half needs javac and jcmd"
fi

if [ -s "$work/collect-timeouts" ]; then bad "collect bound: $(cat "$work/collect-timeouts")"; fi

# Every watchdog in the workflows waits for silence, and in the very file its step writes.
if command -v python3 >/dev/null 2>&1; then
  pins="$(python3 -I - "$here/../../workflows" <<'PY'
import glob, re, sys
bad, seen = [], 0
for f in sorted(glob.glob(sys.argv[1] + "/*.yaml")):
    t = open(f).read()
    for m in re.finditer(r"uses: \./\.github/actions/apple-failure-capture\n(?:        if:[^\n]*\n)?        with:\n((?:          [^\n]*\n)+)", t):
        w = m[1]
        if not re.search(r"mode: (start|rearm)", w): continue
        seen += 1
        q, log = re.search(r'quiet-minutes: "(\d+)"', w), re.search(r"quiet-log: (\S.*)", w)
        if "hang-budget-minutes" in w or not q or int(q[1]) < 15 or not log: bad.append(f"{f}: a clock, or silence without a log"); continue
        name = log[1].replace("${{ runner.temp }}", "$RUNNER_TEMP")
        if not re.search(r"(stamp \"|tee -a |timing-loop\.py .*\\\n +--log \")" + re.escape(name), t[m.end():]): bad.append(f"no later step writes {name}")
print("; ".join(bad) or ("ok" if seen == 5 else f"{seen} watchdogs, expected 5"))
PY
)"
  [ "$pins" = ok ] && ok "workflows: the five watchdogs wait for silence in the log their step writes" || bad "workflows: $pins"
fi

echo "---"
echo "$pass passed, $fail failed"
[ "$fail" -eq 0 ]
