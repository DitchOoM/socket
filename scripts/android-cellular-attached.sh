#!/usr/bin/env bash
#
# Sourced by scripts/android-emulator-tests.sh; tested by .github/scripts/tests/android-cellular-attached.test.sh.
#
# A cellular network is attached before the first test. AndroidStandbyLinkTests pins sockets to it, and on an
# image with telephony the emulator's modem attaches it during boot (MOBILE[LTE] on eth0 or radio0, beside
# Wi-Fi), once the phone process has chosen the SIM's subscription for data.
#
# The phone process makes that choice while it starts, and on the API 35 image it can start without making it: the
# telephony registry's active data subscription stays -1 while the modem is registered for data, so the phone process
# releases every request for a cellular network and never asks the modem for one. A restarted phone process makes the
# choice again. That state, and only that one, gets one restart; any other absence of a cellular network fails at
# once, with the telephony state that says why.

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

# The subscription the phone process chose for data, -1 for none, as `dumpsys telephony.registry` on stdin names it;
# nothing when the dump does not say.
active_data_sub_in() {
  grep -oE 'mActiveDataSubId=-?[0-9]+' | head -n 1 | cut -d= -f2
}

# Why no cellular network is attached, in one line: the registry's registration, data-connection state and active data
# subscription, the default data subscription, the mobile-data and airplane-mode settings, and the emulator modem's own
# view.
cellular_absence_reason() {
  local registry data_reg data_conn active isub default_data mobile_data airplane modem
  registry=$({ timeout 20 adb shell dumpsys telephony.registry 2>&1 || true; } | tr -d '\r')
  data_reg=$(grep -oE 'mDataRegState=[^,]+' <<<"$registry" | head -n 1)
  data_conn=$(grep -oE 'mDataConnectionState=-?[0-9]+' <<<"$registry" | head -n 1)
  active=$(active_data_sub_in <<<"$registry")
  isub=$({ timeout 20 adb shell dumpsys isub 2>&1 || true; } | tr -d '\r')
  default_data=$(grep -oE '^defaultDataSubId=-?[0-9]+' <<<"$isub" | head -n 1)
  mobile_data=$({ timeout 10 adb shell settings get global mobile_data 2>&1 || true; } | tr -d '\r')
  airplane=$({ timeout 10 adb shell settings get global airplane_mode_on 2>&1 || true; } | tr -d '\r')
  modem=$({ timeout 10 adb emu gsm status 2>&1 || true; } | tr -d '\r' | grep -E '^gsm (voice|data) state' | tr -s ' ' | paste -sd ';' -)
  echo "${data_reg:-mDataRegState unread}, ${data_conn:-mDataConnectionState unread}, mActiveDataSubId=${active:-unread}, ${default_data:-defaultDataSubId unread}, mobile_data=${mobile_data:-unread}, airplane_mode_on=${airplane:-unread}, modem: ${modem:-gsm status unread}"
}

# Waits up to $1 seconds for a cellular network. Sets CELLULAR_FOUND to the networks found (empty for none) and
# CELLULAR_DUMP to the last `dumpsys connectivity`; returns 1 when adb did not answer it.
cellular_await() {
  local deadline=$((SECONDS + $1))
  CELLULAR_FOUND=""
  while :; do
    if ! CELLULAR_DUMP=$(timeout 30 adb shell dumpsys connectivity 2>&1); then
      return 1
    fi
    CELLULAR_FOUND=$(cellular_networks_in <<<"$CELLULAR_DUMP" | paste -sd ',' -)
    if [ -n "$CELLULAR_FOUND" ] || [ "$SECONDS" -ge "$deadline" ]; then
      return 0
    fi
    sleep 1
  done
}

# Appends the device's connectivity and telephony state to $1 under the heading $2.
cellular_capture() {
  {
    echo "=== $2 ==="
    echo "--- dumpsys connectivity (head) ---"
    head -n 120 <<<"$CELLULAR_DUMP"
    echo "--- dumpsys telephony.registry ---"
    timeout 20 adb shell dumpsys telephony.registry 2>&1 || true
    echo "--- dumpsys isub ---"
    timeout 20 adb shell dumpsys isub 2>&1 || true
    echo "--- modem (adb emu gsm status) ---"
    timeout 10 adb emu gsm status 2>&1 || true
    echo "--- logcat -b radio (tail) ---"
    timeout 20 adb logcat -b radio -d -t 300 2>&1 || true
  } >>"$1"
}

