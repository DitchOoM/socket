#!/usr/bin/env bash
#
# Tests for memory-watch.sh: the words are in the log before the machine is gone, and a machine with room is not warned about.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
script="$here/../memory-watch.sh"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
pass=0
fail=0

check() { # <name> <0 or 1: the last command's status>
  if [ "$2" = 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; sed 's/^/    /' "$tmp/out"; fail=$((fail + 1)); fi
}

meminfo() { # <available MiB>, replaced in one step so that no half-written file is read
  printf 'MemTotal: %d kB\nMemFree: 1 kB\nMemAvailable: %d kB\nSwapFree: %d kB\n' $((16000 * 1024)) $(($1 * 1024)) $((3 * 1024)) >"$tmp/next"
  mv "$tmp/next" "$tmp/meminfo"
}

start() { MEMORY_WATCH_MEMINFO="$tmp/meminfo" MEMORY_WATCH_PERIOD="${1:-0.02}" bash "$script" >"$tmp/out" 2>&1 & watch=$!; }
stop() { kill "$watch"; wait "$watch"; }
said() { # <text>: waits until it is in the log; the watch runs until then, so nothing here depends on speed
  until grep -qF "$1" "$tmp/out"; do kill -0 "$watch" 2>/dev/null || return 1; sleep 0.02; done
}

meminfo 900
start
said "RUNNING OUT OF MEMORY: 900 of 16000 MiB available, 3 MiB swap free"
check "low memory is said while the build still runs" $?
meminfo 400
said "RUNNING OUT OF MEMORY: 400 of 16000 MiB"
check "said again once half of that is gone" $?
meminfo 8000
stop
check "ends well when the build ends" $?
[ "$(grep -c 'RUNNING OUT' "$tmp/out")" = 2 ]
check "one warning for each step down, not one for each look" $?
grep -qF "memory: at least 400 of 16000 MiB stayed available" "$tmp/out"
check "the end names the least memory there was, not the last" $?

meminfo 5000
start 600
until pgrep -P "$watch" >/dev/null; do kill -0 "$watch" 2>/dev/null || break; sleep 0.02; done # it has looked, and waits for the next look
stop
! grep -q "RUNNING OUT" "$tmp/out" && grep -qF "memory: at least 5000 of 16000 MiB" "$tmp/out"
check "a machine with room gets no warning" $?

MEMORY_WATCH_MEMINFO="$tmp/none" bash "$script" >"$tmp/out" 2>&1 && [ ! -s "$tmp/out" ]
check "a host without /proc/meminfo: silent" $?

# As CI meets it: beside the build of gradle-retry.sh. The fake build ends only when it has seen the words.
meminfo 300
cat >"$tmp/gradlew" <<GRADLEW
#!/usr/bin/env bash
until grep -qF "RUNNING OUT OF MEMORY: 300 of" "$tmp/out"; do sleep 0.02; done
echo "BUILD SUCCESSFUL"
GRADLEW
chmod +x "$tmp/gradlew"
: >"$tmp/out"
(cd "$tmp" && MEMORY_WATCH_MEMINFO="$tmp/meminfo" RUNNER_TEMP="$tmp" timeout 60 bash "$here/../gradle-retry.sh" help) >"$tmp/out" 2>&1
status=$?
[ "$status" = 0 ] && grep -qF "BUILD SUCCESSFUL" "$tmp/out" && grep -qF "memory: at least 300 of" "$tmp/out"
check "gradle-retry.sh runs it beside the build and ends it with the build" $?

echo "$pass passed, $fail failed"
[ "$fail" -eq 0 ]
