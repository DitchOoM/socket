#!/usr/bin/env bash
#
# Says in the log, in words, that a Linux machine is running out of memory, while it still can.
#
#   memory-watch.sh &    watches until it gets SIGTERM, then prints the least memory that was available
#
# A hosted runner that runs out of memory dies with the job: the step ends in exit 143 and "The runner has received a
# shutdown signal", and no later step or artifact exists to say why (run 51362706208, twice). Lines already written to the
# step's log do arrive, so the warning is printed when available memory first falls under MEMORY_WATCH_WARN_MIB (1024), and
# again at each halving, with the largest processes. It decides nothing: the build goes on.
#
# gradle-retry.sh runs it beside every build. Silent on a host without /proc/meminfo (macOS). MEMORY_WATCH_MEMINFO and
# MEMORY_WATCH_PERIOD are for tests/memory-watch.test.sh.
set -uo pipefail

meminfo="${MEMORY_WATCH_MEMINFO:-/proc/meminfo}"
warn="${MEMORY_WATCH_WARN_MIB:-1024}"
[ -r "$meminfo" ] || exit 0

total=0 available=0 swap_free=0 least=""

look() { # sets total, available and swap_free, in MiB
  local key value _
  while read -r key value _; do
    case "$key" in
      MemTotal:) total=$((value / 1024)) ;;
      MemAvailable:) available=$((value / 1024)) ;;
      SwapFree:) swap_free=$((value / 1024)) ;;
    esac
  done <"$meminfo"
  if [ -z "$least" ] || [ "$available" -lt "$least" ]; then least="$available"; fi
}

summary() {
  look
  echo "memory: at least $least of $total MiB stayed available during this build"
  exit 0
}
trap summary TERM

while :; do
  look
  if [ "$available" -lt "$warn" ]; then
    echo "::warning::RUNNING OUT OF MEMORY: $available of $total MiB available, $swap_free MiB swap free. If the job ends here with exit 143 or 'The runner has received a shutdown signal', this is why. Largest processes (MiB):"
    # In a shell of its own: SIGTERM while this one sets the pipes up left it with the end that `sort` writes to, each waiting for the other.
    (ps -A -o rss=,pid=,comm= 2>/dev/null | sort -nr | head -n 4 | awk '{ printf "  %d pid %s %s\n", $1 / 1024, $2, $3 }')
    warn=$((available / 2))
  fi
  # In the background, so that SIGTERM ends the wait at once.
  sleep "${MEMORY_WATCH_PERIOD:-2}" >/dev/null 2>&1 &
  wait "$!"
done
