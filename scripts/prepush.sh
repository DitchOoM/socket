#!/usr/bin/env bash
# Pre-push gate: CI's lanes for one commit, run on this Mac and on a private Linux box over ssh, so
# CI mostly confirms instead of discovering. Nothing is pushed to GitHub.
#
#   PREPUSH_HOST=<ssh alias> scripts/prepush.sh [--rc] [--lanes a,b,...] [--ignore-load] <git-ref>
#   scripts/prepush.sh --mac-only [--lanes mac-jni,...] <git-ref>    (this Mac's lanes alone; no Linux box)
#
# Without --rc: the cheap fail-fast checks only (seven-defaults and isolation checkers, every
# .github/scripts test, ktlintCheck), on the Linux box. With --rc (release candidates): the cheap
# checks, then every lane below in parallel on both machines. --lanes picks lanes explicitly.
#
# PREPUSH_HOST is an ~/.ssh/config alias (never written into this file). PREPUSH_REMOTE_DIR (default
# "prepush", under the remote home) and ~/git/socket-prepush (here) hold one persistent worktree per
# lane, so build and cargo outputs stay warm across runs. Exit 0 only when every lane passed. On a red,
# test reports, build/core-flight bundles and logs go to ~/git/socket-ci-evidence/prepush-<short sha>/.
#
# Linux box (mirrors build-linux.yaml / android_integration.yaml):
#   checks     checks-tests: JVM on JDK 25, lincheck, JS, Wasm, Android unit, linuxX64 K/N, ktlint
#   jni ffm jdk17 jdk25-ffm   quiche-jvm legs, one at a time in one worktree; jni whole, the rest subsets (lane_after)   jdk21   jvm-jdk21
#   android    the emulator lane on API 36 (x86_64, KVM)
# This Mac (mirrors build-apple.yaml):
#   mac-jni mac-ffm   jvm-tests legs      mac-kn   integration-macos-arm64 (every macosArm64 test.kexe)
#   ios-sim           kn-tests "iOS simulator (quiche)"
# --mac-only runs only this Mac's lanes (default: all four), with no ssh and no cheap checks: the Apple half that
# scripts/prepush-alpha.sh hands to a Mac of its own. PREPUSH_VERSION (default 0.0.0-prepush) is the build's version.
# Not covered: Windows, tvOS/watchOS simulators, API 29/35 emulators, quic-interop (needs root on the
# Linux box: tshark from a PPA, `modprobe ip6table_filter`; its cleanup removes every container on the
# docker host, which there runs other CI).
set -euo pipefail
[ "${BASH_VERSINFO[0]}" -ge 4 ] || { echo "prepush: needs bash >= 4" >&2; exit 2; }

LINUX_LANES="checks jni ffm jdk17 jdk25-ffm jdk21 android"
MAC_LANES="mac-jni mac-ffm mac-kn ios-sim"
RC_LANES="checks,jni,ffm,jdk17,android,mac-jni,mac-ffm,mac-kn,ios-sim"
STALL_SECONDS=900 # build-linux.yaml's hang watchdog: 15 min of total log silence is a hang
ANDROID_API=36

die() { echo "prepush: $*" >&2; exit 2; }
# GNU and BSD stat spell it differently; a fallback would read GNU's `-f` (file system status) on a miss.
if stat -c %Y / > /dev/null 2>&1; then mtime() { stat -c %Y "$1"; }; else mtime() { stat -f %m "$1"; }; fi

# <pid> and every process below it. Gradle's single-use daemon leaves the lane's process group
# (setsid), so a group kill alone would orphan it and its test workers; the parent links still hold.
tree_pids() {
  # Also, where ps has `sid` (Linux), what stayed in the lane's session after its parent died: the
  # emulator and the runner's logcat pipe outlived a failed Android lane that way.
  { ps -A -o pid= -o ppid= -o sid= 2>/dev/null || ps -A -o pid= -o ppid=; } | awk -v root="$1" '{ parent[$1] = $2; if ($3 == root) want[$1] = 1 } END {
    want[root] = 1; changed = 1
    while (changed) { changed = 0; for (p in parent) if (!(p in want) && (parent[p] in want)) { want[p] = 1; changed = 1 } }
    for (p in want) print p }'
}

kill_tree() { # <pid>: TERM the whole tree, then KILL what is left, until nothing of it is left
  local pids round
  # Rounds, because a dying build can still spawn (the Android runner's network-control server was
  # started between a single TERM and its KILL and outlived the lane).
  for round in 1 2 3 4 5; do
    pids=$(tree_pids "$1" | grep -vx "$$" || true)
    [ -n "$pids" ] || return 0
    # shellcheck disable=SC2086
    kill -TERM $pids 2>/dev/null || true
    sleep 3
    # shellcheck disable=SC2086
    kill -KILL $pids 2>/dev/null || true
    kill -0 "$1" 2>/dev/null || [ "$(tree_pids "$1" | grep -vx "$1" | grep -vx "$$" | wc -l)" -gt 0 ] || return 0
  done
}

# Failed tests in a lane: JUnit XML under <root> newer than <marker>, plus gtest-style
# "[  FAILED  ] Class.method" lines of a K/N test.kexe in <log>. One name per line.
result_files() { # <root> <marker>: this run's JUnit XML, NUL-separated (JVM, K/N and Android connected)
  find "$1" \( -path '*/build/test-results/*' -o -path '*/build/outputs/androidTest-results/*' \) \
    -name 'TEST-*.xml' -newer "$2" -print0 2>/dev/null
}

