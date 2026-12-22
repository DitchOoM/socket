#!/usr/bin/env bash
# One line for a job's log: the Gradle daemon's peak heap and the host's lowest free memory, so that a heap setting is chosen by numbers.
#
#   daemon-memory-line.sh sample <file> &     (background, sampled every 10 s until killed)
#   daemon-memory-line.sh report <file>       (prints: memory: daemon heap peak ... MiB, host free memory low ... MiB)
#
# macOS only (vm_stat, jcmd); anywhere else the line says it measured nothing.
set -uo pipefail

mode="${1:-}"
file="${2:-}"
[ -n "$mode" ] && [ -n "$file" ] || { echo "usage: $0 sample|report <file>" >&2; exit 2; }

case "$mode" in
  sample)
    : >"$file"
    while true; do
      free_mib=""
      if command -v vm_stat >/dev/null 2>&1; then
        page=$(vm_stat | sed -n 's/.*page size of \([0-9]*\) bytes.*/\1/p')
        free_pages=$(vm_stat | awk '/Pages free|Pages inactive|Pages speculative/ {gsub(/\./, "", $NF); s += $NF} END {print s + 0}')
        [ -n "$page" ] && free_mib=$((free_pages * page / 1048576))
      fi
      used_mib=""
      for pid in $(pgrep -f 'GradleDaemon' 2>/dev/null); do
        # `jcmd GC.heap_info` prints "garbage-first heap total reserved 1835008K, committed 1835008K, used 1769697K"
        kib=$(jcmd "$pid" GC.heap_info 2>/dev/null | sed -n 's/.*used \([0-9]*\)K.*/\1/p' | head -1)
        [ -n "$kib" ] && used_mib=$((kib / 1024))
      done
      echo "${used_mib:--} ${free_mib:--}" >>"$file"
      sleep 10
    done
    ;;
  report)
    if [ ! -s "$file" ]; then echo "memory: nothing was measured"; exit 0; fi
    awk '
      $1 != "-" && ($1 + 0) > heap { heap = $1 + 0; seen_heap = 1 }
      $2 != "-" && (!seen_free || ($2 + 0) < low) { low = $2 + 0; seen_free = 1 }
      END {
        printf "memory: daemon heap peak %s MiB, host free memory low %s MiB (%d samples, 10 s apart)\n",
          seen_heap ? heap : "unmeasured", seen_free ? low : "unmeasured", NR
      }' "$file"
    ;;
  *)
    echo "usage: $0 sample|report <file>" >&2
    exit 2
    ;;
esac
