#!/usr/bin/env bash
#
# Tests for scripts/android-bluetooth-off.sh: Bluetooth goes off and its stack's process has exited before
# the tests start, on an image that has a Bluetooth stack; an image without one is left alone.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
# shellcheck source=scripts/android-bluetooth-off.sh
source "$here/../../../scripts/android-bluetooth-off.sh"
pass=0
fail=0
ok() { echo "ok: $1"; pass=$((pass + 1)); }
bad() { echo "FAIL: $1"; shift; for l in "$@"; do printf '    %s\n' "$l"; done; fail=$((fail + 1)); }
sleep() { SECONDS=$((SECONDS + 1)); }
timeout() { shift; "$@"; }

# A fake device. SERVICE is what `service check` answers; the stack's process answers `pidof` for the first
# ALIVE_POLLS polls after `disable` (or forever when NEVER_EXITS=1); DISABLE_FAILS=1 makes `disable` fail.
# Every command is appended to $tmp/ran, since the fake runs in command substitutions.
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
adb() {
  echo "$*" >>"$tmp/ran"
  case "$*" in
    "shell service check bluetooth_manager") printf 'Service bluetooth_manager: %s\r\n' "$SERVICE" ;;
    "shell cmd bluetooth_manager disable")
      if [ "${DISABLE_FAILS:-0}" = "1" ]; then echo "cmd: Can't find service: bluetooth_manager"; return 255; fi
      echo "disable: Success"
      ;;
    "shell cmd bluetooth_manager wait-for-state:STATE_OFF") echo "wait-for-state:STATE_OFF: Success" ;;
    "shell pidof com.android.bluetooth || echo none")
      local polls
      polls=$(($(cat "$tmp/polls") + 1))
      echo "$polls" >"$tmp/polls"
      if [ "${NEVER_EXITS:-0}" = "1" ] || [ "$polls" -le "${ALIVE_POLLS:-0}" ]; then printf '1009\r\n'; else printf 'none\r\n'; fi
      ;;
    "shell settings get global bluetooth_on") printf '0\r\n' ;;
    *) echo "unexpected adb $*" >&2; return 1 ;;
  esac
}
reset() { : >"$tmp/ran"; echo 0 >"$tmp/polls"; }

reset
SERVICE=found ALIVE_POLLS=2
out=$(bluetooth_off_settled 35 30)
status=$?
if [ "$status" = "0" ] && grep -qF 'off (bluetooth_on=0), com.android.bluetooth has exited' <<<"$out" && [ "$(cat "$tmp/polls")" = "3" ]; then
  ok "Bluetooth goes off and the call returns once the stack's process has exited"
else
  bad "the stack's exit was not waited for (status $status, polls $(cat "$tmp/polls"))" "$out"
fi
if grep -qx 'shell cmd bluetooth_manager wait-for-state:STATE_OFF' "$tmp/ran"; then
  ok "the adapter's STATE_OFF is waited for"
else
  bad "STATE_OFF was not waited for" "$(cat "$tmp/ran")"
fi

reset
SERVICE="not found"
out=$(bluetooth_off_settled 28 30)
status=$?
if [ "$status" = "0" ] && grep -qF 'no Bluetooth stack' <<<"$out" && ! grep -q 'cmd bluetooth_manager' "$tmp/ran"; then
  ok "an image without a Bluetooth stack is left alone"
else
  bad "an image without Bluetooth was touched (status $status)" "$out" "$(cat "$tmp/ran")"
fi

reset
SERVICE=found NEVER_EXITS=1
out=$(bluetooth_off_settled 36 5)
status=$?
NEVER_EXITS=0
if [ "$status" = "1" ] && grep -qF 'com.android.bluetooth (pid 1009) still runs after 5s' <<<"$out"; then
  ok "a stack that does not exit within the budget is reported with its pid"
else
  bad "a stack that never exited was not reported (status $status)" "$out"
fi

reset
SERVICE=found DISABLE_FAILS=1
out=$(bluetooth_off_settled 35 30)
status=$?
DISABLE_FAILS=0
if [ "$status" = "1" ] && grep -qF "\`cmd bluetooth_manager disable\` failed: cmd: Can't find service" <<<"$out"; then
  ok "a failed disable is reported with what the device said"
else
  bad "a failed disable was not reported (status $status)" "$out"
fi

reset
SERVICE="garbled"
out=$(bluetooth_off_settled 35 30)
status=$?
if [ "$status" = "1" ] && grep -qF 'answered neither found nor not found' <<<"$out"; then
  ok "an unreadable service check is a failure, not a guess"
else
  bad "an unreadable service check was taken as an answer (status $status)" "$out"
fi

echo "---"
echo "$pass passed, $fail failed"
[ "$fail" -eq 0 ]