# tests-ran <root> <marker> [log]: how many tests this run executed — testcases in its result files plus
# gtest-style results in a kexe log. A lane where this is 0 failed, whatever its exit status said:
# AGP's test engine reports a module whose tests never reached the device as a pass with tests="0".
tests_ran() {
  local root="$1" marker="$2" log="${3:-}" xml kexe=0
  xml=$(result_files "$root" "$marker" | xargs -0 -n 400 python3 -c '
import sys, xml.etree.ElementTree as ET
n = 0
for path in sys.argv[1:]:
    try:
        n += sum(1 for _ in ET.parse(path).getroot().iter("testcase"))
    except ET.ParseError:
        pass
print(n)
')
  [ -z "$log" ] || kexe=$(grep -cE '^\[ +(OK|FAILED) +\] [^ ]+\.[^ ]+ \(' "$log" 2>/dev/null || true)
  # xargs may run python more than once on a long list: one count per batch.
  { echo "${xml:-0}"; echo "${kexe:-0}"; } | awk '{ n += $1 } END { print n + 0 }'
}

failed_tests() {
  local root="$1" marker="$2" log="${3:-}"
  {
    result_files "$root" "$marker" |
      xargs -0 python3 -c '
import sys, xml.etree.ElementTree as ET
for path in sys.argv[1:]:
    try:
        root = ET.parse(path).getroot()
    except ET.ParseError:
        print(path + ": unparseable result XML")
        continue
    for case in root.iter("testcase"):
        if case.find("failure") is not None or case.find("error") is not None:
            print(case.get("classname") + "." + case.get("name"))
'
    [ -z "$log" ] || sed -n -E 's/^\[  FAILED  \] ([^ ]+\.[^ ]+).*/\1/p' "$log" 2>/dev/null
  } | sort -u
}

# ── lanes: Gradle arguments copied from the CI workflow named beside each ────────────────────────
lane_command() {
  case "$1" in
    checks) # build-linux.yaml checks-tests "Run checks and tests" (-PquicEchoAllArches dropped: one arch here)
      echo "./gradlew :jvmTest :tcp:jvmTest :lincheckTest :tcp:lincheckTest :jsTest :tcp:jsTest :wasmJsNodeTest :tcp:wasmJsNodeTest :linuxX64Test :tcp:linuxX64Test :testDebugUnitTest :tcp:testDebugUnitTest :ktlintCheck" \
        ":network-monitor:jvmTest :network-monitor:jsNodeTest :network-monitor:wasmJsNodeTest :network-monitor:testDebugUnitTest :network-monitor:linuxX64Test :network-monitor:ktlintCheck" \
        ":network-monitor:netnsJvmProbeClasspath" \
        ":quic-quiche:testDebugUnitTest :quic-quiche:jsNodeTest :quic-quiche:wasmJsNodeTest" \
        ":quic-quiche:jvmProcessResources :quic-quiche:lincheckTest :quic-quiche:ktlintCheck" \
        ":trace:jvmTest :trace:testDebugUnitTest :trace:jsNodeTest :trace:wasmJsNodeTest :trace:linuxX64Test :trace:ktlintCheck :transport-network:jvmTest :transport-network:testDebugUnitTest :transport-network:jsNodeTest :transport-network:wasmJsNodeTest :transport-network:linuxX64Test :transport-network:ktlintCheck" \
        ":testkit:jvmTest :testkit:lincheckTest :testkit:testDebugUnitTest :testkit:jsNodeTest :testkit:wasmJsNodeTest :testkit:linuxX64Test :testkit:ktlintCheck" \
        ":testsuite:jvmTest :testsuite:mainThreadSafetyTest :testsuite:testDebugUnitTest :testsuite:linuxX64Test :testsuite:ktlintCheck" \
        ":http3:jvmTest :http3:jsNodeTest :http3:wasmJsNodeTest :http3:linuxX64Test" \
        ":http3:testDebugUnitTest :http3:ktlintCheck" \
        ":http3:jvmTest :http3:testDebugUnitTest :http3:jsNodeTest :http3:wasmJsNodeTest :http3:linuxX64Test :http3:ktlintCheck" \
        ":webtransport:jvmTest :webtransport:testDebugUnitTest :webtransport:jsNodeTest :webtransport:wasmJsNodeTest :webtransport:linuxX64Test :webtransport:ktlintCheck" \
        ":udp:jvmTest :udp:lincheckTest :udp:testDebugUnitTest :udp:jsNodeTest :udp:wasmJsNodeTest :udp:linuxX64Test :udp:ktlintCheck" \
        ":udp-natives:jvmTest :udp-natives:testDebugUnitTest :udp-natives:ktlintCheck :udp-natives:verifyRuntimeGraph" \
        ":tcp-natives:jvmTest :tcp-natives:ktlintCheck :tcp-natives:verifyRuntimeGraph" \
        ":benchmark-android:compileReleaseAndroidTestKotlin :benchmark-android-app:compileReleaseKotlin" \
        "-PjvmTestLauncher=25 --no-configuration-cache" ;;
    jni) echo "./gradlew $SUBSET_ARGS :quic-quiche:jvmTest -PlinuxTargets=false --continue --no-configuration-cache" ;;
    # qnetSelftest tests the C datagram layer, the same for every JVM leg: jni runs it once. Its GRO case
    # is load-timing on a box whose 127.0.0.1 is a virtual NIC, and a red there would skip a leg's tests.
    ffm) echo "./gradlew $SUBSET_ARGS :quic-quiche:jvmTest -x :udp-natives:qnetSelftest -PquicheJvmBackend=ffm -PlinuxTargets=false --continue --no-configuration-cache" ;;
    # jdk17 runs JDK17_ONLY alone: jvmTest's finalizers (allocation gates, timing-sensitive, sim) are left out too.
    jdk17) echo "./gradlew $SUBSET_ARGS :quic-quiche:jvmTest -x :udp-natives:qnetSelftest" \
        "-x :quic-quiche:coreAllocationTest -x :quic-quiche:jvmAllocationC1Test -x :quic-quiche:timingSensitiveTest -x :quic-quiche:jvmSimTest -x :quic-quiche:jvmDiagTest" \
        "-PjvmTestLauncher=17 -PlinuxTargets=false --continue --no-configuration-cache" ;;
    jdk25-ffm) echo "./gradlew $SUBSET_ARGS :quic-quiche:jvmTest -x :udp-natives:qnetSelftest -PquicheJvmBackend=ffm -PjvmTestLauncher=25 -PlinuxTargets=false --continue --no-configuration-cache" ;;
    jdk21) # build-linux.yaml jvm-jdk21
      echo "./gradlew :jvmTest :tcp:jvmTest :network-monitor:jvmTest :transport-network:jvmTest :trace:jvmTest :testkit:jvmTest" \
        ":testsuite:jvmTest :http3:jvmTest :webtransport:jvmTest :udp:jvmTest" \
        "-PjvmTestLauncher=21 -PlinuxTargets=false --continue --no-configuration-cache" ;;
    android) echo "bash \"\$PREPUSH_SELF\" android-lane" ;;
    mac-jni) echo "./gradlew :quic-quiche:jvmTest -PappleTargets=false --continue --no-configuration-cache" ;;
    mac-ffm) echo "./gradlew :quic-quiche:jvmTest -PquicheJvmBackend=ffm -PappleTargets=false --continue --no-configuration-cache" ;;
    mac-kn) echo "bash \"\$PREPUSH_SELF\" mac-kn-lane" ;;
    ios-sim) echo "bash \"\$PREPUSH_SELF\" ios-sim-lane" ;;
  esac
}

# Job-level env of each lane's CI job (the workflow-level env is exported once, per machine).
lane_env() {
  case "$1" in
    jni) echo "QUIC_MIGRATION_REQUIRE_RUN=1 QUIC_TEST_TRACE_RING=1" ;;
    ffm|jdk25-ffm) echo "QUIC_MIGRATION_REQUIRE_RUN=1 QUIC_TEST_TRACE_RING=0 PREPUSH_SUBSET_SKIPPED='$SUBSET_SKIPPED'" ;;
    jdk17) echo "QUIC_MIGRATION_REQUIRE_RUN=1 QUIC_TEST_TRACE_RING=0 PREPUSH_SUBSET_ONLY='$JDK17_ONLY'" ;;
    mac-jni|mac-ffm) echo "QUIC_MIGRATION_REQUIRE_RUN=1 SOCKET_REQUIRE_ALL_TESTS=1 $LOOPBACK_ALIAS_ENV" ;;
    mac-kn) echo "QUIC_TEST_TRACE_RING=1" ;;
    *) echo "" ;;
  esac
}

# Cores per lane: CI gives each job a 4-vCPU runner; checks gets more, being the longest CI job.
lane_workers() { case "$1" in checks|mac-kn) echo 8 ;; ios-sim) echo 1 ;; *) echo 3 ;; esac; }

# ── the lane engine (both machines) ──────────────────────────────────────────────────────────────
# run_lanes <root> <out> <lanes...>: each lane runs `lane_command` in <root>/wt/<lane> in its own
# process group; a lane silent for STALL_SECONDS is dumped and stopped. Appends to <out>/summary.tsv.
# The quiche JVM legs run one at a time on the Linux box, in one worktree (built once): side by side
# they share the fixed-port udp-toxi relay (each impairedQuic upsert resets its counters, so
# QuicImpairedHarnessTests read the other leg's), WSL2 serializes UDP bind() machine-wide (~11 ms
# each, so one leg's 64-connection setup starved behind the other's binds), and the 1024-connection
# tests fail on load alone. jni runs the whole suite; the others skip SUBSET_SKIPPED.
lane_after() { case "$1" in ffm) echo jni ;; jdk17) echo ffm ;; jdk25-ffm) echo jdk17 ;; *) echo "" ;; esac; }
lane_wt() { case "$1" in jni | ffm | jdk17 | jdk25-ffm) echo quiche ;; *) echo "$1" ;; esac; }

# The non-jni legs skip these: server, timeout and scale logic above the native boundary, the same on
# every backend and JDK, which jni has just run. 307 of the suite's 680 s on alpha02 (e0cad30cd).
ALIAS_TEST="*.CoreActiveMoveEchoTests.aStreamEchoesAcrossAMoveToALoopbackAlias"
SUBSET_SKIPPED="*.CoreServerAdmissionTests,*.QuicIdleTimeoutTests,*.CoreServerSlowHostHerdTests,*.SharedClientLoopTests,*.CoreServerEchoTests"

