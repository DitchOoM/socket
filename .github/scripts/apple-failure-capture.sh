#!/usr/bin/env bash
#
# System evidence for an Apple CI job that failed, crashed or hung. Driven by
# .github/actions/apple-failure-capture; tests/apple-failure-capture.test.sh exercises it against a
# real crash and a real hang.
#
#   start   <dir> <budget-minutes> <kill:0|1> [ring: none|sample|xctrace]
#                                               drop the marker, arm the hang watchdog and, for a ring
#                                               mode, the timeline recorder
#   rearm   <dir> <budget-minutes> <kill:0|1>   a later test step of the same job: its own watchdog, counted from now. The
#                                               marker, the ring and the earlier watchdog's stacks (kept as hang-earlier) stay.
#                                               start and rearm take [quiet-minutes] [log] at the end: the watchdog then waits
#                                               for that long without output in the log instead of for the budget
#   collect <dir> <out-dir> [simulator-udid]     gather everything since the marker
#   watch   <dir> <budget-minutes> <kill:0|1>   (internal) the detached watchdog
#   ring    <dir> <mode>                         (internal) the detached timeline recorder
#   summarize-ips <file.ips>                     (internal) print the crashed thread
#
# WHY: on 2026-11-11 a macOS test binary died with "Segmentation fault: 11" and nothing else, and it
# took a throwaway probe PR to get a stack (#850 then collected the crash report for ONE job). The
# same day an iOS-simulator public-endpoint test stalled in a QUIC handshake three times and the job
# had no stacks of the stuck process. The Android lanes keep logcat and the Linux lane keeps core
# dumps; this is the Apple equivalent, shared by every Apple test job.
#
# Never changes a job's result: every command here is bounded in time and size and a failure of any
# one piece is reported and skipped. Deliberately NOT `set -e`.
set -uo pipefail

# ── caps (the job log says what was cut) ─────────────────────────────────────────────────────────
CRASH_WAIT_SECONDS="${CAPTURE_CRASH_WAIT_SECONDS:-30}" # the crash reporter writes seconds after death
LOG_SHOW_SECONDS="${CAPTURE_LOG_SHOW_SECONDS:-75}"     # per `log show` (host and simulator run in parallel)
LOG_CAP_BYTES="${CAPTURE_LOG_CAP_BYTES:-20971520}"     # last 20 MB of each log, then gzip
FILE_CAP_BYTES="${CAPTURE_FILE_CAP_BYTES:-5242880}"    # any single crash report / hs_err / sim log file
TOTAL_CAP_KB="${CAPTURE_TOTAL_CAP_KB:-46080}"          # 45 MB: the whole artifact stays under ~50 MB
SAMPLE_SECONDS="${CAPTURE_SAMPLE_SECONDS:-5}"
MAX_PIDS=6
RING_CAP_BYTES="${CAPTURE_RING_CAP_BYTES:-20971520}"          # 20 MB of ring per job, compressed, newest kept
# A lane with an escalated test (CORE_CAPTURE_HEAVY, .github/actions/capture-escalation) samples at the high rate.
if [ -n "${CORE_CAPTURE_HEAVY:-}" ]; then ring_default_interval=1 ring_default_keep=40; else ring_default_interval=5 ring_default_keep=10; fi
RING_SAMPLE_INTERVAL="${CAPTURE_RING_SAMPLE_INTERVAL:-$ring_default_interval}" # seconds between `sample <pid> 1` snapshots
RING_SAMPLE_KEEP="${CAPTURE_RING_SAMPLE_KEEP:-$ring_default_keep}"             # the last ~50 s of snapshots
RING_SAMPLE_HOLD="${CAPTURE_RING_SAMPLE_HOLD:-4}"             # longest one snapshot may hold its process
RING_FREEZE_KEEP="${CAPTURE_RING_FREEZE_KEEP:-4}"             # failures whose pre-failure window is kept
RING_MACHINE_HOLD="${CAPTURE_RING_MACHINE_HOLD:-5}"           # longest the machine's one-line probe may run
RING_MACHINE_KEEP="${CAPTURE_RING_MACHINE_KEEP:-200}"         # lines of machine.log kept (about 17 min at the default interval)
FLIGHT_ROOT="${CAPTURE_FLIGHT_ROOT:-${GITHUB_WORKSPACE:-$PWD}}" # where modules' build/core-flight directories are
RING_XCTRACE_WINDOW="${CAPTURE_RING_XCTRACE_WINDOW:-30}"      # seconds per Time Profiler recording
RING_XCTRACE_KEEP="${CAPTURE_RING_XCTRACE_KEEP:-2}"           # recordings kept (the last ~60 s)
RING_XCTRACE_SAVE_WAIT="${CAPTURE_RING_XCTRACE_SAVE_WAIT:-45}" # xctrace needs this long to save a stopped recording
NATIVE_NAME="${CAPTURE_NATIVE_NAME:-test.kexe}"        # exact process name of a K/N test binary
JVM_PATTERN="${CAPTURE_JVM_PATTERN:-GradleWorkerMain}" # command-line match for a Gradle test worker
KILL_PATTERNS="${CAPTURE_KILL_PATTERNS:-$JVM_PATTERN GradleDaemon}"
# Processes whose crash/hang reports are OURS (extended regex on the process name taken from the
# report's file name). Everything else the runner wrote (healthd, mds_stores, gtar, ...) is listed
# as information and uploaded, but never fails the job.
OURS_PATTERN="${CAPTURE_OURS_PATTERN:-^(${NATIVE_NAME}|[^ ]*\.kexe|java|quic-echo[^ ]*|[^ ]*-echo|xctest|xcodebuild|GradleWorkerMain|Gradle[^ ]*|kotlin-[^ ]*)$}"
DIAG_DIRS="${CAPTURE_DIAG_DIRS:-$HOME/Library/Logs/DiagnosticReports:/Library/Logs/DiagnosticReports}"

# Run a command for at most <secs>; macOS has no `timeout`. Output goes wherever the caller pointed
# it. Returns the command's status, or 143 if the budget killed it.
bounded() {
  local secs="$1"
  shift
  "$@" &
  local pid=$!
  (
    sleep "$secs"
    kill "$pid" 2>/dev/null
    sleep 2
    kill -9 "$pid" 2>/dev/null
  ) >/dev/null 2>&1 &
  local killer=$!
  wait "$pid" 2>/dev/null
  local rc=$?
  pkill -P "$killer" 2>/dev/null
  kill "$killer" 2>/dev/null
  wait "$killer" 2>/dev/null
  return "$rc"
}

# Keep the last <cap> bytes of <file>, gzip it, and say so when something was cut.
cap_and_gzip() { # <file> <cap-bytes>
  local f="$1" cap="$2" size
  [ -s "$f" ] || { rm -f "$f"; return 0; }
  size=$(wc -c <"$f" | tr -d ' ')
  if [ "$size" -gt "$cap" ]; then
    tail -c "$cap" "$f" >"$f.tail" && mv "$f.tail" "$f"
    echo "(capped: kept the last $cap of $size bytes)" >>"$f.capped.txt"
  fi
  gzip -f "$f" 2>/dev/null || true
}

