#!/usr/bin/env bash
#
# Tests for scripts/android-cellular-attached.sh: the lane starts no test until a cellular network is attached on
# an image with telephony, names the network it found, and names why when none attached; a phone process that chose
# no data subscription is restarted once, and only then; an image without telephony is left to the tests' own
# capability skip.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
# shellcheck source=scripts/android-cellular-attached.sh
source "$here/../../../scripts/android-cellular-attached.sh"
pass=0
fail=0
ok() { echo "ok: $1"; pass=$((pass + 1)); }
bad() { echo "FAIL: $1"; shift; for l in "$@"; do printf '    %s\n' "$l"; done; fail=$((fail + 1)); }
sleep() { SECONDS=$((SECONDS + 1)); }
timeout() { shift; "$@"; }

WIFI='  NetworkAgentInfo{network{100}  handle{1}  ni{WIFI CONNECTED extra: } lp{{InterfaceName: wlan0 LinkAddresses: [ 10.0.2.16/24 ]}}  nc{[ Transports: WIFI Capabilities: INTERNET&NOT_RESTRICTED ]}}'
CELL='  NetworkAgentInfo{network{101}  handle{2}  ni{MOBILE[LTE] CONNECTED extra: epc.tmobile.com} lp{{InterfaceName: eth0 LinkAddresses: [ 10.0.2.15/24 ]}}  nc{[ Transports: CELLULAR Capabilities: INTERNET&NOT_RESTRICTED ]}}'
# A request for cellular is listed in another section; it is not a cellular network.
REQUEST='  NetworkRequest [ REQUEST id=74, [ Transports: CELLULAR Capabilities: INTERNET ] ]'

# A fake device. FEATURE is what `pm has-feature` answers; the cellular network is listed from the ATTACHES_AT-th
# `dumpsys connectivity` on (never when 0), or, with ATTACHES_AT=restart, once the phone process was killed. ACTIVE is
# the registry's active data subscription; RESTARTS=no leaves a killed phone process gone. Every command is appended to
# $tmp/ran.
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
adb() {
  echo "$*" >>"$tmp/ran"
  case "$*" in
    "shell pm has-feature android.hardware.telephony") printf '%s\r\n' "$FEATURE" ;;
    "shell dumpsys connectivity")
      local dumps
      dumps=$(($(cat "$tmp/dumps") + 1))
      echo "$dumps" >"$tmp/dumps"
      printf 'Active default network: 100\r\n\r\nCurrent Networks:\r\n%s\r\n' "$WIFI"
      case "${ATTACHES_AT:-0}" in
        0) ;;
        restart) if [ -e "$tmp/killed" ]; then printf '%s\r\n' "$CELL"; fi ;;
        *) if [ "$dumps" -ge "$ATTACHES_AT" ]; then printf '%s\r\n' "$CELL"; fi ;;
      esac
      printf '\r\nNetwork Requests:\r\n%s\r\n' "$REQUEST"
      ;;
    "shell dumpsys telephony.registry")
      printf '    mServiceState={mVoiceRegState=0(IN_SERVICE), mDataRegState=0(IN_SERVICE), mChannelNumber=0}\r\n    mDataConnectionState=-1\r\n  mActiveDataSubId=%s\r\n' "${ACTIVE:-1}"
      ;;
    "shell dumpsys isub") printf 'defaultSubId=1\r\ndefaultDataSubId=%s\r\n' "${ACTIVE:-1}" ;;
    "shell settings get global mobile_data") printf '1\r\n' ;;
    "shell settings get global airplane_mode_on") printf '0\r\n' ;;
    "emu gsm status") printf 'gsm voice state: home\r\ngsm data state:  home\r\nOK\r\n' ;;
    "logcat -b radio -d -t 300") echo "radio log" ;;
    "shell pidof com.android.phone")
      if [ ! -e "$tmp/killed" ]; then
        printf '984\r\n'
      elif [ "${RESTARTS:-yes}" = "yes" ]; then
        printf '3546\r\n'
      fi
      ;;
    "shell kill 984") touch "$tmp/killed" ;;
    *) echo "unexpected adb $*" >&2; return 1 ;;
  esac
}
reset() { : >"$tmp/ran"; echo 0 >"$tmp/dumps"; rm -f "$tmp/capture" "$tmp/killed"; ACTIVE=1; RESTARTS=yes; }
kills() { grep -c '^shell kill' "$tmp/ran"; }

