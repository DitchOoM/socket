#!/usr/bin/env bash
#
# Sourced by scripts/android-emulator-tests.sh; tested by .github/scripts/tests/android-bluetooth-off.test.sh.
#
# Bluetooth is off for the whole run. The Bluetooth stack's process exits whenever Bluetooth goes off, and
# airplane mode turns Bluetooth off, so on an image with a Bluetooth stack (API 35 and 36 here) every
# airplane-mode test ended `com.android.bluetooth` mid-run: `BluetoothManagerService: unbindAndFinish()`,
# then `ActivityManager: Process com.android.bluetooth (pid N) has died`, an orderly exit with no tombstone.
# With Bluetooth off before the first test, airplane mode has nothing to turn off and the stack is never
# started again. The API 28 and 29 images have no Bluetooth stack at all.

# Turns Bluetooth off and returns once the adapter reports STATE_OFF and the stack's process has exited.
# Prints what it found; returns 1 with the reason when either did not happen within $2 seconds.
bluetooth_off_settled() {
  local api="$1" budget="$2" deadline found out pid="" state
  found=$({ timeout 20 adb shell service check bluetooth_manager 2>&1 || true; } | tr -d '\r')
  case "$found" in
    *": not found"*)
      echo "Bluetooth (API ${api}): this image has no Bluetooth stack, nothing to turn off"
      return 0
      ;;
    *": found"*) ;;
    *)
      echo "Bluetooth (API ${api}): \`service check bluetooth_manager\` answered neither found nor not found: ${found:-no answer}"
      return 1
      ;;
  esac
  if ! out=$(timeout 30 adb shell cmd bluetooth_manager disable 2>&1); then
    echo "Bluetooth (API ${api}): \`cmd bluetooth_manager disable\` failed: $(tr -d '\r' <<<"$out")"
    return 1
  fi
  if ! out=$(timeout 30 adb shell cmd bluetooth_manager wait-for-state:STATE_OFF 2>&1); then
    echo "Bluetooth (API ${api}): the adapter did not reach STATE_OFF: $(tr -d '\r' <<<"$out")"
    return 1
  fi
  deadline=$((SECONDS + budget))
  while :; do
    # `pidof` exits 1 when nothing runs; the echo keeps that apart from adb itself failing.
    if ! pid=$(timeout 10 adb shell 'pidof com.android.bluetooth || echo none' 2>&1); then
      echo "Bluetooth (API ${api}): adb did not answer while waiting for the stack to exit: $(tr -d '\r' <<<"$pid")"
      return 1
    fi
    pid=$(tr -d '\r' <<<"$pid")
    [ "$pid" = "none" ] && break
    if [ "$SECONDS" -ge "$deadline" ]; then
      echo "Bluetooth (API ${api}): off, but com.android.bluetooth (pid ${pid}) still runs after ${budget}s"
      return 1
    fi
    sleep 1
  done
  state=$({ timeout 10 adb shell settings get global bluetooth_on 2>&1 || true; } | tr -d '\r')
  echo "Bluetooth (API ${api}): off (bluetooth_on=${state}), com.android.bluetooth has exited; airplane mode leaves it off"
}
