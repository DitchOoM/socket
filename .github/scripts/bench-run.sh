#!/usr/bin/env bash
# Runs a benchmark command and ends it, with evidence, when a benchmark stands still.
#
#   bench-run.sh <evidence dir> <log> <command...>
#
# JMH's own limit is 10 minutes an iteration and an interrupt, which a thread inside a class initialiser never sees: two hung forks took the
# whole 75 minutes of their jobs and left nothing (runs 52766209855 and 52616127361). JMH prints a line for every iteration, about one a second, so a
# fork that is there while the log has not grown for BENCH_QUIET seconds (default 120) hangs, however slow the machine is. Then
# test-hang-evidence.sh keeps its threads, heap histogram and kernel state in <evidence dir> and ends the fork; this ends <command> and
# exits 1, naming the benchmark. A silence with no fork (a compile) is no hang. Otherwise the exit status is <command>'s.
set -u
evidence=${1:?evidence dir}
log=${2:?log}
shift 2
here="$(cd "$(dirname "$0")" && pwd)"
export EVIDENCE_PATTERN=${BENCH_FORK_PATTERN:-org.openjdk.jmh.runner.ForkedMain}
export EVIDENCE_QUIET_FILE=$log EVIDENCE_QUIET=${BENCH_QUIET:-120} EVIDENCE_POLL=${EVIDENCE_POLL:-5}
mkdir -p "$evidence"
: > "$log"
"$@" > "$log" 2>&1 &
command=$!
tail -n +1 -f "$log" &
shown=$!
hung() { compgen -G "$evidence/threads-*.txt" > /dev/null; }
rc=""
while [ -z "$rc" ]; do
  "$here/test-hang-evidence.sh" 1 "$evidence" &
  watch=$!
  while kill -0 "$watch" 2> /dev/null && kill -0 "$command" 2> /dev/null; do sleep 1; done
  if hung; then
    wait "$watch"
    stood=$(grep -E '^… |^# Benchmark:' "$log" | tail -1)
    echo "::error title=A benchmark hung::nothing printed for ${EVIDENCE_QUIET} s in: ${stood:-unknown}. Its stacks are in ${evidence##*/}/threads-<pid>.txt"
    kill "$command" 2> /dev/null
    wait "$command" 2> /dev/null
    rc=1
  elif ! kill -0 "$command" 2> /dev/null; then
    kill "$watch" 2> /dev/null
    wait "$command"
    rc=$?
  fi
done
sleep 1
kill "$shown" 2> /dev/null
exit "$rc"