# What jdk17 runs: the JNI tier on the JDK an Android or pre-21 consumer of the multi-release jar is on.
# The launcher and backend identity checks (the worker runs on 17, the base JNI loader was picked), the
# loader's lifecycle, and one byte-exact echo over a real connection. Every pattern must match a class
# that ran, or the lane fails (subset.init.gradle), so a rename cannot quietly empty it.
JDK17_ONLY="*.JvmQuicheBackendIdentityTest,*.QuicheApiLifecycleTest,*.core.demux.CoreEchoTests"

# lane_info <lane> <out>: a command run after the lane's own, whose result is a line in <out>/<lane>.info and
# never the lane's verdict. checks: the HTTP/3 allocation gates once more with C1 alone (-XX:TieredStopAtLevel=1),
# to show which gates hold only where C2 inlined the caller (a WebTransport datagram gate was red only there).
lane_info() {
  case "$1" in
    checks) echo "bash \"\$PREPUSH_SELF\" c1-alloc-info '$2/$1.info' '$2/c1-alloc' ${GRADLE_COMMON[*]@Q} --max-workers=$(lane_workers "$1") || true" ;;
    *) echo ":" ;;
  esac
}

# c1-alloc-info <info file> <results dir> <gradle args...>: runs in the lane's worktree, after the lane.
c1_alloc_info() {
  local info="$1" dir="$2" counts
  shift 2
  rm -rf "$dir" && mkdir -p "$dir"
  echo "[prepush] informational: :http3:http3AllocationTest with -XX:TieredStopAtLevel=1"
  PREPUSH_C1_RESULTS="$dir" ./gradlew --init-script "$PREPUSH_ROOT/c1.init.gradle" :http3:http3AllocationTest \
    -PjvmTestLauncher=25 --no-configuration-cache "$@" || true
  counts=$(c1_alloc_counts "$dir/xml")
  echo "C1 only (-XX:TieredStopAtLevel=1) :http3:http3AllocationTest: $counts" | tee "$info"
}

c1_alloc_counts() { # <xml dir>: "<n> ran, <f> failed[: names]", or why there is no count
  python3 -c '
import glob, sys, xml.etree.ElementTree as E
ran, bad = 0, []
for f in sorted(glob.glob(sys.argv[1] + "/**/TEST-*.xml", recursive=True)):
    try:
        root = E.parse(f).getroot()
    except Exception:
        print("unparseable result XML: " + f); sys.exit(0)
    for c in root.iter("testcase"):
        if c.find("skipped") is not None: continue
        ran += 1
        if c.find("failure") is not None or c.find("error") is not None:
            bad.append(c.get("classname", "").rsplit(".", 1)[-1] + "." + c.get("name", ""))
if ran == 0: print("no test ran (see the checks log)")
else: print("%d ran, %d failed%s" % (ran, len(bad), (": " + ", ".join(sorted(bad))) if bad else ""))
' "$1"
}

start_lane() { # <root> <out> <lane>: starts it in a session of its own; its pid goes to STARTED_PID
  local root="$1" out="$2" lane="$3" wrap=()
  # A temp dir per lane: lanes run side by side, and a test that checks it left no file behind
  # must not see another lane's files (CI's lanes each have a machine of their own).
  rm -rf "$root/tmp/$lane" && mkdir -p "$root/tmp/$lane"
  touch "$out/$lane.start"
  # A rerun of the same commit must run its tests again, not find them UP-TO-DATE; and a lane's own
  # report (the Android runner's per-test table) must not read an earlier run's results.
  find "$root/wt/$(lane_wt "$lane")" \( -path '*/build/test-results' -o -path '*/build/outputs/androidTest-results' \) \
    -prune -exec rm -rf {} + 2>/dev/null || true
  : > "$out/$lane.log" # exists before the stall watch reads it, not when the child gets round to it
  [ -z "${TRUST_VIEW:-}" ] || wrap=(bash "$PREPUSH_SELF" trust-exec "$TRUST_VIEW")
  # shellcheck disable=SC2046
  python3 -c 'import os, sys; os.setsid(); os.execvp(sys.argv[1], sys.argv[1:])' "${wrap[@]}" \
    bash -c "cd '$root/wt/$(lane_wt "$lane")' && export $(lane_env "$lane") PREPUSH_LANE=$lane JAVA_TOOL_OPTIONS='-Djava.io.tmpdir=$root/tmp/$lane' && $(lane_command "$lane") ${GRADLE_COMMON[*]@Q} --max-workers=$(lane_workers "$lane"); rc=\$?; $(lane_info "$lane" "$out"); echo \"[prepush] $lane command exited \$rc\"; exit \$rc" \
    > "$out/$lane.log" 2>&1 < /dev/null 9>&- &
  STARTED_PID=$! # a global, not $(...): the lane must stay this shell's child so `wait` reads its status
}

run_lanes() {
  local root="$1" out="$2" lane dep
  shift 2
  declare -A pid start done_
  local now idle running last_beat t0 status p
  t0=$(date +%s); last_beat=$t0
  while :; do
    running=0
    now=$(date +%s)
    for lane in "$@"; do
      [ -z "${done_[$lane]:-}" ] || continue
      if [ -z "${pid[$lane]:-}" ]; then
        dep=$(lane_after "$lane")
        # A lane waits for its predecessor only when that one is part of this run.
        if [ -n "$dep" ] && [[ " $* " == *" $dep "* ]] && [ -z "${done_[$dep]:-}" ]; then running=$((running + 1)); continue; fi
        start[$lane]=$(date +%s)
        start_lane "$root" "$out" "$lane"
        pid[$lane]=$STARTED_PID
        PGIDS+=("${pid[$lane]}")
        echo "started $lane"
      fi
      if ! kill -0 "${pid[$lane]}" 2>/dev/null; then
        wait "${pid[$lane]}" && status=pass || status=fail
        done_[$lane]=$status
        kill_tree "${pid[$lane]}" # what the lane left behind in its session
        finish_lane "$root" "$out" "$lane" "$status" "${start[$lane]}"
        continue
      fi
      running=$((running + 1))
      idle=$(( now - $(mtime "$out/$lane.log") ))
      if [ "$idle" -ge "$STALL_SECONDS" ]; then
        echo "STALL: $lane silent ${idle}s; dumping its JVMs and stopping it"
        for p in $(tree_pids "${pid[$lane]}"); do
          ps -o command= -p "$p" 2>/dev/null | grep -q java && { echo "===== pid $p: $(ps -o command= -p "$p" | cut -c1-200)"; jstack -l "$p" 2>&1; } >> "$out/$lane.jstack.txt" || true
        done
        kill_tree "${pid[$lane]}"
        wait "${pid[$lane]}" 2>/dev/null || true
        done_[$lane]=stalled
        finish_lane "$root" "$out" "$lane" stalled "${start[$lane]}"
      fi
    done
    [ "$running" -gt 0 ] || break
    [ -z "${WATCH_PARENT:-}" ] || kill -0 "$WATCH_PARENT" 2>/dev/null || exit 3 # our ssh session is gone
    if [ $((now - last_beat)) -ge 180 ]; then
      last_beat=$now
      echo "$(( (now - t0) / 60 )) min: still running$(for lane in "$@"; do [ -n "${done_[$lane]:-}" ] || printf ' %s' "$lane"; done)"
    fi
    sleep 15
  done
}