# Restarts the phone process (adbd runs as root) and waits up to 30 seconds for it to run under a new pid. Returns 1
# with what went wrong when it did not.
phone_process_restarted() {
  local before after deadline
  before=$({ timeout 10 adb shell pidof com.android.phone 2>&1 || true; } | tr -d '\r')
  case "$before" in
    '' | *[!0-9]*)
      echo "the phone process had no pid to restart: ${before:-no answer}"
      return 1
      ;;
  esac
  if ! after=$(timeout 10 adb shell kill "$before" 2>&1); then
    echo "\`kill ${before}\` was refused: $(tr -d '\r' <<<"$after" | tr '\n' ' ')"
    return 1
  fi
  deadline=$((SECONDS + 30))
  while :; do
    after=$({ timeout 10 adb shell pidof com.android.phone 2>&1 || true; } | tr -d '\r')
    case "$after" in
      '' | *[!0-9]* | "$before") ;;
      *) return 0 ;;
    esac
    if [ "$SECONDS" -ge "$deadline" ]; then
      echo "the phone process did not come back within 30s of \`kill ${before}\`"
      return 1
    fi
    sleep 1
  done
}

# Returns 0 once a cellular network is attached, printing it, or at once when the image has no telephony (the tests
# skip, typed, on that same capability). When none attached within $2 seconds because the phone process chose no data
# subscription, the phone process is restarted once and waited on for $2 seconds more; a restart that brought one is
# printed first, as a workflow warning. Returns 1 with the reason when none attached; the device's connectivity and
# telephony state, at each point it found none, is in $3.
cellular_attached_settled() {
  local api="$1" budget="$2" capture="$3" feature active restart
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
  if ! cellular_await "$budget"; then
    echo "Cellular (API ${api}): adb did not answer \`dumpsys connectivity\`: $(head -c 200 <<<"$CELLULAR_DUMP" | tr -d '\r' | tr '\n' ' ')"
    return 1
  fi
  if [ -n "$CELLULAR_FOUND" ]; then
    echo "Cellular (API ${api}): attached, ${CELLULAR_FOUND}"
    return 0
  fi
  active=$({ timeout 20 adb shell dumpsys telephony.registry 2>&1 || true; } | tr -d '\r' | active_data_sub_in)
  if [ "$active" != "-1" ]; then
    cellular_capture "$capture" "No cellular network ${budget}s after the default network (API ${api})"
    echo "Cellular (API ${api}): none attached ${budget}s after the default network; $(cellular_absence_reason)"
    return 1
  fi
  cellular_capture "$capture" "No data subscription chosen ${budget}s after the default network (API ${api}); the phone process is restarted"
  if ! restart=$(phone_process_restarted); then
    echo "Cellular (API ${api}): none attached ${budget}s after the default network; the phone process chose no data subscription and could not be restarted: ${restart}; $(cellular_absence_reason)"
    return 1
  fi
  if ! cellular_await "$budget"; then
    echo "Cellular (API ${api}): adb did not answer \`dumpsys connectivity\` after the phone process restarted: $(head -c 200 <<<"$CELLULAR_DUMP" | tr -d '\r' | tr '\n' ' ')"
    return 1
  fi
  if [ -n "$CELLULAR_FOUND" ]; then
    echo "::warning title=Emulator phone process restarted (API ${api})::No cellular network ${budget}s after the default network: the phone process chose no data subscription (mActiveDataSubId=-1). Restarted once, it chose one. Capture: ${capture}"
    echo "Cellular (API ${api}): attached after the phone process restarted, ${CELLULAR_FOUND}"
    return 0
  fi
  cellular_capture "$capture" "No cellular network ${budget}s after the phone process restarted (API ${api})"
  echo "Cellular (API ${api}): none attached ${budget}s after the default network, nor ${budget}s after the phone process, which chose no data subscription, restarted; $(cellular_absence_reason)"
  return 1
}