# ── crash report summary ─────────────────────────────────────────────────────────────────────────
# .ips = one JSON header line, then a JSON body: exception/signal, the faulting thread's frames, and
# usedImages to turn an imageIndex into a library name. Readable in the job log without a download.
summarize_ips() {
  python3 -I - "$1" <<'PY'
import json, sys

path = sys.argv[1]
text = open(path, errors="replace").read()
header, _, body = text.partition("\n")
doc = None
for candidate in (body, text):
    try:
        doc = json.loads(candidate)
        break
    except ValueError:
        continue
if not isinstance(doc, dict):
    print("  (could not parse as JSON; first lines follow)")
    print("\n".join(text.splitlines()[:20]))
    sys.exit(0)

exc = doc.get("exception") or {}
term = doc.get("termination") or {}
print("  process : %s (pid %s)" % (doc.get("procName", "?"), doc.get("pid", "?")))
print("  time    : %s" % doc.get("captureTime", doc.get("timestamp", "?")))
print("  signal  : %s %s %s" % (exc.get("type", "?"), exc.get("signal", ""), exc.get("subtype", "")))
if term:
    print("  termination: %s %s" % (term.get("namespace", ""), term.get("indicator", term.get("reason", ""))))
images = doc.get("usedImages") or []
threads = doc.get("threads") or []
idx = doc.get("faultingThread")
if idx is None:
    idx = next((i for i, t in enumerate(threads) if t.get("triggered")), None)
if idx is None or idx >= len(threads):
    print("  no faulting thread recorded")
    sys.exit(0)
t = threads[idx]
print("  crashed thread %d%s:" % (idx, " (%s)" % t["name"] if t.get("name") else (" [queue %s]" % t["queue"] if t.get("queue") else "")))
for n, f in enumerate(t.get("frames") or []):
    if n >= 30:
        print("    ... %d more" % (len(t["frames"]) - n))
        break
    ii = f.get("imageIndex")
    name = images[ii].get("name", "?") if isinstance(ii, int) and ii < len(images) else "?"
    sym = f.get("symbol")
    where = "%s+%s" % (sym, f.get("symbolLocation", 0)) if sym else "0x%x" % (f.get("imageOffset", 0))
    print("    %2d  %-28s %s" % (n, name[:28], where))
PY
}

summarize_crash_text() { # legacy .crash: header + the crashed thread's block
  grep -aE '^(Process|Path|Exception Type|Exception Codes|Termination Reason|Crashed Thread):' "$1" | head -8 | sed 's/^/  /'
  awk '/^Thread [0-9]+ Crashed/ { p = 1 } p && /^$/ { exit } p' "$1" | head -40 | sed 's/^/  /'
}

# ── hang evidence ────────────────────────────────────────────────────────────────────────────────
# All thread stacks of every live test process. `sample` needs no privilege for a same-user process,
# which a test.kexe and a Gradle worker are; spindump is only kept if it runs without sudo.
dump_stacks() { # <outdir>
  local out="$1" pid n=0 pids
  mkdir -p "$out"
  {
    date -u
    ps -axo pid,ppid,etime,rss,command 2>/dev/null | grep -E "${NATIVE_NAME//./\\.}|${JVM_PATTERN}|GradleDaemon" | grep -v grep
  } >"$out/hang-processes.txt" 2>&1
  pids=$(pgrep -x "$NATIVE_NAME" 2>/dev/null | head -"$MAX_PIDS")
  for pid in $pids; do
    # In parallel: each `sample` holds its target for SAMPLE_SECONDS.
    (
      if command -v sample >/dev/null 2>&1; then
        bounded $((SAMPLE_SECONDS + 40)) sample "$pid" "$SAMPLE_SECONDS" -file "$out/sample-$NATIVE_NAME-$pid.txt" >"$out/sample-$pid.stdout" 2>&1 ||
          echo "sample $pid failed; see sample-$pid.stdout" >>"$out/hang-errors.txt"
      fi
      if command -v spindump >/dev/null 2>&1; then
        # Unprivileged only: it fails with "must be run as root" on most hosts, which is the answer.
        bounded 60 spindump "$pid" "$SAMPLE_SECONDS" -file "$out/spindump-$pid.txt" >"$out/spindump-$pid.stdout" 2>&1 ||
          echo "spindump $pid failed without sudo: $(head -c 200 "$out/spindump-$pid.stdout" | tr '\n' ' ')" >>"$out/hang-errors.txt"
        [ -s "$out/spindump-$pid.txt" ] || rm -f "$out/spindump-$pid.txt"
      fi
    ) &
  done
  for pid in $(pgrep -f "$JVM_PATTERN" 2>/dev/null | head -"$MAX_PIDS"); do
    (
      if command -v jcmd >/dev/null 2>&1; then
        bounded 30 jcmd "$pid" Thread.print -l >"$out/jvm-threads-$pid.txt" 2>&1
        # What the heap holds, the recorder's recording so far and, when the heap is nearly full, the heap itself: a worker
        # that ran out of memory has threads that say little. Each bounded; the longest sum is 270 s a worker, in parallel.
        bounded 60 jcmd "$pid" GC.class_histogram >"$out/jvm-histogram-$pid.txt" 2>&1
        bounded 60 jcmd "$pid" JFR.dump "filename=$out/jfr-hang-$pid.jfr" >"$out/jfr-dump-$pid.stdout" 2>&1
        used=$(bounded 30 jcmd "$pid" GC.heap_info 2>/dev/null | sed -nE 's/.*total( reserved)? ([0-9]+)K.*used ([0-9]+)K.*/\3/p' | head -1)
        max=$(bounded 30 jcmd "$pid" VM.flags 2>/dev/null | tr ' ' '\n' | sed -nE 's/^-XX:MaxHeapSize=([0-9]+)$/\1/p')
        if [ -n "$used" ] && [ -n "$max" ] && [ $((used * 1024 * 100 / max)) -ge "${CAPTURE_HEAP_DUMP_AT:-85}" ]; then
          bounded 120 jcmd "$pid" GC.heap_dump -gz=1 "$out/heap-$pid.hprof.gz" >"$out/heap-dump-$pid.stdout" 2>&1
        fi
      elif command -v jstack >/dev/null 2>&1; then
        bounded 30 jstack -l "$pid" >"$out/jvm-threads-$pid.txt" 2>&1
      fi
    ) &
  done
  wait
  # A pid that exited between pgrep and sample leaves an empty stdout; drop empties.
  find "$out" -type f -size 0 -exec rm -f {} + 2>/dev/null || true
  n=$(find "$out" -type f | wc -l | tr -d ' ')
  echo "$n"
}

# Seconds since anything happened in a test step, for the silence watchdog: since the step's log last grew, or since a test process was first
# seen if that is later (a process that just started has not been silent). Prints nothing while no test process runs, or while the log does not
# exist: a step whose output is not in the named file must never be stopped for being silent.
silent_for() { # <log> <file holding when a test process was first seen>
  local log="$1" seen="$2" now last alive
  if ! pgrep -x "$NATIVE_NAME" >/dev/null 2>&1 && ! pgrep -f "$JVM_PATTERN" >/dev/null 2>&1; then rm -f "$seen"; return; fi
  now=$(date +%s)
  [ -s "$seen" ] || echo "$now" >"$seen"
  [ -e "$log" ] || return
  # GNU's form first: `stat -f` means something else there and succeeds.
  last=$(stat -c %Y "$log" 2>/dev/null || stat -f %m "$log" 2>/dev/null) || return
  alive=$(cat "$seen")
  [ "$alive" -gt "$last" ] && last=$alive
  echo $((now - last))
}

