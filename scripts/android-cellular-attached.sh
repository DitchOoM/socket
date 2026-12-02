#!/usr/bin/env bash
#
# Sourced by scripts/android-emulator-tests.sh; tested by .github/scripts/tests/android-cellular-attached.test.sh.
#
# A cellular network is attached before the first test. AndroidStandbyLinkTests pins sockets to it, and on an
# image with telephony the emulator's modem attaches it during boot (MOBILE[LTE] on eth0 or radio0, beside
# Wi-Fi). It does not always: run 46789354191 (API 35) booted with Wi-Fi as network 100, no cellular network
# ever registered, and both standby tests' requests for one went unanswered minutes after boot. That is the
# emulator, not the library, so it is decided here, with the telephony state that says why.

# The cellular networks `dumpsys connectivity` lists under "Current Networks", one `network{N} on IFACE` per line.
# Reads the dump on stdin.
cellular_networks_in() {
  awk '
    /^Current Networks:/ { listing = 1; next }
    listing && /^[^ ]/ { listing = 0 }
    listing && /NetworkAgentInfo\{/ && /Transports: [A-Z|]*CELLULAR/ {
      id = "network{?}"; iface = "?"
      if (match($0, /network\{[0-9]+\}/)) id = substr($0, RSTART, RLENGTH)
      if (match($0, /InterfaceName: [^ ]+/)) iface = substr($0, RSTART + 15, RLENGTH - 15)
      print id " on " iface
    }'
}

# Why no cellular network is attached, in one line: the registry's registration and data-connection state, the
# mobile-data and airplane-mode settings, and the emulator modem's own view.
cellular_absence_reason() {
  local registry data_reg data_conn mobile_data airplane modem
  registry=$({ timeout 20 adb shell dumpsys telephony.registry 2>&1 || true; } | tr -d '\r')
  data_reg=$(grep -oE 'mDataRegState=[^,]+' <<<"$registry" | head -n 1)
  data_conn=$(grep -oE 'mDataConnectionState=-?[0-9]+' <<<"$registry" | head -n 1)
  mobile_data=$({ timeout 10 adb shell settings get global mobile_data 2>&1 || true; } | tr -d '\r')
  airplane=$({ timeout 10 adb shell settings get global airplane_mode_on 2>&1 || true; } | tr -d '\r')
  modem=$({ timeout 10 adb emu gsm status 2>&1 || true; } | tr -d '\r' | grep -E '^gsm (voice|data) state' | tr -s ' ' | paste -sd ';' -)
  echo "${data_reg:-mDataRegState unread}, ${data_conn:-mDataConnectionState unread}, mobile_data=${mobile_data:-unread}, airplane_mode_on=${airplane:-unread}, modem: ${modem:-gsm status unread}"
}

# Returns 0 once a cellular network is attached, printing it, or at once when the image has no telephony (the tests
# skip, typed, on that same capability). Returns 1 with the reason when none attached within $2 seconds, and writes
# the device's connectivity and telephony state to $3.
cellular_attached_settled() {
  local api="$1" budget="$2" capture="$3" deadline feature dump found
  feature=$({ timeout 20 adb shell pm has-feature android.hardware.telephony 2>&1 || true; } | tr -d '\r')
  case "$feature" in
    true) ;;
    false)
      echo "Cellular (API ${api}): this image has no telephony feature; the tests that need cellular skip on that capability"
      return 0
      ;;
    *)
      echo "Cellular (API ${api}): \`pm has-feature android.hardware.telephony\` answered neither true nor false: ${feature:-no answer}"
      return 1
      ;;
  esac
  deadline=$((SECONDS + budget))
  while :; do
    if ! dump=$(timeout 30 adb shell dumpsys connectivity 2>&1); then
      echo "Cellular (API ${api}): adb did not answer \`dumpsys connectivity\`: $(head -c 200 <<<"$dump" | tr -d '\r' | tr '\n' ' ')"
      return 1
    fi
    found=$(cellular_networks_in <<<"$dump" | paste -sd ',' -)
    if [ -n "$found" ]; then
      echo "Cellular (API ${api}): attached, ${found}"
      return 0
    fi
    [ "$SECONDS" -ge "$deadline" ] && break
    sleep 1
  done
  {
    echo "No cellular network ${budget}s after the default network (API ${api})."
    echo "--- dumpsys connectivity (head) ---"
    head -n 120 <<<"$dump"
    echo "--- dumpsys telephony.registry ---"
    timeout 20 adb shell dumpsys telephony.registry 2>&1 || true
    echo "--- modem (adb emu gsm status) ---"
    timeout 10 adb emu gsm status 2>&1 || true
    echo "--- logcat -b radio (tail) ---"
    timeout 20 adb logcat -b radio -d -t 300 2>&1 || true
  } >"$capture"
  echo "Cellular (API ${api}): none attached ${budget}s after the default network; $(cellular_absence_reason)"
  return 1
}