reset
FEATURE=true ATTACHES_AT=3
out=$(cellular_attached_settled 35 30 "$tmp/capture")
status=$?
if [ "$status" = "0" ] && [ "$out" = "Cellular (API 35): attached, network{101} on eth0" ] && [ "$(cat "$tmp/dumps")" = "3" ] && [ "$(kills)" = "0" ]; then
  ok "the call returns once the cellular network is listed, naming it and its interface"
else
  bad "the attach was not waited for or not named (status $status, dumps $(cat "$tmp/dumps"), kills $(kills))" "$out"
fi

reset
FEATURE=true ATTACHES_AT=0
out=$(cellular_attached_settled 35 5 "$tmp/capture")
status=$?
if [ "$status" = "1" ] &&
  grep -qF 'none attached 5s after the default network; mDataRegState=0(IN_SERVICE), mDataConnectionState=-1, mActiveDataSubId=1, defaultDataSubId=1, mobile_data=1, airplane_mode_on=0, modem: gsm voice state: home;gsm data state: home' <<<"$out" &&
  [ "$(kills)" = "0" ]; then
  ok "no cellular with a data subscription chosen fails at once, naming the registration, subscriptions, settings and modem state"
else
  bad "a missing cellular network was not reported with why, or the phone process was restarted (status $status, kills $(kills))" "$out"
fi
if grep -qF 'radio log' "$tmp/capture" 2>/dev/null && grep -qF 'mActiveDataSubId=1' "$tmp/capture" && grep -qF 'defaultDataSubId=1' "$tmp/capture"; then
  ok "the telephony state, subscriptions and radio log are captured"
else
  bad "the capture lacks the telephony state" "$(cat "$tmp/capture" 2>/dev/null)"
fi

reset
FEATURE=true ATTACHES_AT=restart ACTIVE=-1
out=$(cellular_attached_settled 35 5 "$tmp/capture")
status=$?
if [ "$status" = "0" ] && [ "$(kills)" = "1" ] &&
  [ "$(sed -n 2p <<<"$out")" = "Cellular (API 35): attached after the phone process restarted, network{101} on eth0" ] &&
  grep -qE '^::warning title=Emulator phone process restarted \(API 35\)::.*mActiveDataSubId=-1' <<<"$out" &&
  grep -qF 'No data subscription chosen 5s after the default network (API 35)' "$tmp/capture"; then
  ok "a phone process that chose no data subscription is restarted once, and the attach after it is named with a warning"
else
  bad "the stuck phone process was not restarted once and named (status $status, kills $(kills))" "$out" "$(cat "$tmp/ran")"
fi

reset
FEATURE=true ATTACHES_AT=0 ACTIVE=-1
out=$(cellular_attached_settled 35 5 "$tmp/capture")
status=$?
if [ "$status" = "1" ] && [ "$(kills)" = "1" ] &&
  grep -qF 'none attached 5s after the default network, nor 5s after the phone process, which chose no data subscription, restarted; ' <<<"$out" &&
  grep -qF 'No cellular network 5s after the phone process restarted (API 35)' "$tmp/capture"; then
  ok "a restart that brings no cellular network fails, after exactly one restart"
else
  bad "the restart was repeated or its failure not named (status $status, kills $(kills))" "$out"
fi

reset
FEATURE=true ATTACHES_AT=0 ACTIVE=-1 RESTARTS=no
out=$(cellular_attached_settled 35 5 "$tmp/capture")
status=$?
# shellcheck disable=SC2016 # the backticks are the message's own text
if [ "$status" = "1" ] && grep -qF 'could not be restarted: the phone process did not come back within 30s of `kill 984`' <<<"$out"; then
  ok "a phone process that does not come back fails, naming it"
else
  bad "a phone process that stayed gone was not named (status $status)" "$out"
fi

reset
FEATURE=false
out=$(cellular_attached_settled 29 30 "$tmp/capture")
status=$?
if [ "$status" = "0" ] && grep -qF 'no telephony feature' <<<"$out" && ! grep -q 'dumpsys' "$tmp/ran"; then
  ok "an image without telephony is left to the tests' capability skip"
else
  bad "an image without telephony was waited on (status $status)" "$out" "$(cat "$tmp/ran")"
fi

reset
FEATURE="Error: no service"
out=$(cellular_attached_settled 35 30 "$tmp/capture")
status=$?
if [ "$status" = "1" ] && grep -qF 'answered neither true nor false' <<<"$out"; then
  ok "an unreadable feature probe is a failure, not a guess"
else
  bad "an unreadable feature probe was taken as an answer (status $status)" "$out"
fi

echo "---"
echo "$pass passed, $fail failed"
[ "$fail" -eq 0 ]