# Waits for `quiet` minutes without output while a test process runs, however long the step has been going, then takes the stacks and (kill=1)
# stops the test processes. A clock stopped a macOS step whose tests were passing (job 158031824246: 20 minutes, the run before needed 19.5).
# The step's and the job's own timeouts stay the limit for a run that is alive.
watch_silence() { # <dir> <kill> <quiet-minutes> <log>
  local dir="$1" kill="$2" quiet="$3" log="$4" limit silent stopped stop pid
  limit=$((quiet * ${CAPTURE_MINUTE_SECONDS:-60}))
  while :; do
    while :; do
      sleep "${CAPTURE_QUIET_POLL:-10}"
      { [ -e "$dir/stop" ] || [ ! -d "$dir" ]; } && exit 0
      silent=$(silent_for "$log" "$dir/alive-since")
      [ -n "$silent" ] && [ "$silent" -ge "$limit" ] && break
    done
    echo "$(date -u) no output for ${silent} s with test processes alive; dumping stacks" >"$dir/watchdog.log"
    stopped=""
    for pid in $(pgrep -x "$NATIVE_NAME" 2>/dev/null); do stopped="$stopped$(ps -o args= -p "$pid" 2>/dev/null | cut -d' ' -f1) (pid $pid), "; done
    for pid in $(pgrep -f "$JVM_PATTERN" 2>/dev/null); do stopped="${stopped}Gradle test worker (pid $pid), "; done
    dump_stacks "$dir/hang" >>"$dir/watchdog.log" 2>&1
    # Taking the stacks can last minutes: a step that went on meanwhile was slow and not stuck, and is left alone.
    stop=$kill
    if [ "$kill" = "1" ]; then
      silent=$(silent_for "$log" "$dir/alive-since")
      if [ -z "$silent" ] || [ "$silent" -lt "$limit" ]; then
        echo "$(date -u) the step went on while its stacks were taken: nothing stopped" >>"$dir/watchdog.log"
        stop=0
      fi
    fi
    echo "kill=$stop budget=$quiet" >"$dir/watchdog-fired"
    printf '%s\n%s\n%s\n' "${silent:-0}" "$limit" "${stopped%, }" >"$dir/watchdog-quiet"
    grep -a . "$log" 2>/dev/null | tail -1 | cut -c1-200 >"$dir/watchdog-last-line"
    if [ "$stop" = "1" ]; then stop_tests "$dir"; return 0; fi
    [ "$kill" = "1" ] || return 0
  done
}

stop_tests() { # <dir>
  local pattern
  # Only this job's own test processes: the K/N binary by exact name, then the Gradle worker and daemon by command line (KILL_PATTERNS; the
  # daemon too, or `--continue` would start the next module's tests with this watchdog already spent).
  pkill -x "$NATIVE_NAME" 2>/dev/null
  for pattern in $KILL_PATTERNS; do pkill -f "$pattern" 2>/dev/null; done
  echo "$(date -u) killed the test processes" >>"$1/watchdog.log"
}

watch() { # <dir> <budget-minutes> <kill> [quiet-minutes] [log]
  local dir="$1" budget="$2" kill="$3" start deadline
  if [ "${4:-0}" -gt 0 ] 2>/dev/null; then watch_silence "$dir" "$kill" "$4" "${5:?log}"; return; fi
  start=$(cat "$dir/start.epoch")
  deadline=$((start + budget * ${CAPTURE_MINUTE_SECONDS:-60}))
  while [ "$(date +%s)" -lt "$deadline" ]; do
    sleep 10
    { [ -e "$dir/stop" ] || [ ! -d "$dir" ]; } && exit 0
  done
  # Nothing running means the test step already ended; there is nothing to look at.
  if ! pgrep -x "$NATIVE_NAME" >/dev/null 2>&1 && ! pgrep -f "$JVM_PATTERN" >/dev/null 2>&1; then
    echo "$(date -u) budget reached, no test process alive" >"$dir/watchdog.log"
    exit 0
  fi
  echo "$(date -u) budget of ${budget} min reached with test processes alive; dumping stacks" >"$dir/watchdog.log"
  dump_stacks "$dir/hang" >>"$dir/watchdog.log" 2>&1
  # What collect words its verdict by: whether this watchdog ended the step, and its budget.
  echo "kill=$kill budget=$budget" >"$dir/watchdog-fired"
  if [ "$kill" = "1" ]; then
    # Now that the stacks exist, end the step so the job keeps time to run the capture and upload
    # steps. A job-level timeout would cancel it with neither.
    stop_tests "$dir"
  fi
}


# ── timeline ring ────────────────────────────────────────────────────────────────────────────────
# The hang watchdog above takes stacks of ONE instant. The ring is the minute before it: where each
# thread of a test process was, over time, kept on disk and uploaded only if the job fails.
#
#   sample   `sample <pid> 1` every few seconds into a ring of the last RING_SAMPLE_KEEP text files.
#            No privilege, ~8 KB per snapshot of a small process (a few hundred KB all told).
#   xctrace  `xctrace record --template 'Time Profiler' --attach <pid>` in RING_XCTRACE_WINDOW-second
#            recordings, the last RING_XCTRACE_KEEP kept. Measured on a hosted macos-26 runner
#            (Xcode 26.6): attaching to one's own process needs no sudo and no GUI session, a 10 s
#            recording of a one-thread busy loop is a 3 MB bundle (1 MB zstd), and saving it takes
#            ~12 s, during which nothing is recorded: the ring has a blind spot after each window.
#
# Both attach to the exact-name K/N test binary ($NATIVE_NAME); a JVM test worker has JFR instead.
#
# The sample ring also keeps, per snapshot, every thread's state and CPU time (`ps -M`) and the process's memory
# (`ps -o rss,vsz`; Kotlin/Native's GC runs on the process's own threads, so a collection shows as its GC thread
# running), and in ticks.log each snapshot's start and end time: a gap there is a stretch the whole process was held.
# `sample` suspends its target while it looks, and on a busy runner it once held one for 20 s, which failed the test it
# was watching. So a snapshot may hold its process for RING_SAMPLE_HOLD seconds, and one that takes that long is the
# last of that process: its threads' states go on.
# A failed test's failure file appearing under a build/core-flight freezes the ring as it stands into
# frozen-<n>-<test>/: the window BEFORE the failure, which the rolling ring would otherwise overwrite while later
# tests run. At most RING_FREEZE_KEEP failures are frozen.
# Beside the per-process snapshots, one loop of its own writes a line of the whole machine's memory pressure, free and
# compressed pages, paging counters, swap and load (machine.log): the snapshots wait on `ps -M` and `sample`, and a
# machine that is paging holds exactly those, so the line must not wait on them.