finish_lane() { # <root> <out> <lane> <pass|fail|stalled> <start epoch>
  local root="$1" out="$2" lane="$3" status="$4" secs=$(( $(date +%s) - $5 )) failed="" ran
  ran=$(tests_ran "$root/wt/$(lane_wt "$lane")" "$out/$lane.start" "$out/$lane.log" || echo 0)
  # Zero tests is its own failure, loud and first, never a pass or "no failed test recorded".
  [ "$status" = stalled ] || [ "$ran" -gt 0 ] || status=fail
  if [ "$status" != pass ]; then
    failed=$(failed_tests "$root/wt/$(lane_wt "$lane")" "$out/$lane.start" "$out/$lane.log" | head -15 | paste -sd, - || true)
    [ "$status" != stalled ] || failed="silent ${STALL_SECONDS}s after: $(grep -E '^TEST START|^\[ RUN' "$out/$lane.log" | tail -1 | cut -c1-200 || true) ${failed}"
    [ -n "$failed" ] || failed="no failed test recorded; $(grep -m1 -A2 -E '^\* What went wrong' "$out/$lane.log" | tail -1 | cut -c1-160 || true)"
    [ "$ran" -gt 0 ] || failed="0 TESTS RAN: ${failed}"
    collect_lane "$root/wt/$(lane_wt "$lane")" "$out" "$lane"
  fi
  # The count is read now: the quiche legs share a worktree, and the next leg's start clears its results.
  printf '%s\t%s\t%d\t%s\t%s\n' "$lane" "$status" "$secs" "$failed" "$ran" >> "$out/summary.tsv"
  echo "finished $lane: $status in $((secs / 60)) min $((secs % 60)) s, $ran tests"
}

collect_lane() { # <worktree> <out> <lane>: reports, results, flight bundles, crash logs → <lane>.tar.gz
  local wt="$1" out="$2" lane="$3" list
  list=$(mktemp)
  ( cd "$wt" && find . \( -path '*/build/test-results' -o -path '*/build/reports/tests' -o -path '*/build/reports/androidTests' \
      -o -path '*/build/outputs/androidTest-results' -o -name core-flight -o -path '*/build/jvm-logs' -o -name emulator-diagnostics \
      -o -name perfetto-ring \) -type d -prune -print 2>/dev/null
    find . -maxdepth 3 -name 'hs_err_pid*.log' -print 2>/dev/null ) > "$list"
  tar -czf "$out/$lane.tar.gz" -C "$wt" -T "$list" -C "$out" $(cd "$out" && ls "$lane".* 2>/dev/null | grep -v -E '\.(start|tar\.gz)$') 2>/dev/null || true
  rm -f "$list"
}

kill_groups() {
  local g
  for g in "${PGIDS[@]:-}"; do
    if [ -n "$g" ]; then kill_tree "$g"; fi
  done
}

ensure_worktree() { # <repo git dir> <root> <name> <sha>
  local wt="$2/wt/$3"
  if [ ! -e "$wt/.git" ]; then
    git -C "$1" worktree prune
    git -C "$1" worktree add -q --detach --force "$wt" "$4"
  else
    local prev
    prev=$(git -C "$wt" rev-parse -q --verify HEAD || true)
    git -C "$wt" checkout -q --force --detach "$4"
    git -C "$wt" clean -ffdq # untracked only; ignored build outputs stay warm
    # A jump to a commit that does not descend from the last one (another branch) can leave
    # Kotlin's incremental caches describing classes that no longer exist, and the compiler then
    # dies ("FqNames can't be derived from DirtyData"), a red that is the gate's, not the
    # commit's. Drop only those caches; a forward move on the same branch keeps them warm.
    if [ -z "$prev" ] || ! git -C "$wt" merge-base --is-ancestor "$prev" "$4" 2>/dev/null; then
      find "$wt" -path "$wt/.git" -prune -o -type d -path '*/build/kotlin' -prune -exec rm -rf {} +
    fi
  fi
}

# ── Linux-box side ───────────────────────────────────────────────────────────────────────────────
ensure_jdk() { # <feature> -> path of a private Zulu JDK (CI's primary distribution) trusting the harness root
  local v="$1" dir="$R/jdks/$1"
  if [ ! -x "$dir/bin/java" ]; then
    local url
    url=$(curl -fsSL "https://api.azul.com/metadata/v1/zulu/packages/?java_version=$v&os=linux&arch=x64&archive_type=tar.gz&java_package_type=jdk&javafx_bundled=false&crac_supported=false&release_status=ga&availability_types=CA&latest=true&page_size=1" |
      python3 -c 'import json,sys; print(json.load(sys.stdin)[0]["download_url"])')
    rm -rf "$dir.tmp" && mkdir -p "$dir.tmp"
    curl -fsSL "$url" | tar -xz -C "$dir.tmp" --strip-components=1
    mv "$dir.tmp" "$dir"
  fi
  "$dir/bin/keytool" -delete -alias harness-root -cacerts -storepass changeit >/dev/null 2>&1 || true
  "$dir/bin/keytool" -importcert -trustcacerts -noprompt -alias harness-root -cacerts -storepass changeit \
    -file "$R/certs/ca.crt" >/dev/null 2>&1
  echo "$dir"
}

ensure_tools() { # what an ubuntu-24.04 runner has and this box lacks, unpacked privately (no root)
  if [ ! -x "$R/tools/root/usr/bin/zip" ]; then
    mkdir -p "$R/tools" && (cd "$R/tools" && apt-get download -q zip unzip >/dev/null && for d in *.deb; do dpkg -x "$d" root; done)
  fi
  export PATH="$R/tools/root/usr/bin:$PATH"
}

# A gate runs its tests: never UP-TO-DATE and never restored from the build cache (a Studio lane once
# "passed" in 67 s on a jvmTest FROM-CACHE). Compiles stay cached.
write_run_tests_init() { # <dir>: writes <dir>/run-tests.init.gradle and prints its path
  cat > "$1/run-tests.init.gradle" <<'GRADLE'
allprojects {
  tasks.withType(AbstractTestTask).configureEach { t ->
    t.outputs.upToDateWhen { false }
    t.outputs.cacheIf { false }
  }
}
GRADLE
  echo "$1/run-tests.init.gradle"
}

