#!/usr/bin/env bash
# Keeps what a hung test run knows, then stops it so the step ends by itself and the uploads after it run.
#
#   test-hang-evidence.sh <seconds to wait> [output dir]
#
# Run in the background beside the Gradle call, with a wait shorter than the step's timeout-minutes. After the wait,
# for every Gradle test worker, each bounded so a JVM that cannot answer costs time and not the evidence of the next:
#   threads-<pid>.txt    every thread with its locks (also printed into the job's log)
#   histogram-<pid>.txt  what the heap holds, by class
#   jfr-hang-<pid>.jfr   the running Flight Recorder recording, when there is one
#   heap-<pid>.hprof.gz  the heap, only when over HEAP_DUMP_AT percent (default 85) of it is used
# A worker still alive EVIDENCE_GRACE seconds (default 20) after TERM is killed: one short of memory never exits.
set -u
wait_for=${1:?seconds to wait}
out=${2:-build/jvm-logs}
pattern=${EVIDENCE_PATTERN:-GradleWorkerMain}
bound=${EVIDENCE_BOUND:-90}
sleep "$wait_for"
mkdir -p "$out"
out=$(cd "$out" && pwd)
ask() { timeout -k 5 "$bound" jcmd "$@"; }
pids=$(pgrep -f "$pattern" || true)
for p in $pids; do
  echo "===== HANG: worker pid=$p ====="
  ask "$p" Thread.print -l 2>&1 | tee "$out/threads-$p.txt"
  ask "$p" GC.class_histogram > "$out/histogram-$p.txt" 2>&1
  echo "===== HANG: the heap's largest classes, pid=$p ====="
  head -25 "$out/histogram-$p.txt"
  ask "$p" JFR.dump "filename=$out/jfr-hang-$p.jfr" 2>&1 | tail -2
  used=$(ask "$p" GC.heap_info 2>/dev/null | sed -nE 's/.*total( reserved)? ([0-9]+)K.*used ([0-9]+)K.*/\2 \3/p' | head -1)
  max=$(ask "$p" VM.flags 2>/dev/null | tr ' ' '\n' | sed -nE 's/^-XX:MaxHeapSize=([0-9]+)$/\1/p')
  echo "heap: ${used:-unknown} (total used, KiB), max ${max:-unknown} B"
  if [ -n "$used" ] && [ -n "$max" ] && [ $((${used##* } * 1024 * 100 / max)) -ge "${HEAP_DUMP_AT:-85}" ]; then
    ask "$p" GC.heap_dump -gz=1 "$out/heap-$p.hprof.gz" 2>&1 | tail -1
  fi
done
[ -z "$pids" ] && exit 0
# shellcheck disable=SC2086
kill -TERM $pids 2>/dev/null
for _ in $(seq 1 "${EVIDENCE_GRACE:-20}"); do
  alive=0
  for p in $pids; do kill -0 "$p" 2>/dev/null && alive=1; done
  [ $alive = 0 ] && exit 0
  sleep 1
done
echo "workers still alive after TERM: killed"
# shellcheck disable=SC2086
kill -KILL $pids 2>/dev/null
exit 0
