#!/usr/bin/env bash
#
# What a slow runner looked like, and a hang watchdog that fits inside the job's own budget.
#
#   start                    record the job's start time and sample the runner every RUNNER_HEALTH_PERIOD seconds
#   stop                     end the sampler that `start` began
#   report                   print the samples and warn when the disk or CPU was starved (run with `if: always()`)
#   hang-wait <cap> <job-min> seconds to wait before dumping thread stacks: <cap>, or less when the job's timeout
#                            would arrive first
#
# Why: run 43918562845's "QUIC quiche JVM (JDK 17 / JNI)" spent 21 of its 40 minutes before its test step began
# (an apt install of 15 minutes where its siblings took one, dpkg's "Reading database" crawling for minutes, docker
# image pulls taking ten), then the job timeout cancelled it. The test step's lid (24 min) and its 20-minute hang
# dump both counted from the step's start, so neither fired and the log held no stack and no sign of why the host
# was slow. The samples name a starved disk; the shortened wait puts the stacks into the log first.
#
# Never fails the job.
set -uo pipefail

period="${RUNNER_HEALTH_PERIOD:-20}"
dir="${RUNNER_TEMP:-/tmp}"
log="$dir/runner-health.log"
pidfile="$dir/runner-health.pid"

pressure() { # <file>: the avg10 of the "some" line, or nothing where the kernel has no pressure files
  [ -r "$1" ] && sed -n 's/^some avg10=\([0-9.]*\).*/\1/p' "$1"
}

sample() {
  {
    printf '%s io=%s cpu=%s mem=%s load=%s' "$(date -u +%H:%M:%S)" "$(pressure /proc/pressure/io)" \
      "$(pressure /proc/pressure/cpu)" "$(pressure /proc/pressure/memory)" "$(cut -d' ' -f1 /proc/loadavg 2>/dev/null)"
    printf ' disk=%s\n' "$(df -P / 2>/dev/null | awk 'NR == 2 { print $5 }')"
  } >>"$log"
}

case "${1:-}" in
  start)
    [ -n "${GITHUB_ENV:-}" ] && echo "JOB_STARTED_AT=$(date +%s)" >>"$GITHUB_ENV"
    : >"$log"
    ( while true; do sample; sleep "$period"; done ) >/dev/null 2>&1 &
    echo "$!" >"$pidfile"
    disown 2>/dev/null || true
    ;;
  stop)
    [ -s "$pidfile" ] && kill "$(cat "$pidfile")" 2>/dev/null
    rm -f "$pidfile"
    ;;
  report)
    [ -s "$log" ] || { echo "no runner health samples"; exit 0; }
    echo "::group::runner health (time, I/O, CPU and memory stall % over 10 s, load, root disk used)"
    tail -n 150 "$log"
    echo "::endgroup::"
    # Starved means STARVED_SAMPLES samples in a row at 40% or more. A single sample that high is a cache
    # extract or a cold JVM reading its jars, which every job does at start and which explains no slow phase.
    read -r worst run from to <<<"$(sed -n 's/^\([^ ]*\) io=\([0-9.]*\) .*/\1 \2/p' "$log" | awk -v need="${STARVED_SAMPLES:-3}" '
      $2 >= 40 { if (n == 0) first = $1; n++; if ($2 > peak) peak = $2
                 if (n >= need && n > best) { best = n; worst = peak; from = first; to = $1 }; next }
      { n = 0; peak = 0 }
      END { if (best) print worst, best, from, to }')"
    if [ -n "${worst:-}" ]; then
      echo "::warning title=Runner disk starved::tasks waited on I/O for ${run} samples in a row (${from}-${to} UTC), up to ${worst}% of a 10 s window; a slow phase in that stretch is the host's, not the commit's."
    fi
    ;;
  hang-wait)
    cap="${2:?cap seconds}"; job_min="${3:?job minutes}"
    elapsed=$(( $(date +%s) - ${JOB_STARTED_AT:-$(date +%s)} ))
    left=$(( job_min * 60 - elapsed - 180 ))
    if [ "$left" -lt "$cap" ]; then cap=$left; fi
    [ "$cap" -ge 1 ] || cap=1
    echo "$cap"
    ;;
  *)
    echo "usage: $0 start | stop | report | hang-wait <cap-seconds> <job-minutes>" >&2
    exit 2
    ;;
esac
