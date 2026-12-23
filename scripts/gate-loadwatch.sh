#!/usr/bin/env bash
# Ends, and so tells whoever started it, when this machine has been overloaded for about two minutes; says how loaded it was, whether a CI
# job of another project ran meanwhile, and which processes used the CPU. Reads only.
#
#   scripts/gate-loadwatch.sh <log file>
#
# Overloaded: under 10 % idle, or under 20 % while a CI job runs, in 4 readings in a row, one each 30 s. One line a reading goes to the log.
# GATE_LOAD names another command for the reading (the tests' numbers), GATE_LOADWATCH_POLL the pause between two.
set -uo pipefail
[ $# -eq 1 ] || { echo "usage: $0 <log file>" >&2; exit 2; }
log="$1" low=0
load="${GATE_LOAD:-$(cd "$(dirname "$0")" && pwd)/gate-load.sh}"
while :; do
  reading="$("$load" 10)"
  idle="$(sed -n 's/.*idle=\([0-9]*\).*/\1/p' <<<"$reading")"
  limit=10; case "$reading" in *ci=1*) limit=20 ;; esac
  echo "$(date +%H:%M:%S) $reading" >>"$log"
  # A reading that failed says nothing either way.
  if [ -n "$idle" ]; then if [ "$idle" -lt "$limit" ]; then low=$((low + 1)); else low=0; fi; fi
  if [ "$low" -ge 4 ]; then
    echo "OVERLOADED: under $limit % idle in 4 readings in a row"
    tail -6 "$log"
    ps -axo pcpu=,pid=,command= | sort -rn | head -12 | cut -c1-170
    exit 0
  fi
  sleep "${GATE_LOADWATCH_POLL:-20}"
done