# New failure files since the last look: the window of each is frozen, newest first, at most RING_FREEZE_KEEP all told.
freeze_on_failures() { # <pid dir>
  local d="$1" seen="$1/.failures-seen" frozen n f name
  touch "$seen"
  for f in "$FLIGHT_ROOT"/build/core-flight/*/*.failure.txt "$FLIGHT_ROOT"/*/build/core-flight/*/*.failure.txt; do
    [ -f "$f" ] || continue
    grep -qxF -- "$f" "$seen" && continue
    echo "$f" >>"$seen"
    n=$(find "$d" -maxdepth 1 -type d -name 'frozen-*' | wc -l | tr -d ' ')
    [ "$n" -ge "$RING_FREEZE_KEEP" ] && { echo "ring: $f not frozen, $RING_FREEZE_KEEP windows kept already"; continue; }
    name=$(printf '%s' "$(basename "$f" .failure.txt)" | tr -c 'A-Za-z0-9._-' '_' | cut -c1-80)
    frozen=$(printf '%s/frozen-%02d-%s' "$d" "$((n + 1))" "$name")
    mkdir -p "$frozen"
    cp "$d"/sample-*.txt "$d"/threads-*.txt "$d"/ticks.log "$frozen"/ 2>/dev/null
    cp "$(dirname "$d")/machine.log" "$frozen"/ 2>/dev/null
    echo "failure file: $f (written $(date -u -r "$f" '+%H:%M:%S' 2>/dev/null)); frozen at $(date -u '+%H:%M:%S')" >"$frozen/FROZEN.txt"
    echo "ring: froze the window before $f"
  done
}

ring_pid_loop() { # <ringdir> <pid> <mode>
  local d="$1/pid-$2" pid="$2" mode="$3" seq=0 f began began_s stacks=on note
  mkdir -p "$d"
  while kill -0 "$pid" 2>/dev/null; do
    # `stop` ends the recorder at collect; a ring directory that is gone (the job's workspace was cleaned, or the run that
    # started it was killed before collect) ends it too, or it would loop until the machine reboots.
    { [ -e "$1/stop" ] || [ ! -d "$1" ]; } && return 0
    seq=$((seq + 1))
    f=$(printf '%s/%s-%06d' "$d" "$mode" "$seq")
    case "$mode" in
      sample)
        began=$(date -u '+%H:%M:%S')
        {
          echo "# $(date -u '+%Y-%m-%dT%H:%M:%SZ') pid $pid: memory, then every thread's state (R running, S sleeping, U uninterruptible, T stopped) and CPU time"
          ps -o pid,rss,vsz,state,%cpu,time -p "$pid" 2>&1
          ps -M -p "$pid" 2>&1
        } >"$d/threads-$(printf '%06d' "$seq").txt"
        note=""
        if [ "$stacks" = on ]; then
          began_s=$(date +%s)
          bounded "$RING_SAMPLE_HOLD" sample "$pid" 1 -file "$f.txt" >/dev/null 2>&1 || rm -f "$f.txt"
          # It held the process as long as it may: one that slow here would be slow again, so no more stacks of it.
          if [ $(($(date +%s) - began_s)) -ge "$RING_SAMPLE_HOLD" ]; then
            stacks=off
            note=" slow: no more stacks of this process"
          fi
        fi
        echo "$seq $began $(date -u '+%H:%M:%S')$note" >>"$d/ticks.log"
        ls -t "$d"/sample-*.txt 2>/dev/null | tail -n +$((RING_SAMPLE_KEEP + 1)) | while IFS= read -r old; do rm -f "$old"; done
        ls -t "$d"/threads-*.txt 2>/dev/null | tail -n +$((RING_SAMPLE_KEEP + 1)) | while IFS= read -r old; do rm -f "$old"; done
        freeze_on_failures "$d"
        sleep "$RING_SAMPLE_INTERVAL" ;;
      xctrace)
        # --no-prompt: never ask. A window that ends because the process died saves a final partial one.
        xcrun xctrace record --template 'Time Profiler' --attach "$pid" --time-limit "${RING_XCTRACE_WINDOW}s" \
          --output "$f.trace" --no-prompt >"$f.log" 2>&1 </dev/null &
        echo $! >"$d/xctrace.pid"
        wait $! 2>/dev/null
        ls -td "$d"/xctrace-*.trace 2>/dev/null | tail -n +$((RING_XCTRACE_KEEP + 1)) | while IFS= read -r old; do rm -rf "$old" "${old%.trace}.log"; done ;;
    esac
  done
}

# One line of what the whole machine was doing: memory pressure level (1 normal, 2 warn, 4 critical), swap in use, free,
# inactive and compressed pages, the counters whose growth between two lines is paging (pageins, pageouts, swapins,
# swapouts, decompressions), and the load averages. A line is a few commands; a stalled machine makes them slow, so the
# line says how long it took (a probe cut off after RING_MACHINE_HOLD s says so). Nothing here needs root, takes a task port
# or suspends a process.
machine_probe() {
  local pr sw la top
  pr=$(sysctl -n kern.memorystatus_vm_pressure_level 2>&1 | tr -d '\n')
  sw=$(sysctl -n vm.swapusage 2>&1 | awk '{print $6}')
  la=$(sysctl -n vm.loadavg 2>&1 | tr -d '{}' | awk '{print $1 "," $2 "," $3}')
  # Who the load is: the three processes using most CPU at this moment, as cpu%:command. A load average of 300 beside a test process
  # that sleeps says the machine was busy with something else, and only this line says with what.
  top=$(ps -Ao pcpu=,comm= -r 2>/dev/null | head -3 | awk '{ cpu = $1; $1 = ""; sub(/^ +/, ""); n = split($0, a, "/"); printf "%s%s:%s", (NR > 1 ? "," : ""), cpu, a[n] }')
  printf 'pressure=%s swapused=%s load=%s top=%s ' "$pr" "$sw" "$la" "${top:-none}"
  vm_stat 2>&1 | awk '
    /^Pages free/ {f = $3} /^Pages inactive/ {i = $3} /^Pages occupied by compressor/ {c = $5}
    /^Decompressions/ {d = $2} /^Pageins/ {pi = $2} /^Pageouts/ {po = $2} /^Swapins/ {si = $2} /^Swapouts/ {so = $2}
    END { gsub(/\./, "", f); gsub(/\./, "", i); gsub(/\./, "", c); gsub(/\./, "", d); gsub(/\./, "", pi); gsub(/\./, "", po); gsub(/\./, "", si); gsub(/\./, "", so)
          printf "free=%s inactive=%s compressed=%s decompressions=%s pageins=%s pageouts=%s swapins=%s swapouts=%s", f, i, c, d, pi, po, si, so }'
}

# A line each RING_SAMPLE_INTERVAL s into <ringdir>/machine.log, the last RING_MACHINE_KEEP lines kept. Its own loop: the
# per-process snapshots wait on `ps -M` and `sample`, which are the commands a stalled machine holds, and the machine's
# state during that stretch is what says why.
machine_loop() { # <ringdir>
  local rd="$1" log="$1/machine.log" began line
  while [ ! -e "$rd/stop" ] && [ -d "$rd" ]; do
    began=$(date +%s)
    line="$(date -u '+%Y-%m-%dT%H:%M:%SZ')"
    local tmp="$rd/machine.probe"
    bounded "$RING_MACHINE_HOLD" machine_probe >"$tmp" 2>&1
    if [ -s "$tmp" ]; then line="$line $(cat "$tmp") took=$(($(date +%s) - began))s"; else line="$line probe=none took=$(($(date +%s) - began))s"; fi
    echo "$line" >>"$log"
    tail -n "$RING_MACHINE_KEEP" "$log" >"$log.cut" 2>/dev/null && mv "$log.cut" "$log"
    sleep "$RING_SAMPLE_INTERVAL"
  done
}

ring() { # <dir> <mode>
  local dir="$1" mode="$2" rd="$1/ring" pid
  mkdir -p "$rd"
  machine_loop "$rd" </dev/null >>"$rd/ring.log" 2>&1 &
  echo $! >"$rd/loop-machine.pid"
  while sleep 2; do
    { [ -e "$rd/stop" ] || [ ! -d "$rd" ]; } && exit 0
    for pid in $(pgrep -x "$NATIVE_NAME" 2>/dev/null | head -"$MAX_PIDS"); do
      [ -d "$rd/pid-$pid" ] && continue
      ring_pid_loop "$rd" "$pid" "$mode" </dev/null >>"$rd/ring.log" 2>&1 &
      echo $! >"$rd/loop-$pid.pid"
    done
  done
}

# Stop the recorders (a recording being saved needs RING_XCTRACE_SAVE_WAIT s), then compress what is
# there into <out>/ring, newest first, under RING_CAP_BYTES; the log says what was cut.
collect_ring() { # <dir> <out>
  local dir="$1" out="$2/ring" rd="$1/ring" total=0 kept=0 cut=0 f size name waited=0 t
  [ -d "$rd" ] || return 0
  touch "$rd/stop"
  # Only THIS capture's recorders (the pids it wrote down): a machine-wide pgrep/pkill on the command line
  # also saw, waited for and killed another job's or another test run's recordings on the same Mac.
  local recorders=() r still
  for f in "$rd"/pid-*/xctrace.pid; do
    [ -f "$f" ] || continue
    r="$(cat "$f")"
    [ -n "$r" ] && recorders+=("$r") && kill -INT "$r" 2>/dev/null
  done
  # xctrace saves on SIGINT; wait for every recorder of ours to finish writing.
  while [ "$waited" -lt "$RING_XCTRACE_SAVE_WAIT" ]; do
    still=0
    for r in ${recorders[@]+"${recorders[@]}"}; do kill -0 "$r" 2>/dev/null && still=1; done
    [ "$still" = 0 ] && break
    sleep 2; waited=$((waited + 2))
  done
  for r in ${recorders[@]+"${recorders[@]}"}; do kill "$r" 2>/dev/null; done
  # A snapshot still being taken or pruned when collect starts would be read half-written (or leave one over the
  # ring's size), so the sampling loops are waited for first: each ends at its next look at `stop`, after its
  # `sample` (at most RING_SAMPLE_HOLD s) and its interval.
  local loops_wait=0 lp alive
  while [ "$loops_wait" -lt $((RING_SAMPLE_HOLD + RING_SAMPLE_INTERVAL + 5)) ]; do
    alive=0
    for lp in "$rd"/loop-*.pid; do
      [ -f "$lp" ] || continue
      kill -0 "$(cat "$lp")" 2>/dev/null && alive=1
    done
    [ "$alive" = 0 ] && break
    sleep 1; loops_wait=$((loops_wait + 1))
  done
  mkdir -p "$out"
  # An attach that failed (`xctrace` prints "Recording failed with errors", most often under heavy load, and still
  # saves a trace with no samples) says why only in its own log: print those, so the job log explains an empty recording.
  for f in "$rd"/pid-*/xctrace-*.log; do
    [ -f "$f" ] && grep -q "failed with errors\|rror" "$f" 2>/dev/null && echo "ring: ${f#"$rd"/} reports: $(tr '\n' ' ' <"$f" | head -c 600)"
  done
  # The windows frozen at failures first: they are what the rolling ring could not keep.
  for t in $(ls -d "$rd"/pid-*/frozen-*/* 2>/dev/null) $(ls -td "$rd"/pid-*/xctrace-*.trace "$rd"/pid-*/sample-*.txt "$rd"/pid-*/threads-*.txt "$rd"/pid-*/ticks.log "$rd"/machine.log 2>/dev/null); do
    case "$t" in
      */frozen-*/*) name="$(basename "$(dirname "$(dirname "$t")")")-$(basename "$(dirname "$t")")-$(basename "$t")" ;;
      *) name="$(basename "$(dirname "$t")")-$(basename "$t")" ;;
    esac
    case "$t" in
      *.trace)
        [ -d "$t/Trace1.run" ] || { echo "ring: $name is not a finished recording (the save was cut short), skipped"; continue; }
        if command -v zstd >/dev/null 2>&1; then
          tar -cf - -C "$(dirname "$t")" "$(basename "$t")" 2>/dev/null | zstd -q -19 -T0 -o "$out/$name.tar.zst" 2>/dev/null
          f="$out/$name.tar.zst"
        else
          tar -czf "$out/$name.tgz" -C "$(dirname "$t")" "$(basename "$t")" 2>/dev/null
          f="$out/$name.tgz"
        fi ;;
      *) gzip -9 -c "$t" >"$out/$name.gz" 2>/dev/null; f="$out/$name.gz" ;;
    esac
    size=$(wc -c <"$f" | tr -d ' ')
    if [ $((total + size)) -gt "$RING_CAP_BYTES" ]; then
      rm -f "$f"; cut=$((cut + 1)); echo "ring: TRUNCATED, dropped $(basename "$f") ($size bytes) to stay under $RING_CAP_BYTES"; continue
    fi
    total=$((total + size)); kept=$((kept + 1))
  done
  if [ "$kept" -gt 0 ]; then
    cat >"$out/README.txt" <<'TXT'
Timeline ring of a test process (the minutes before the job failed).
  pid-*-xctrace-*.tar.zst  Time Profiler recordings: `zstd -dc x.tar.zst | tar -xf -` then `open x.trace` (Instruments),
                     or `xcrun xctrace export --input x.trace --xpath '/trace-toc/run[@number="1"]/data/table[@schema="time-profile"]'`
  pid-*-sample-*.txt.gz    `sample <pid> 1` snapshots, oldest first by the number in the name: gunzip -c, then read "Call graph:"
  pid-*-threads-*.txt.gz   the same moments: the process's memory and every thread's state and CPU time (`ps -M`)
  pid-*-ticks.log.gz       each snapshot's number, start and end (UTC): a gap longer than the interval is the process held
  ring-machine.log.gz      one line per interval for the whole machine (UTC): memory pressure (1 normal, 2 warn, 4 critical), swap in
                     use, free/inactive/compressed pages, paging counters (growth between lines = pages moved), load averages,
                     and how long the line took to take (a slow line is a slow machine). pid-*-frozen-NN-*-machine.log.gz is the
                     same log as it stood at that failure. Read it against the ticks of the same minutes.
  pid-*-frozen-NN-<test>-* the ring as it stood when <test>'s failure file appeared: the window before that failure
A hot frame in every snapshot, or a thread parked in the same frame across all of them, is the stall.
TXT
  fi
  echo "ring: $kept file(s), $total bytes compressed, $cut dropped"
}

start() { # <dir> <budget-minutes> <kill> [ring-mode] [quiet-minutes] [log]
  local dir="$1" budget="$2" kill="$3" ringmode="${4:-none}" quiet="${5:-0}" log="${6:-}"
  rm -rf "$dir"
  mkdir -p "$dir"
  date +%s >"$dir/start.epoch"
  touch "$dir/marker"
  if [ "$budget" -gt 0 ] 2>/dev/null || [ "$quiet" -gt 0 ] 2>/dev/null; then
    # Detached with every stdio closed so the step returns; the runner reaps it at job end.
    nohup "$(cd "$(dirname "$0")" && pwd)/$(basename "$0")" watch "$dir" "$budget" "$kill" "$quiet" "$log" </dev/null >/dev/null 2>&1 &
    echo $! >"$dir/watchdog.pid"
    disown 2>/dev/null || true
  fi
  case "$ringmode" in
    sample|xctrace)
      nohup "$(cd "$(dirname "$0")" && pwd)/$(basename "$0")" ring "$dir" "$ringmode" </dev/null >/dev/null 2>&1 &
      echo $! >"$dir/ring.pid"
      disown 2>/dev/null || true ;;
    none) ;;
    *) echo "unknown ring mode '$ringmode' (none|sample|xctrace): no ring" ;;
  esac
  echo "capture marker set at $(date -u) (hang watchdog: $([ "$quiet" -gt 0 ] 2>/dev/null && echo "after ${quiet} min without output in $log" || echo "${budget} min"), kill=${kill}, timeline ring: ${ringmode})"
}

# A watchdog counts from the marker, which a job sets before its FIRST test step: a later step of the same job would meet a
# watchdog that already fired (or spent most of its budget) in the step before it, and its own timeout would then kill it with
# no stacks taken before the kill. `rearm` gives the later step a watchdog of its own: the earlier one is stopped by the pid
# `start` kept, its stacks (if it fired) move to hang-earlier, and a new one counts from now. The marker and the ring are untouched.
rearm() { # <dir> <budget-minutes> <kill> [quiet-minutes] [log]
  local dir="$1" budget="$2" kill="$3" quiet="${4:-0}" log="${5:-}" old
  if [ ! -d "$dir" ]; then
    echo "no capture was started at $dir: nothing to re-arm"
    return 0
  fi
  if [ -f "$dir/watchdog.pid" ]; then
    old=$(cat "$dir/watchdog.pid" 2>/dev/null)
    [ -n "$old" ] && kill "$old" 2>/dev/null
    rm -f "$dir/watchdog.pid"
  fi
  if [ -d "$dir/hang" ]; then
    rm -rf "$dir/hang-earlier"
    mv "$dir/hang" "$dir/hang-earlier"
  fi
  [ -f "$dir/watchdog.log" ] && mv "$dir/watchdog.log" "$dir/watchdog-earlier.log"
  # The verdict collect words is the new watchdog's: the old one's firing must not stand for it.
  rm -f "$dir/watchdog-fired" "$dir/watchdog-quiet" "$dir/watchdog-last-line" "$dir/alive-since"
  date +%s >"$dir/start.epoch"
  if [ "$budget" -gt 0 ] 2>/dev/null || [ "$quiet" -gt 0 ] 2>/dev/null; then
    nohup "$(cd "$(dirname "$0")" && pwd)/$(basename "$0")" watch "$dir" "$budget" "$kill" "$quiet" "$log" </dev/null >/dev/null 2>&1 &
    echo $! >"$dir/watchdog.pid"
    disown 2>/dev/null || true
  fi
  echo "hang watchdog re-armed at $(date -u): $([ "$quiet" -gt 0 ] 2>/dev/null && echo "after ${quiet} min without output in $log" || echo "${budget} min from now"), kill=${kill}"
}

# ── collect ──────────────────────────────────────────────────────────────────────────────────────
find_reports() { # <dir>/marker -> report paths newer than the marker
  local marker="$1" d IFS=:
  for d in $DIAG_DIRS; do
    [ -d "$d" ] || continue
    find "$d" -type f \( -name '*.ips' -o -name '*.crash' -o -name '*.diag' -o -name '*.spin' -o -name '*.hang' \) \
      -newer "$marker" 2>/dev/null
  done
}

report_proc() { # <report file name> -> the process name (text before the _/- date suffix)
  echo "$1" | sed -E 's/\.(ips|crash|diag|spin|hang)$//; s/[-_][0-9]{4}-[0-9]{2}-[0-9]{2}.*$//'
}

PREDICATE='(process CONTAINS "test.kexe") OR (process == "java") OR (process IN {"trustd","nsurlsessiond","mDNSResponder","networkd","nehelper","symptomsd","ReportCrash"}) OR (subsystem BEGINSWITH "com.apple.network")'

# What a step's test progress looked like when the budget ended. A job that pipes its test command
# through `gradle-test-progress.py stamp` leaves $TEST_PROGRESS_LOG; for those the verdict separates
# tests still finishing from one that never ended. Jobs without a stamped log (K/N) keep the plain
# message. No grep here: the composite step runs under errexit/pipefail, where a grep that matches
# nothing fails the step.
TEST_PROGRESS_LOG="${CAPTURE_TEST_PROGRESS_LOG:-}"
budget_message() { # <hang dir> <capture dir>
  local hang="$1" dir="$2" log line state age last unfinished fired kill budget
  fired="$(cat "$dir/watchdog-fired" 2>/dev/null)"
  kill="${fired#kill=}"; kill="${kill%% *}"
  budget="${fired#* budget=}"
  if [ -s "$dir/watchdog-quiet" ]; then
    local silent limit stopped lastline
    { read -r silent; read -r limit; read -r stopped; } <"$dir/watchdog-quiet"
    lastline="$(cat "$dir/watchdog-last-line" 2>/dev/null)"
    if [ "$kill" = "1" ]; then
      echo "::error title=Stopped by our hang watchdog::apple-failure-capture.sh stopped ${stopped}: the step had printed nothing for ${silent} s (the limit is ${limit} s); its last line: ${lastline}. The stacks are in $hang (sample-*.txt, jvm-threads-*.txt)"
    else
      echo "::warning title=Quiet for a while (nothing was stopped)::the step printed nothing for ${limit} s and then went on, or this lane's watchdog stops nothing; its last line then: ${lastline}. The stacks are in $hang (sample-*.txt, jvm-threads-*.txt)"
    fi
    return
  fi
  # A job may have several test steps, each with a progress log of its own (gradle-test-step.log, gradle-root-test-step.log): the newest is the
  # one that was running. The first step's log called a step silent for 808 s that had just finished a test (run 51134408944, macOS FFM).
  log="${TEST_PROGRESS_LOG:-$(ls -t "$(dirname "$dir")"/gradle*test-step.log 2>/dev/null | head -1)}"
  # Whether the watchdog stopped the step's processes decides the words: the run summary names a job as cut by these.
  local title="::error title=Stopped by our hang watchdog"
  [ "$kill" = "0" ] && title="::warning title=Quiet at the watchdog budget (nothing was stopped)"
  line=""
  if [ -s "$log" ] && command -v python3 >/dev/null 2>&1; then
    line=$(python3 -I "$(cd "$(dirname "$0")" && pwd)/gradle-test-progress.py" last "$log" 2>/dev/null) || line=""
  fi
  case "$line" in
    state=*)
      state="${line#state=}"; state="${state%% age=*}"
      age="${line#*age=}"; age="${age%% last=*}"
      last="${line#*last=}"; last="${last%% unfinished=*}"
      unfinished="${line#*unfinished=}"
      case "$state" in
        progressing)
          if [ "$kill" = "0" ]; then
            echo "::warning title=Past the watchdog budget::tests were still running normally when the ${budget} min budget passed; this lane's watchdog does not end the step, so the step ended on its own and its failures are in the test results. Stacks taken at the budget are in $hang (sample-*.txt, jvm-threads-*.txt)"
            return
          fi
          echo "::error title=Out of time, tests progressing::the step budget ended while tests were still running normally: the last test event was ${age} s before this check (${last}); unfinished test: ${unfinished}. This is the budget, not a hang. Stacks taken at the watchdog are in $hang (sample-*.txt, jvm-threads-*.txt)" ;;
        silent)
          if [ "$kill" = "0" ]; then
            echo "::warning title=Quiet at the watchdog budget::no test had started or finished for ${age} s when the ${budget} min budget passed (last event: ${last}; unfinished test: ${unfinished}); this lane's watchdog stops nothing, so the step ended on its own. Stacks taken at the budget are in $hang (sample-*.txt, jvm-threads-*.txt)"
            return
          fi
          echo "::error title=Stopped by our hang watchdog::a test process was still running at the budget and no test started or finished for ${age} s (last event: ${last}); unfinished test: ${unfinished}. Its stacks are in $hang (sample-*.txt, jvm-threads-*.txt)" ;;
        *)
          echo "$title::a test process was still running at the budget and the step's output holds no test event; its stacks are in $hang (sample-*.txt, jvm-threads-*.txt)" ;;
      esac ;;
    *)
      echo "$title::a test process was still running at the budget; its stacks are in $hang (sample-*.txt, jvm-threads-*.txt)" ;;
  esac
}

collect() { # <dir> <out> [udid]
  local dir="$1" out="$2" udid="${3:-}" since reports f base waited=0 found n
  mkdir -p "$out/crash-reports" "$out/hang" "$out/logs"
  if [ ! -e "$dir/marker" ]; then
    echo "::warning::no capture marker in $dir (the start step did not run); collecting without a time window"
    mkdir -p "$dir" && date +%s >"$dir/start.epoch" && touch -t 197001020000 "$dir/marker"
  fi
  local start_epoch
  start_epoch=$(cat "$dir/start.epoch" 2>/dev/null || echo 0)
  since=$(date -r "$start_epoch" '+%Y-%m-%d %H:%M:%S' 2>/dev/null || date -d "@$start_epoch" '+%Y-%m-%d %H:%M:%S' 2>/dev/null)
  local t0
  t0=$(date +%s)

  # The hang watchdog's stacks (taken BEFORE the kill) come first; stop it so it cannot fire late.
  touch "$dir/stop"
  [ -f "$dir/watchdog.pid" ] && kill "$(cat "$dir/watchdog.pid")" 2>/dev/null
  if [ -d "$dir/hang" ]; then cp -R "$dir/hang/." "$out/hang/" 2>/dev/null; fi
  if [ -d "$dir/hang-earlier" ]; then
    mkdir -p "$out/hang-earlier"
    cp -R "$dir/hang-earlier/." "$out/hang-earlier/" 2>/dev/null
    [ -f "$dir/watchdog-earlier.log" ] && cp "$dir/watchdog-earlier.log" "$out/hang-earlier/watchdog.log"
  fi
  [ -f "$dir/watchdog.log" ] && cp "$dir/watchdog.log" "$out/hang/watchdog.log"
  if [ -e "$dir/watchdog-fired" ]; then
    budget_message "$out/hang" "$dir"
  fi
  # Anything still alive now (the step failed but left a process behind) is worth a look too.
  if pgrep -x "$NATIVE_NAME" >/dev/null 2>&1 || pgrep -f "$JVM_PATTERN" >/dev/null 2>&1; then
    echo "test processes still alive at failure; sampling them"
    dump_stacks "$out/hang/at-failure" >/dev/null
  fi

  # The timeline ring, stopped and compressed (it can take up to RING_XCTRACE_SAVE_WAIT s).
  [ -f "$dir/ring.pid" ] && kill "$(cat "$dir/ring.pid")" 2>/dev/null
  collect_ring "$dir" "$out"

  # Unified log: started in the background now, collected while the crash reporter is awaited.
  local log_pids=""
  if command -v log >/dev/null 2>&1; then
    # `log show` reads the host's store. Fires only on a Mac; a Linux test host has no `log` binary.
    ( bounded "$LOG_SHOW_SECONDS" log show --start "$since" --style compact --predicate "$PREDICATE" >"$out/logs/unified-log-host.txt" 2>"$out/logs/unified-log-host.err"
      cap_and_gzip "$out/logs/unified-log-host.txt" "$LOG_CAP_BYTES" ) &
    log_pids="$!"
    if [ -n "$udid" ] && command -v xcrun >/dev/null 2>&1; then
      # `simctl spawn <udid> log show` reads the SIMULATOR's own store (its processes log into the
      # device's launchd_sim, not the host's); the host form only sees the host. Verified locally
      # in tests/apple-failure-capture.test.sh's simulator section.
      ( bounded "$LOG_SHOW_SECONDS" xcrun simctl spawn "$udid" log show --start "$since" --style compact --predicate "$PREDICATE" >"$out/logs/unified-log-simulator.txt" 2>"$out/logs/unified-log-simulator.err"
        cap_and_gzip "$out/logs/unified-log-simulator.txt" "$LOG_CAP_BYTES" ) &
      log_pids="$log_pids $!"
    fi
  fi

  # Crash reports: poll for the reporter, then give a just-started report a moment to finish.
  reports=$(find_reports "$dir/marker")
  while [ -z "$reports" ] && [ "$waited" -lt "$CRASH_WAIT_SECONDS" ]; do
    sleep 3
    waited=$((waited + 3))
    reports=$(find_reports "$dir/marker")
  done
  if [ -n "$reports" ]; then
    [ "$waited" -gt 0 ] && sleep 3
    reports=$(find_reports "$dir/marker")
  fi
  if [ -z "$reports" ]; then
    echo "no crash report was written under $DIAG_DIRS after the marker (waited ${waited}s)"
  else
    ours="" others=""
    while IFS= read -r f; do
      [ -n "$f" ] || continue
      base=$(basename "$f")
      head -c "$FILE_CAP_BYTES" "$f" >"$out/crash-reports/$base"
      echo "::group::crash report $base"
      case "$base" in
        *.ips) summarize_ips "$f" ;;
        *.crash) summarize_crash_text "$f" ;;
        *) head -40 "$f" | sed 's/^/  /' ;;
      esac
      echo "::endgroup::"
      if echo "$(report_proc "$base")" | grep -Eq "$OURS_PATTERN"; then ours="$ours $base"; else others="$others $base"; fi
    done <<<"$reports"
    if [ -n "$others" ]; then
      echo "::notice title=Other reports (not ours)::$(echo $others | wc -w | tr -d ' ') report(s) from processes outside the allowlist (informational, do not fail the job): ${others# }"
      [ -n "${GITHUB_STEP_SUMMARY:-}" ] && {
        echo "### Crash/hang reports from other processes (informational)"
        for b in $others; do echo "- \`$b\`"; done
      } >>"$GITHUB_STEP_SUMMARY"
    fi
    if [ -n "$ours" ]; then
      echo "::error title=Crash report::$(echo $ours | wc -w | tr -d ' ') crash/hang report(s) written during this job: ${ours# }"
    else
      echo "no crash/hang report from our processes (allowlist: $OURS_PATTERN)"
    fi
  fi

  # Simulator crashes land in the HOST's DiagnosticReports (covered above); the device's own logs.
  if [ -n "$udid" ] && [ -d "$HOME/Library/Logs/CoreSimulator/$udid" ]; then
    mkdir -p "$out/coresimulator-$udid"
    find "$HOME/Library/Logs/CoreSimulator/$udid" -type f -size -"${FILE_CAP_BYTES}"c -newer "$dir/marker" 2>/dev/null |
      head -40 | while IFS= read -r f; do cp "$f" "$out/coresimulator-$udid/" 2>/dev/null; done
    [ -f "$HOME/Library/Logs/CoreSimulator/$udid/system.log" ] &&
      tail -c "$FILE_CAP_BYTES" "$HOME/Library/Logs/CoreSimulator/$udid/system.log" >"$out/coresimulator-$udid/system.log.tail"
  fi

  # JVM crash logs: hs_err / replay files from the workspace and the usual spill directories.
  mkdir -p "$out/jvm"
  # CAPTURE_JVM_SPILL_DIRS: where a JVM spills crash logs besides the workspace (space-separated).
  # A test points it at its own folder: a developer machine's temp folder can take hours to walk.
  # shellcheck disable=SC2086 # the list is split on purpose
  for root in "${GITHUB_WORKSPACE:-.}" ${CAPTURE_JVM_SPILL_DIRS:-/tmp ${TMPDIR:-/tmp}}; do
    [ -d "$root" ] || continue
    find "$root" -maxdepth 8 \( -name .git -o -name node_modules -o -name .gradle \) -prune -o \
      -type f \( -name 'hs_err_pid*.log' -o -name 'replay_pid*.log' \) -newer "$dir/marker" -print 2>/dev/null
  done | sort -u | head -20 | while IFS= read -r f; do
    head -c "$FILE_CAP_BYTES" "$f" >"$out/jvm/$(basename "$f")"
    echo "::error title=JVM crash log::$f"
    grep -aE '^# (SIGSEGV|SIGABRT|SIGBUS|Problematic frame|C  |V  |J  )|^# +[A-Za-z]+ \(' "$f" | head -8 | sed 's/^/  /'
  done

  # Network state (cheap): enough to tell "the runner had no route/DNS" from "our stack hung".
  {
    echo "### date"; date -u
    echo "### ifconfig -a (interfaces, addresses, status)"
    ifconfig -a 2>&1 | grep -E '^[a-z0-9]+:|	inet6? |status:' | head -120
    echo "### netstat -rn"; netstat -rn 2>&1 | head -60
    echo "### scutil --dns (head)"; scutil --dns 2>&1 | head -40
    if command -v xcrun >/dev/null 2>&1; then
      echo "### simctl list devices (booted / state)"; xcrun simctl list devices 2>&1 | head -80
    fi
  } >"$out/network-state.txt" 2>&1

  # Wait for the logs, but never past their own bound.
  for p in $log_pids; do wait "$p" 2>/dev/null; done
  rm -f "$out/logs/"*.err 2>/dev/null
  find "$out" -type d -empty -delete 2>/dev/null

  # Hang summary in the job log, so the stuck frames are readable without downloading.
  for f in "$out"/hang/sample-*.txt "$out"/hang/at-failure/sample-*.txt; do
    [ -f "$f" ] || continue
    echo "::group::$(basename "$f") (call graph head)"
    awk '/^Call graph:/ { p = 1 } /^Total number in stack/ { p = 0 } p && n < 60 { print; n++ }' "$f"
    echo "::endgroup::"
  done
  for f in "$out"/hang/jvm-threads-*.txt "$out"/hang/at-failure/jvm-threads-*.txt; do
    [ -f "$f" ] || continue
    echo "::group::$(basename "$f") (Test worker threads)"
    awk '/^"/ { p = ($0 ~ /^"Test worker/) } p && n < 60 { print; n++ }' "$f"
    echo "::endgroup::"
  done
  [ -f "$out/hang/hang-errors.txt" ] && sed 's/^/hang note: /' "$out/hang/hang-errors.txt"

  # Total cap: drop the biggest log first, never the crash reports or stacks.
  # A heap dump (only taken when a worker's heap was nearly full) is the evidence of an out-of-memory run and is not counted.
  capped_kb() { echo $(( $(du -sk "$out" | cut -f1) - $(find "$out" -name '*.hprof.gz' -exec du -sk {} + 2>/dev/null | awk '{s += $1} END {print s + 0}') )); }
  n=$(capped_kb)
  while [ "$n" -gt "$TOTAL_CAP_KB" ]; do
    big=$(find "$out/logs" -type f -print0 2>/dev/null | xargs -0 ls -S 2>/dev/null | head -1)
    [ -n "$big" ] || break
    echo "artifact over ${TOTAL_CAP_KB} KB: dropping $big"
    rm -f "$big"
    n=$(capped_kb)
  done
  (cd "$out" && find . -type f -exec ls -l {} + | awk '{print $5, $9}') >"$out/MANIFEST.txt" 2>/dev/null
  echo "capture finished in $(($(date +%s) - t0)) s: $(find "$out" -type f | wc -l | tr -d ' ') files, $(du -sk "$out" | cut -f1) KB"
  return 0
}

case "${1:-}" in
  start) start "${2:?dir}" "${3:-0}" "${4:-0}" "${5:-none}" "${6:-0}" "${7:-}" ;;
  rearm) rearm "${2:?dir}" "${3:?budget}" "${4:-0}" "${5:-0}" "${6:-}" ;;
  ring) ring "${2:?dir}" "${3:?mode}" ;;
  watch) watch "${2:?dir}" "${3:?budget}" "${4:-0}" "${5:-0}" "${6:-}" ;;
  collect) collect "${2:?dir}" "${3:?out}" "${4:-}" ;;
  summarize-ips) summarize_ips "${2:?file}" ;;
  *) echo "usage: $0 start|rearm|collect|watch|summarize-ips ..." >&2; exit 2 ;;
esac
