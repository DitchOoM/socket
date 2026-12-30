#!/usr/bin/env bash
# Keeps what a hung test run knows, then stops it so the step ends by itself and the uploads after it run.
#
#   test-hang-evidence.sh <seconds to wait> [output dir]
#
# By default the wait is a clock from the step's start. That is a rule about the machine's speed: a run that is slow and alive
# (a Lincheck model check of eight minutes on a 4-core runner) was stopped at the clock, workers that were making progress (run
# 51046758225, Lincheck quiche (rest): 43 of 53 tests done at 35 minutes). Set EVIDENCE_QUIET_FILE to the file the step tees Gradle's
# output into, and EVIDENCE_QUIET to a number of seconds, and the wait is instead for that file to be silent for that long: Gradle
# prints a line when a test starts or ends and the lanes' listeners print while a test runs, so a file that has not grown is a run
# in which no test finished and nothing was said. A run that is alive is then ended by the job's own limit only. EVIDENCE_QUIET must
# be longer than the slowest single check of the lane (Lincheck's slowest was 504 s on a 4-core runner; 900 s leaves 1.8 times that).
# The <seconds to wait> is then a floor: nothing is taken before it. EVIDENCE_POLL (default 15) is how often the file is read.
#
# Run in the background beside the Gradle call, with a wait shorter than the step's timeout-minutes by at least
# EVIDENCE_TOTAL + EVIDENCE_GRACE + a minute. After the wait, for every Gradle test worker (a JVM `jcmd -l` lists, so it
# works in Git Bash on Windows as on Linux), each command bounded so a JVM that cannot answer costs time and not the
# evidence of the next, all of them together bounded by EVIDENCE_TOTAL seconds (default 240):
#   threads-<pid>.txt    every thread with its locks (also printed into the job's log)
#   histogram-<pid>.txt  what the heap holds, by class
#   kernel-<pid>.txt     on Linux: its sockets with their queues, what each thread waits in, its epoll sets
#   jfr-hang-<pid>.jfr   the running Flight Recorder recording, when there is one
#   heap-<pid>.hprof.gz  the heap, only when over HEAP_DUMP_AT percent (default 85) of it is used
# A worker still alive EVIDENCE_GRACE seconds (default 20) after TERM (Windows: after taskkill) is killed: one short of
# memory never exits.
set -u
wait_for=${1:?seconds to wait}
out=${2:-build/jvm-logs}
pattern=${EVIDENCE_PATTERN:-GradleWorkerMain}
bound=${EVIDENCE_BOUND:-90}
total=${EVIDENCE_TOTAL:-240}
sleep "$wait_for"
if [ -n "${EVIDENCE_QUIET_FILE:-}" ] && [ -n "${EVIDENCE_QUIET:-}" ]; then
  mtime() { stat -c %Y "$1" 2> /dev/null || stat -f %m "$1" 2> /dev/null || date +%s; }
  while :; do
    [ -e "$EVIDENCE_QUIET_FILE" ] || break
    [ $(( $(date +%s) - $(mtime "$EVIDENCE_QUIET_FILE") )) -ge "$EVIDENCE_QUIET" ] && break
    sleep "${EVIDENCE_POLL:-15}"
  done