linux_side() { # <rdir> <sha> <tree> <phase: cheap|lanes> <lanes csv> <load policy> <run id>
  local rdir="$1" sha="$2" tree="$3" phase="$4" lanes="${5//,/ }" load_policy="$6" run="$7" lock_wait="${8:-0}" lane
  R="$HOME/$rdir"
  # One folder per run, never reused: a later run of the same commit must not erase an earlier one's
  # evidence. `<sha>-latest` names the newest.
  local out="$R/out/$run"
  mkdir -p "$out" && ln -sfn "$run" "$R/out/$sha-latest"
  exec 9>"$R/lock"
  # The lanes phase waits a little: the cheap phase's last processes may still be exiting. PREPUSH_LOCK_WAIT (seconds)
  # queues both phases behind the box's other users instead: a run that polled lost the lock to every blocking waiter.
  flock -w "$([ "$phase" = lanes ] && echo $((lock_wait > 120 ? lock_wait : 120)) || echo "$lock_wait")" 9 || die "another prepush run holds $R/lock"
  PGIDS=()
  WATCH_PARENT=$PPID
  trap linux_cleanup EXIT
  trap "exit 130" INT TERM HUP PIPE # through the EXIT trap; a handler that returned would resume the run

  local load1 ncpu
  read -r load1 _ < /proc/loadavg
  ncpu=$(nproc)
  echo "[linux] load $(cut -d' ' -f1-3 /proc/loadavg) on $ncpu cores; llama-server $(curl -fsS --max-time 2 localhost:8091/slots 2>/dev/null |
    python3 -c 'import json,sys; print("busy" if any(s.get("is_processing") for s in json.load(sys.stdin)) else "idle")' 2>/dev/null || echo "not answering")"
  if [ "$phase" = cheap ] && [ "$load_policy" = respect ] && [ "${load1%.*}" -ge $((ncpu / 2)) ]; then
    die "load ${load1} >= $((ncpu / 2)) on the Linux box; re-run later or pass --ignore-load"
  fi

  export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
  export PATH="$HOME/.cargo/bin:$PATH"
  ensure_tools
  local names="harness"
  [ "$phase" = cheap ] || names+=" $lanes"
  for lane in $names; do
    ensure_worktree "$R/repo.git" "$R" "$(lane_wt "$lane")" "$sha"
    echo "sdk.dir=$ANDROID_HOME" > "$R/wt/$(lane_wt "$lane")/local.properties"
  done
  [ "$(git -C "$R/wt/harness" rev-parse 'HEAD^{tree}')" = "$tree" ] || die "tree mismatch on the Linux box"
  echo "[linux] testing $sha tree $tree"

  if [ ! -f "$R/certs/.generated" ]; then # one persistent cert set, so every JDK trusts one harness root
    bash "$R/wt/harness/test-harness/tls/gen-certs.sh" >/dev/null
    rm -rf "$R/certs" && cp -rp "$R/wt/harness/test-harness/tls/certs" "$R/certs"
  fi
  for lane in $names; do
    mkdir -p "$R/wt/$(lane_wt "$lane")/test-harness/tls/certs"
    cp -p "$R/certs/"* "$R/certs/.generated" "$R/wt/$(lane_wt "$lane")/test-harness/tls/certs/"
  done
  # K/N and Node read hard-coded paths under /etc/ssl/certs (LinuxTcpConnection, DefaultTrustAnchors.linux,
  # NodeSocketClient), so the harness root reaches them per process: each lane runs in a user + mount
  # namespace where /etc/ssl/certs is the system store plus that root. The box's own store is untouched.
  TRUST_VIEW="$R/trust-view"
  rm -rf "$TRUST_VIEW" && mkdir -p "$TRUST_VIEW"
  cp -rL /etc/ssl/certs/. "$TRUST_VIEW/" 2>/dev/null || true
  cat "$R/certs/ca.crt" >> "$TRUST_VIEW/ca-certificates.crt"
  cp "$R/certs/ca.crt" "$TRUST_VIEW/prepush-harness-root.pem"
  ln -sf prepush-harness-root.pem "$TRUST_VIEW/$(openssl x509 -hash -noout -in "$R/certs/ca.crt").0"
  export PREPUSH_SELF="$R/prepush.sh"
  bash "$PREPUSH_SELF" trust-exec "$TRUST_VIEW" openssl verify -CAfile /etc/ssl/certs/ca-certificates.crt "$R/certs/valid.crt" > /dev/null ||
    die "a lane's /etc/ssl/certs does not trust the harness root (user + mount namespace unavailable?)"

  export JAVA_HOME_17_X64 JAVA_HOME_21_X64 JAVA_HOME_25_X64
  JAVA_HOME_17_X64=$(ensure_jdk 17); JAVA_HOME_21_X64=$(ensure_jdk 21); JAVA_HOME_25_X64=$(ensure_jdk 25)
  export JAVA_HOME="$JAVA_HOME_21_X64" PATH="$JAVA_HOME_21_X64/bin:$PATH"
  # build-linux.yaml workflow env + the jobs' common env. No CI=true: it would publish build scans.
  export QUIC_TEST_TIME_SCALE=3 ORG_GRADLE_PROJECT_version=0.0.0-prepush ORG_GRADLE_PROJECT_quicCrashDiag=1 SOCKET_REQUIRE_ALL_TESTS=1
  # Toolchains only from the private JDKs (they trust the harness root); the Kotlin compiler inside
  # each lane's single-use Gradle process, so nothing outlives the run. -Xmx4g = a CI runner's default.
  GRADLE_COMMON=(-Porg.gradle.java.installations.auto-detect=false -Porg.gradle.java.installations.auto-download=false
    -Porg.gradle.java.installations.fromEnv=JAVA_HOME_17_X64,JAVA_HOME_21_X64,JAVA_HOME_25_X64
    -Pkotlin.compiler.execution.strategy=in-process "-Dorg.gradle.jvmargs=-Xmx4g -XX:MaxMetaspaceSize=4g" --no-daemon --console=plain
    --init-script "$(write_run_tests_init "$R")")
  export PREPUSH_SELF="$R/prepush.sh" PREPUSH_ROOT="$R"
  cat > "$R/c1.init.gradle" <<'GRADLE'
allprojects {
  tasks.withType(Test).configureEach { t ->
    if (t.path == ':http3:http3AllocationTest' && System.getenv('PREPUSH_C1_RESULTS')) {
      def d = new File(System.getenv('PREPUSH_C1_RESULTS'))
      t.jvmArgs('-XX:TieredStopAtLevel=1')
      t.ignoreFailures = true
      t.reports.junitXml.outputLocation.set(new File(d, 'xml'))
      t.reports.html.outputLocation.set(new File(d, 'html'))
      t.binaryResultsDirectory.set(new File(d, 'bin'))
      t.doFirst { println "[prepush] C1 run, the worker's compiler flags: ${t.allJvmArgs.findAll { it.contains('Tiered') || it.contains('Compiler') }}" }
    }
  }
}
GRADLE
  cat > "$R/subset.init.gradle" <<'GRADLE'
allprojects {
  tasks.withType(Test).configureEach { t ->
    if (t.path == ':quic-quiche:jvmTest') {
      (System.getenv('PREPUSH_SUBSET_SKIPPED') ?: '').split(',').findAll { it }.each { t.filter.excludeTestsMatching(it) }
      def only = (System.getenv('PREPUSH_SUBSET_ONLY') ?: '').split(',').findAll { it }
      if (only) {
        only.each { t.filter.includeTestsMatching(it) }
        def ran = Collections.synchronizedSet(new HashSet<String>())
        t.afterTest { d, r -> if (d.className) ran << d.className }
        t.doLast {
          def missing = only.findAll { p ->
            def rx = java.util.regex.Pattern.compile(p.split('\\*', -1).collect { java.util.regex.Pattern.quote(it) }.join('.*'))
            !ran.any { rx.matcher(it).matches() }
          }
          if (missing) throw new GradleException("PREPUSH_SUBSET_ONLY ran no test for: ${missing.join(', ')}")
        }
      }
    }
  }
}
GRADLE
  SUBSET_ARGS="--init-script $R/subset.init.gradle"

  if [ "$phase" = cheap ]; then
    linux_cheap "$out" 9>&- # nothing it starts may keep the lock after this side exits
    exit $?
  fi

  echo "[linux] harness up"
  if [ -n "$(docker ps -q --filter label=com.docker.compose.project=test-harness)" ]; then
    die "a socket harness (compose project test-harness) is already up on the Linux box; not ours to stop"
  fi
  if ! ( cd "$R/wt/harness" && ./gradlew harnessUp "${GRADLE_COMMON[@]}" --max-workers=12 &&
         http3/docker-interop/run-server.sh start && http3/qpack-diff/run-qpack-diff.sh start ) > "$out/harness.log" 2>&1; then
    HARNESS_UP=1
    tail -30 "$out/harness.log"
    printf 'harness\tfail\t0\tsee harness.log\n' >> "$out/summary.tsv"
    exit 1
  fi
  HARNESS_UP=1
  export HARNESS_DISABLED=true # lanes neither start nor tear down the shared harness: its ports are fixed
  # shellcheck disable=SC2086
  run_lanes "$R" "$out" $lanes
  ! grep -qv $'\tpass\t' "$out/summary.tsv"
}

