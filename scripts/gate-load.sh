#!/usr/bin/env bash
# Is there room for one more gate on this machine? One reading, over [seconds] (1 without it):
#
#   scripts/gate-load.sh [seconds]      ->  idle=<whole %, or ?> ci=<0|1> need=<%>
#
# idle  the CPU's idle share (top on a Mac, /proc/stat on Linux; never the load average, which macOS inflates with waiting threads)
# ci    1 while a CI job runs here: the Runner.Worker process of a GitHub runner lives as long as its job. It is another project's, since
#       socket has no runner of its own, and it goes first
# need  how much must be idle before a gate starts: 25, or 40 while a CI job runs (GATE_IDLE_NEED, GATE_IDLE_NEED_CI)
#
# Read by gate-snapshot.sh before it starts Gradle, by gate-host.sh when it chooses a machine (the text of this file runs there over
# ssh, so it stands alone) and by gate-loadwatch.sh.
seconds="${1:-1}"
if [ "${GATE_HOST_OS:-$(uname -s)}" = Darwin ]; then
  idle="$(top -l 2 -n 0 -s "$seconds" 2>/dev/null | grep 'CPU usage' | sed -n 2p | sed -E 's/.* ([0-9]+)(\.[0-9]+)?% idle.*/\1/')"
else
  read -r _ u1 n1 s1 i1 w1 q1 sq1 st1 _ </proc/stat
  sleep "$seconds"
  read -r _ u2 n2 s2 i2 w2 q2 sq2 st2 _ </proc/stat
  total=$(((u2 + n2 + s2 + i2 + w2 + q2 + sq2 + st2) - (u1 + n1 + s1 + i1 + w1 + q1 + sq1 + st1)))
  if [ "$total" -gt 0 ]; then idle=$((100 * ((i2 + w2) - (i1 + w1)) / total)); else idle=100; fi
fi
case "$idle" in '' | *[!0-9]*) idle='?' ;; esac
ci=0 need="${GATE_IDLE_NEED:-25}"
# The program itself, not a command line that mentions it.
if [ -n "$(ps -axo command= 2>/dev/null | awk '$1 ~ /\/Runner\.Worker$/')" ]; then ci=1 need="${GATE_IDLE_NEED_CI:-40}"; fi
echo "idle=$idle ci=$ci need=$need"