fi
mkdir -p "$out"
out=$(cd "$out" && pwd)
deadline=$(( $(date +%s) + total ))
# One jcmd command, bounded by what is left of the total: once it is used up, nothing more is asked.
ask() {
  local left=$(( deadline - $(date +%s) ))
  [ "$left" -ge 1 ] || { echo "(evidence budget of ${total}s used up: not asked: $*)" >&2; return 1; }
  local cap=$bound
  [ "$left" -lt "$cap" ] && cap=$left
  # Windows has a timeout.exe of its own that is not this one: only GNU's is used.
  if timeout --version > /dev/null 2>&1; then timeout -k 5 "$cap" jcmd "$@"; else jcmd "$@"; fi
}
# The Gradle test workers, by the JVMs jcmd lists: a pid and its main class and arguments on a line.
workers() { jcmd -l 2>/dev/null | grep -E -- "$pattern" | grep -v -- "jcmd" | awk '{print $1}'; }
alive() { jcmd -l 2>/dev/null | awk -v p="$1" '$1 == p { found = 1 } END { exit !found }'; }
# TERM where there is one; Git Bash's kill cannot name a Windows pid, taskkill can.
stop() {
  if command -v taskkill > /dev/null 2>&1; then taskkill //PID "$1" //T //F > /dev/null 2>&1 || true; else kill -"${2:-TERM}" "$1" 2>/dev/null || true; fi
}
# Linux: what the kernel holds for a process: its sockets with the bytes waiting on both ends, what each thread waits in, and what its epoll
# descriptors ask for. It tells "the bytes are here and nobody asks for them" from "nobody sent".
kernel() {
  local t f l
  echo "== sockets"; command -v ss > /dev/null 2>&1 && ss -atinpe 2>/dev/null | grep -A1 "pid=$1,"
  for t in "/proc/$1/task"/*; do echo "== thread ${t##*/} $(cat "$t/comm") wchan=$(cat "$t/wchan") syscall=$(cat "$t/syscall" 2>&1)"; done
  for f in "/proc/$1/fdinfo"/*; do
    l=$(readlink "/proc/$1/fd/${f##*/}")
    case "$l" in *eventpoll* | *eventfd*) echo "== fd ${f##*/} $l"; grep -E '^(tfd|eventfd-count)' "$f" ;; esac
  done
}
pids=$(workers || true)
for p in $pids; do
  echo "===== HANG: worker pid=$p ====="
  ask "$p" Thread.print -l 2>&1 | tee "$out/threads-$p.txt"
  ask "$p" GC.class_histogram > "$out/histogram-$p.txt" 2>&1
  echo "===== HANG: the heap's largest classes, pid=$p ====="
  head -25 "$out/histogram-$p.txt"
  [ -d "/proc/$p/task" ] && kernel "$p" > "$out/kernel-$p.txt" 2>&1
  ask "$p" JFR.dump "filename=$out/jfr-hang-$p.jfr" 2>&1 | tail -2
  used=$(ask "$p" GC.heap_info 2>/dev/null | sed -nE 's/.*total( reserved)? ([0-9]+)K.*used ([0-9]+)K.*/\2 \3/p' | head -1)
  max=$(ask "$p" VM.flags 2>/dev/null | tr ' ' '\n' | sed -nE 's/^-XX:MaxHeapSize=([0-9]+)$/\1/p')
  echo "heap: ${used:-unknown} (total used, KiB), max ${max:-unknown} B"
  if [ -n "$used" ] && [ -n "$max" ] && [ $((${used##* } * 1024 * 100 / max)) -ge "${HEAP_DUMP_AT:-85}" ]; then
    ask "$p" GC.heap_dump -gz=1 "$out/heap-$p.hprof.gz" 2>&1 | tail -1
  fi
done
[ -z "$pids" ] && exit 0
# Said before it is done, as an annotation: the worker's own end is only an exit value 143 in Gradle's words, which reads as if the machine had
# stopped it (run 51134408944, timingSensitiveTest), and the run summary names what we stopped from this line.
if [ -n "${EVIDENCE_QUIET_FILE:-}" ] && [ -n "${EVIDENCE_QUIET:-}" ]; then why="the step printed nothing for ${EVIDENCE_QUIET} s"; else why="${wait_for} s had passed since the step began, whether its tests were getting on or not"; fi
echo "::error title=Stopped by our hang watchdog::test-hang-evidence.sh stopped the test worker(s) $(echo $pids): ${why}. Tests they had not reached did not run; their stacks are in ${out##*/}/threads-<pid>.txt"
for p in $pids; do stop "$p" TERM; done
for _ in $(seq 1 "${EVIDENCE_GRACE:-20}"); do
  left=0
  for p in $pids; do alive "$p" && left=1; done
  [ $left = 0 ] && exit 0
  sleep 1
done
echo "workers still alive after TERM: killed"
for p in $pids; do stop "$p" KILL; done
exit 0
