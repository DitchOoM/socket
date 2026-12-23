#!/usr/bin/env bash
#
# scripts/gate-load.sh (one reading of a machine's room) with a stub top and ps, and scripts/gate-loadwatch.sh with injected readings.
set -uo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"
tmp="$(cd "$(mktemp -d)" && pwd -P)"
trap 'rm -rf "$tmp"' EXIT
pass=0 fail=0
check() { if [ "$2" -eq 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; echo "${OUT:-}"; fail=$((fail + 1)); fi; }
mkdir "$tmp/bin"
cat >"$tmp/bin/top" <<STUB
#!/usr/bin/env bash
echo "CPU usage: 90.0% user, 9.0% sys, 1.0% idle"
cat "$tmp/top"
STUB
printf '#!/usr/bin/env bash\ncat "%s"\n' "$tmp/ps" >"$tmp/bin/ps"
chmod +x "$tmp/bin"/*
reads() { PATH="$tmp/bin:$PATH" GATE_HOST_OS=Darwin "$root/scripts/gate-load.sh"; }

: >"$tmp/ps"; echo "CPU usage: 10.12% user, 5.1% sys, 84.78% idle" >"$tmp/top"
OUT="$(reads)"; check "a Mac: the last sample of top, in whole percent" "$([ "$OUT" = "idle=84 ci=0 need=25" ] && echo 0 || echo 1)"
echo "/x/bin/Runner.Worker spawnclient 1 2" >"$tmp/ps"
OUT="$(reads)"; check "a CI job runs: 40 % is needed" "$([ "$OUT" = "idle=84 ci=1 need=40" ] && echo 0 || echo 1)"
echo "/bin/zsh -c grep /x/bin/Runner.Worker" >"$tmp/ps"
OUT="$(reads)"; check "a command that mentions the worker is no job" "$([ "$OUT" = "idle=84 ci=0 need=25" ] && echo 0 || echo 1)"
echo "top: failed" >"$tmp/top"
OUT="$(reads)"; check "an unreadable top is said, not taken for 0 or 100" "$([ "$OUT" = "idle=? ci=0 need=25" ] && echo 0 || echo 1)"
if [ -r /proc/stat ]; then
  OUT="$("$root/scripts/gate-load.sh")"; check "Linux: a number from /proc/stat" "$(grep -qE '^idle=[0-9]+ ci=[01] need=[0-9]+$' <<<"$OUT" && echo 0 || echo 1)"
fi

# The watcher: one reading a line, then it would run on for ever, so the stub ends it with a mark.
cat >"$tmp/bin/load" <<STUB
#!/usr/bin/env bash
line="\$(head -1 "$tmp/loads")"
[ -n "\$line" ] || { touch "$tmp/ran-out"; kill "\$PPID" 2>/dev/null; exit 1; }
tail -n +2 "$tmp/loads" >"$tmp/loads.new"; mv "$tmp/loads.new" "$tmp/loads"
echo "\$line"
STUB
chmod +x "$tmp/bin/load"
watch() { printf '%s\n' "$@" >"$tmp/loads"; rm -f "$tmp/ran-out"; OUT="$(GATE_LOAD="$tmp/bin/load" GATE_LOADWATCH_POLL=0 "$root/scripts/gate-loadwatch.sh" "$tmp/log" 2>/dev/null)"; }
watch "idle=9 ci=0" "idle=5 ci=0" "idle=0 ci=0" "idle=9 ci=0"
check "four readings under 10 %: overloaded" "$(grep -q '^OVERLOADED: under 10 %' <<<"$OUT" && echo 0 || echo 1)"
watch "idle=9 ci=0" "idle=5 ci=0" "idle=10 ci=0" "idle=9 ci=0" "idle=9 ci=0" "idle=9 ci=0"
check "a better reading in between starts the count again" "$([ -z "$OUT" ] && [ -e "$tmp/ran-out" ] && echo 0 || echo 1)"
watch "idle=19 ci=1" "idle=19 ci=1" "idle=? ci=1" "idle=15 ci=1" "idle=19 ci=1"
check "with a CI job the limit is 20 %; an unreadable one neither counts nor resets" "$(grep -q '^OVERLOADED: under 20 %' <<<"$OUT" && echo 0 || echo 1)"

echo "$pass passed, $fail failed"
[ "$fail" -eq 0 ]