# review.yaml ci-scripts + checks-tests' seven-defaults step + ktlintCheck + the test task coverage of linux-native-tests + the Android API
# check of validate-artifacts. Fails fast.
linux_cheap() {
  local out="$1" t0 rc=0
  t0=$(date +%s)
  echo "[linux] cheap checks"
  (
    cd "$R/wt/harness"
    set -e
    java scripts/CoreDefaultsCheck.java --selftest && java scripts/CoreDefaultsCheck.java --rules=all .
    for c in EntryPointIsolationCheck DeletedFourXNamesCheck Http3CodecIsolationCheck AllocationGateIsolationCheck OptionsGrowthCheck OwnershipNamesCheck InternalThrowablesCheck LossKindNamesCheck Jdk17LauncherExcludesCheck ClosedInterfacesCheck NoDataCopyCheck OnePublicNameCheck PathTypesCheck MustUseReturnCheck DocNamesCheck EngineApiCheck ByteOutContractCheck SharedStateCheck OwnWorkCheck QueueTurnCheck ClockLookCheck InsecureTlsCheck KdocLinksCheck MadeCasesCheck; do
      java "scripts/$c.java" --selftest && java "scripts/$c.java" .
    done
    mkdir -p "$out/script-tests"
    # Every test in its own process, eight at a time; a red one's output is printed.
    printf '%s\0' .github/scripts/tests/*.test.sh | xargs -0 -P 8 -I{} bash -c \
      't="{}"; log="'"$out"'/script-tests/$(basename "$t").log"; bash "$t" > "$log" 2>&1 || { cat "$log"; echo "FAILED $t"; exit 1; }'
    scripts/ownership-checks.sh "${GRADLE_COMMON[@]}"
    scripts/test-coverage-here.sh
    ./gradlew ktlintCheck checkAndroidApi -PlinuxTargets=false "${GRADLE_COMMON[@]}" --max-workers=12 -q
  ) > "$out/cheap.log" 2>&1 || rc=$?
  if [ "$rc" -ne 0 ]; then
    grep -E '^FAILED|violation|^e: |Lint error|\.kt:[0-9]+:[0-9]+' "$out/cheap.log" | head -30 || tail -30 "$out/cheap.log"
    printf 'cheap\tfail\t%d\t%s\n' $(( $(date +%s) - t0 )) "$(grep -m3 -E '^FAILED|violation' "$out/cheap.log" | paste -sd, - | cut -c1-200)" >> "$out/summary.tsv"
    collect_lane "$R/wt/harness" "$out" cheap
    return 1
  fi
  printf 'cheap\tpass\t%d\t\n' $(( $(date +%s) - t0 )) >> "$out/summary.tsv"
}

linux_cleanup() {
  # Ignored, not reset: a dropped ssh delivers HUP and then PIPE on every write, and the default action
  # for either would stop this half-way, leaving lanes and the harness running. Output goes to a file.
  trap - EXIT
  trap '' INT TERM HUP PIPE
  exec >> "$R/out/cleanup.log" 2>&1
  kill_groups
  if [ -n "${HARNESS_UP:-}" ]; then
    ( cd "$R/wt/harness" && http3/docker-interop/run-server.sh stop; http3/qpack-diff/run-qpack-diff.sh stop
      cd test-harness && docker compose down -v ) > "$R/out/harness-down.log" 2>&1 || true
  fi
}

# The android lane, inside its worktree: build this tree's x86_64 natives, boot a private API 36
# emulator on a private adb server port, and run CI's emulator script against the shared harness.
android_lane() {
  trap 'echo "[prepush] android lane: line $LINENO exited $?" >&2' ERR
  local api="$ANDROID_API" sdk="$ANDROID_HOME" avd="prepush-api$ANDROID_API"
  # The default adb server (5037) and an emulator port inside the range it scans (consoles 5554-5584):
  # AGP's test engine runs adb from a worker whose environment is emptied (2 variables, measured), so
  # it always reaches the default server; a private server port or an emulator outside that range left
  # every module "adb: device 'emulator-…' not found" and 0 tests run. 5584 is the range's last slot,
  # clear of the 5554 default and of anything numbered up from it.
  local port=5584
  export ANDROID_AVD_HOME="$PREPUSH_ROOT/avd" ANDROID_SERIAL=emulator-$port
  unset ANDROID_ADB_SERVER_PORT
  # The runner's ./gradlew would otherwise leave a daemon behind that later lanes reuse.
  export GRADLE_OPTS="${GRADLE_OPTS:-} -Dorg.gradle.daemon=false"
  export ORG_GRADLE_PROJECT_linuxTargets=false ORG_GRADLE_PROJECT_quicheAndroidAbis=x86_64 ANDROID_LANE_INPUTS=caller
  export PERFETTO_RING=1 ANDROID_EMULATOR_WAIT_TIME_BEFORE_KILL=1
  # scripts/emulator-shutdown.sh SIGKILLs by these patterns when an emulator ignores `emu kill`; its
  # defaults match every emulator on the box, and this box runs other people's. Only ours, here (the
  # lane's session sweep ends the rest of its family).
  export EMULATOR_QEMU_PATTERN="qemu-system.* -avd $avd " EMULATOR_FAMILY_PATTERN="qemu-system.* -avd $avd "
  export ANDROID_TESTS_STEP_DEADLINE=$(( $(date +%s) + 19 * 60 + 15 * 60 )) # CI's 19 min + the native build here
  mkdir -p "$ANDROID_AVD_HOME"
  "$sdk/cmdline-tools/latest/bin/sdkmanager" --list_installed 2>/dev/null | grep -q "system-images;android-$api;default;x86_64" ||
    yes | "$sdk/cmdline-tools/latest/bin/sdkmanager" "system-images;android-$api;default;x86_64" > /dev/null
  bash scripts/android-sdk-emulator.sh verify "$api"
  [ -d "$ANDROID_AVD_HOME/$avd.avd" ] ||
    echo no | "$sdk/cmdline-tools/latest/bin/avdmanager" create avd -n "$avd" -k "system-images;android-$api;default;x86_64" -d pixel_6 -c 4096M
  ./gradlew :quic-quiche:buildAndroidJniX86_64 "$@"
  local adb="$sdk/platform-tools/adb" own_server=0
  if ss -ltn 2>/dev/null | grep -qE "127\.0\.0\.1:($port|$((port + 1))) "; then
    echo "emulator ports $port/$((port + 1)) are taken on this box; not starting a second emulator there"; return 1
  fi
  # The default server may be someone else's (it is shared); only one this lane started is stopped.
  ss -ltn 2>/dev/null | grep -q '127.0.0.1:5037 ' || { "$adb" start-server; own_server=1; }
  "$sdk/emulator/emulator" -avd "$avd" -port "$port" -no-snapshot-save -no-window -gpu swiftshader_indirect -writable-system \
    -noaudio -no-boot-anim -camera-back none > emulator-console.log 2>&1 &
  local emu=$!
  # Expanded now: the EXIT trap runs after this function's locals are gone.
  # Every step `|| true`: the runner has usually stopped the emulator already, and under errexit a failed
  # `kill` here was the lane's exit status — a green run reported as a red lane.
  trap "${adb@Q} -s $ANDROID_SERIAL emu kill >/dev/null 2>&1 || true; sleep 3; kill $emu 2>/dev/null || true; [ $own_server = 0 ] || ${adb@Q} kill-server || true" EXIT
  trap 'exit 143' TERM INT HUP # so a stopped lane still runs the EXIT trap: the adb server is in a session of its own
  timeout 600 "$adb" wait-for-device || { echo "emulator never reached adb in 600 s"; return 1; }
  local deadline=$(( $(date +%s) + 600 ))
  until [ "$("$adb" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ]; do
    [ "$(date +%s)" -lt "$deadline" ] || { echo "emulator did not boot in 600 s"; return 1; }
    sleep 5
  done
  for s in window_animation_scale transition_animation_scale animator_duration_scale; do "$adb" shell settings put global "$s" 0; done
  # A tree from before ANDROID_LANE_INPUTS=caller would download CI artifacts; it gets the gate's copy
  # of the runner (its sibling scripts stay the tree's own).
  grep -q ANDROID_LANE_INPUTS scripts/android-emulator-tests.sh || cp "$PREPUSH_ROOT/android-emulator-tests.sh" scripts/
  PATH="$sdk/platform-tools:$PATH" bash scripts/android-emulator-tests.sh "$api"
}

# trust-exec <view> <command...>: <command> with <view> mounted over /etc/ssl/certs, as this user.
# The outer namespace maps us to root only to mount; the inner one maps back to our own ids.
trust_exec() {
  local view="$1"
  shift
  exec unshare --user --map-root-user --mount bash "$PREPUSH_SELF" trust-exec-inner "$view" "$(id -u)" "$(id -g)" "$@"
}

trust_exec_inner() {
  local view="$1" uid="$2" gid="$3"
  shift 3
  mount --bind "$view" /etc/ssl/certs
  exec unshare --user --map-user="$uid" --map-group="$gid" "$@"
}

# ── Mac side ─────────────────────────────────────────────────────────────────────────────────────
mac_side() { # <root> <out> <sha> <lanes...>
  local root="$1" out="$2" sha="$3" lane
  shift 3
  local repo
  repo=$(git rev-parse --path-format=absolute --git-common-dir)
  PGIDS=()
  trap mac_cleanup EXIT
  trap "exit 130" INT TERM HUP
  for lane in "$@"; do ensure_worktree "$repo" "$root" "$lane" "$sha"; done
  JAVA_HOME=$(find "$HOME/.gradle/jdks" -maxdepth 4 -type d -path '*adoptium-21*' -name Home | sort | tail -1)
  [ -n "$JAVA_HOME" ] || die "no Temurin 21 under ~/.gradle/jdks for the Gradle launcher"
  export JAVA_HOME PATH="$(dirname "$(rustup which cargo 2>/dev/null || echo /nonexistent/cargo)"):$JAVA_HOME/bin:$PATH"
  # build-apple.yaml workflow env.
  export QUIC_TEST_TIME_SCALE=3 HARNESS_DISABLED=true ORG_GRADLE_PROJECT_version="${PREPUSH_VERSION:-0.0.0-prepush}"
  # jvm-tests provisions 127.0.0.2 with sudo. A Mac without it (the laptop) excludes the one test that binds it,
  # and says so in the run and in loopback-alias.info.
  if python3 -c 'import socket; socket.socket(socket.AF_INET, socket.SOCK_DGRAM).bind(("127.0.0.2", 0))' 2>/dev/null; then
    LOOPBACK_ALIAS_ENV="QUIC_LOOPBACK_ALIAS_PROVISIONED=1"
    ALIAS_ARGS=()
  else
    # Owner 12-06: a Mac without the alias skips the one test that needs it, loudly; CI and the Studio still run it.
    LOOPBACK_ALIAS_ENV="PREPUSH_ALIAS_SKIPPED='$ALIAS_TEST'"
    cat > "$root/alias-skip.init.gradle" <<'GRADLE'
allprojects {
  tasks.withType(Test).configureEach { t ->
    if (t.path == ':quic-quiche:jvmTest') {
      (System.getenv('PREPUSH_ALIAS_SKIPPED') ?: '').split(',').findAll { it }.each { t.filter.excludeTestsMatching(it) }
    }
  }
}
GRADLE
    ALIAS_ARGS=(--init-script "$root/alias-skip.init.gradle")
    mkdir -p "$out"; echo "SKIPPED on this Mac (127.0.0.2 is not bindable; CI and the Studio run it): $ALIAS_TEST" | tee "$out/loopback-alias.info"
  fi
  GRADLE_COMMON=(-Pkotlin.compiler.execution.strategy=in-process "-Dorg.gradle.jvmargs=-Xmx6g -XX:MaxMetaspaceSize=4g" --no-daemon --console=plain
    --init-script "$(write_run_tests_init "$root")" ${ALIAS_ARGS[@]+"${ALIAS_ARGS[@]}"})
  export PREPUSH_SELF="$root/prepush.sh" PREPUSH_ROOT="$root"
  cp "$0" "$PREPUSH_SELF"
  run_lanes "$root" "$out" "$@"
}

mac_cleanup() {
  trap - EXIT
  trap '' INT TERM HUP
  kill_groups
  if [ -n "${PREPUSH_BOOTED_SIM:-}" ]; then xcrun simctl shutdown "$PREPUSH_BOOTED_SIM" 2>/dev/null || true; fi
}

# build-apple.yaml link (linkDebugTestMacosArm64) + integration-macos-arm64: every test.kexe in turn.
mac_kn_lane() {
  ./gradlew linkDebugTestMacosArm64 :quic-quiche:verifyGeneratedTestCerts --no-configuration-cache "$@"
  local found bin rc=0 status
  found=$(find . -path '*/macosArm64/debugTest/test.kexe' -type f)
  [ -n "$found" ] || { echo "no macosArm64 test.kexe was linked"; return 1; }
  while IFS= read -r bin; do
    echo "==================== $bin ===================="
    "$bin" 2>&1 && status=0 || status=$?
    [ "$status" -eq 0 ] || rc=1
  done <<< "$found"
  return $rc
}

# kn-tests "iOS simulator (quiche)": link, boot an available iPhone simulator, run with one worker.
ios_sim_lane() {
  ./gradlew :quic-quiche:linkDebugTestIosSimulatorArm64 "$@"
  local udid
  udid=$(xcrun simctl list devices available -j | python3 -c '
import json, sys
devs = [d for k, v in json.load(sys.stdin)["devices"].items() if "iOS" in k for d in v if d["name"].startswith("iPhone")]
print(devs[-1]["udid"] if devs else "")')
  [ -n "$udid" ] || { echo "no available iPhone simulator"; return 1; }
  if xcrun simctl list devices | grep -q "$udid) (Booted)"; then
    echo "simulator $udid already booted; using it"
  else
    xcrun simctl boot "$udid"
    trap 'xcrun simctl shutdown '"$udid"' 2>/dev/null || true' EXIT
  fi
  xcrun simctl bootstatus "$udid" -b > /dev/null
  IOS_SIMULATOR_BOOTED_UDID="$udid" ./gradlew :quic-quiche:iosSimulatorArm64Test "$@" --continue
}

# ── entry point (this Mac) ───────────────────────────────────────────────────────────────────────
main() {
  local lanes="" ref="" load_policy=respect side=both
  while [ $# -gt 0 ]; do
    case "$1" in
      --rc) lanes="$RC_LANES"; shift ;;
      --mac-only) side=mac; shift ;;
      --lanes) lanes="$2"; shift 2 ;;
      --ignore-load) load_policy=ignore; shift ;;
      -h|--help) sed -n '2,30p' "$0"; exit 0 ;;
      -*) die "unknown option $1" ;;
      *) [ -z "$ref" ] || die "one ref only"; ref="$1"; shift ;;
    esac
  done
  [ -n "$ref" ] || die "usage: PREPUSH_HOST=<ssh alias> $0 [--rc] [--lanes a,b] [--ignore-load] <git-ref> | $0 --mac-only [--lanes a,b] <git-ref>"
  [ "$side" = both ] || [ -n "$lanes" ] || lanes="${MAC_LANES// /,}"
  local linux=() mac=() lane
  for lane in ${lanes//,/ }; do
    if [[ " $LINUX_LANES " == *" $lane "* ]]; then linux+=("$lane")
    elif [[ " $MAC_LANES " == *" $lane "* ]]; then mac+=("$lane")
    else die "unknown lane '$lane' (Linux: $LINUX_LANES; Mac: $MAC_LANES)"; fi
  done
  if [ "$side" = mac ]; then
    [ ${#linux[@]} -eq 0 ] || die "--mac-only runs this Mac's lanes only, not ${linux[*]}"
    mac_only "$ref" "${mac[@]}"
  fi
  [ -n "${PREPUSH_HOST:-}" ] || die "set PREPUSH_HOST to the ssh alias of the Linux box"

  local host="$PREPUSH_HOST" rdir="${PREPUSH_REMOTE_DIR:-prepush}" sha tree short evid start rc=0
  sha=$(git rev-parse --verify "$ref^{commit}") || die "not a commit: $ref"
  tree=$(git rev-parse "$sha^{tree}")
  short=${sha:0:9}
  # One folder per run (never removed or reused by a later run); prepush-<short>-latest names the newest.
  local run_id="$sha-$(date -u +%Y%m%dT%H%M%SZ)"
  evid="$HOME/git/socket-ci-evidence/prepush-$short-${run_id##*-}"
  start=$(date +%s)
  mkdir -p "$evid/mac" && ln -sfn "$(basename "$evid")" "$HOME/git/socket-ci-evidence/prepush-$short-latest"
  local ssh_opts=(-o BatchMode=yes -o ServerAliveInterval=30 -o ServerAliveCountMax=4 -o RemoteCommand=none -o RequestTTY=no)
  echo "prepush $sha (tree $tree); Linux: ${linux[*]:-cheap only}; Mac: ${mac[*]:-none}"
  ssh "${ssh_opts[@]}" "$host" true 2> "$evid/ssh.err" ||
    die "ssh $host failed without prompting (BatchMode): $(cat "$evid/ssh.err") — a security-key touch may be needed; open a ControlMaster first"
  ssh "${ssh_opts[@]}" "$host" "mkdir -p $rdir && { [ -d $rdir/repo.git ] || git init -q --bare $rdir/repo.git; } && cat > $rdir/prepush.sh" < "$0"
  ssh "${ssh_opts[@]}" "$host" "cat > $rdir/android-emulator-tests.sh" < "$(dirname "$0")/android-emulator-tests.sh"
  git push -q --no-verify "$host:$rdir/repo.git" "+$sha:refs/prepush/head"

  # The box has two lanes, each with its own lock: gates (this script, ~/prepush/lock) run on PREPUSH_GATE_CPUS, and
  # benchmarks (~/prepush/bench.lock) own the cores outside them, so a gate never waits behind a benchmark or
  # disturbs one.
  local gate_cpus="${PREPUSH_GATE_CPUS:-0-3,12-23}"
  remote() { ssh "${ssh_opts[@]}" "$host" "taskset -c $gate_cpus bash $rdir/prepush.sh linux-side $rdir $sha $tree $* $run_id ${PREPUSH_LOCK_WAIT:-0}" < /dev/null; }
  remote cheap - "$load_policy" 2>&1 | tee "$evid/cheap.log" || rc=1

  if [ "$rc" -eq 0 ] && [ $(( ${#linux[@]} + ${#mac[@]} )) -gt 0 ]; then
    local lpid="" mpid=""
    if [ ${#linux[@]} -gt 0 ]; then
      local csv
      csv=$(IFS=,; echo "${linux[*]}")
      # Its own session: a signal meant for this terminal's group must not cut the box's run short.
      python3 -c 'import os, sys; os.setsid(); os.execvp(sys.argv[1], sys.argv[1:])' \
        ssh "${ssh_opts[@]}" "$host" "taskset -c $gate_cpus bash $rdir/prepush.sh linux-side $rdir $sha $tree lanes $csv $load_policy $run_id ${PREPUSH_LOCK_WAIT:-0}" \
        < /dev/null > "$evid/linux.log" 2>&1 & lpid=$!
    fi
    if [ ${#mac[@]} -gt 0 ]; then
      ( mac_side "$HOME/git/socket-prepush" "$evid/mac" "$sha" "${mac[@]}" ) > "$evid/mac.log" 2>&1 & mpid=$!
    fi
    tail -n +1 -F "$evid/linux.log" "$evid/mac.log" 2>/dev/null & local tpid=$!
    trap 'kill $lpid $mpid $tpid 2>/dev/null; wait; exit 130' INT TERM
    [ -z "$lpid" ] || wait "$lpid" || rc=1
    [ -z "$mpid" ] || wait "$mpid" || rc=1
    kill "$tpid" 2>/dev/null || true
  fi

  # The Linux side's summary and red-lane bundles come back here; the Mac side wrote to $evid/mac.
  ssh "${ssh_opts[@]}" "$host" "tar -C $rdir/out/$run_id -cf - ." 2>/dev/null | tar -C "$evid" -xf - 2>/dev/null || true
  cat "$evid/mac/summary.tsv" >> "$evid/summary.tsv" 2>/dev/null || true
  local tgz
  for tgz in "$evid"/*.tar.gz "$evid"/mac/*.tar.gz; do
    [ -e "$tgz" ] || continue
    mkdir -p "${tgz%.tar.gz}" && tar -C "${tgz%.tar.gz}" -xzf "$tgz" && rm -f "$tgz"
  done

  print_summary "$evid" "$short" "$start" "$rc" cheap "${linux[@]}" "${mac[@]}"
}

# print_summary <evidence dir> <short sha> <start epoch> <rc so far> <lanes expected...>: the table, then exits.
print_summary() {
  local evid="$1" short="$2" start="$3" rc="$4" mac_lanes=" $MAC_LANES "
  shift 4
  local wall=$(( $(date +%s) - start )) name result secs failed ran
  echo
  echo "════ prepush $short: $((wall / 60)) min $((wall % 60)) s wall ════"
  # A requested lane with no row did not report (its side died): its own loud row, never silence.
  local want
  for want in "$@"; do
    [ -n "$want" ] || continue
    grep -q "^$want"$'\t' "$evid/summary.tsv" 2>/dev/null ||
      printf '%s\tfail\t0\tNEVER REPORTED: its side ended first; see %s.log\n' "$want" "$(case "$mac_lanes" in *" $want "*) echo mac ;; *) echo linux ;; esac)" >> "$evid/summary.tsv"
  done
  if [ -s "$evid/summary.tsv" ]; then
    # Read through a separator that is not whitespace: IFS folds a run of tabs into one, which moved a passing lane's
    # test count (after its empty failed-tests field) into that field.
    while IFS=$'\037' read -r name result secs failed ran; do
      printf '%-10s %-8s %5d s %7s tests  %s\n' "$name" "$result" "$secs" "${ran:--}" "$failed"
    done < <(tr '\t' '\037' < "$evid/summary.tsv")
    ! grep -qv $'\tpass\t' "$evid/summary.tsv" || rc=1
  else
    echo "no summary came back; see $evid"
    rc=1
  fi
  local info
  for info in "$evid"/*.info; do [ -e "$info" ] && echo "info, not part of the verdict: $(cat "$info")"; done
  echo "evidence: $evid"
  exit "$rc"
}

# mac_only <ref> <lanes...>: this Mac's lanes alone, the same evidence layout and table as a full run.
mac_only() {
  local ref="$1" sha short evid start rc=0
  shift
  sha=$(git rev-parse --verify "$ref^{commit}") || die "not a commit: $ref"
  short=${sha:0:9}
  evid="$HOME/git/socket-ci-evidence/prepush-$short-$(date -u +%Y%m%dT%H%M%SZ)"
  start=$(date +%s)
  mkdir -p "$evid/mac"
  echo "prepush --mac-only $sha (tree $(git rev-parse "$sha^{tree}")); Mac: $*"
  ( mac_side "$HOME/git/socket-prepush" "$evid/mac" "$sha" "$@" ) > "$evid/mac.log" 2>&1 & local mpid=$!
  tail -n +1 -F "$evid/mac.log" 2>/dev/null & local tpid=$!
  trap 'kill $mpid $tpid 2>/dev/null; wait; exit 130' INT TERM
  wait "$mpid" || rc=1
  kill "$tpid" 2>/dev/null || true
  cp "$evid/mac/summary.tsv" "$evid/summary.tsv" 2>/dev/null || true
  local tgz
  for tgz in "$evid"/mac/*.tar.gz; do
    [ -e "$tgz" ] || continue
    mkdir -p "${tgz%.tar.gz}" && tar -C "${tgz%.tar.gz}" -xzf "$tgz" && rm -f "$tgz"
  done
  print_summary "$evid" "$short" "$start" "$rc" "$@"
}

case "${1:-}" in
  linux-side) shift; linux_side "$@" ;;
  android-lane) shift; android_lane "$@" ;;
  trust-exec) shift; trust_exec "$@" ;;
  trust-exec-inner) shift; trust_exec_inner "$@" ;;
  mac-kn-lane) shift; mac_kn_lane "$@" ;;
  ios-sim-lane) shift; ios_sim_lane "$@" ;;
  failed-tests) shift; failed_tests "$@" ;;
  tests-ran) shift; tests_ran "$@" ;;
  c1-alloc-info) shift; c1_alloc_info "$@" ;;
  c1-alloc-counts) shift; c1_alloc_counts "$@" ;;
  lane-plan) shift; SUBSET_ARGS='<subset-args>' LOOPBACK_ALIAS_ENV='<alias-env>'; printf '%s\n' "$(lane_env "$1")" "$(lane_command "$1")" ;; # what a lane would run (tests)
  *) main "$@" ;;
esac
