#!/usr/bin/env bash
# Shared by every script in this directory. Source it.
ADB="${ADB:-$HOME/Library/Android/sdk/platform-tools/adb}"
PKG="com.ditchoom.quic.test"
RUNNER="$PKG/com.ditchoom.quic.quiche.HeapCheckedTestRunner"
PROBE_CLASS="com.ditchoom.quic.quiche.DeviceHandoffProbe"
DEVICE_LOG="/sdcard/Android/data/$PKG/files/quic-handoff-probe.log"
DEVICE_TRACES="/sdcard/Android/data/$PKG/files/traces"
# The server (SERVER_HOST, SERVER_PORT, SERVER_SSH) comes from local config: walk-server.env, see
# walk-server.env.example. SERVER_HOST is one host, or a COMMA-separated list, one lane per host, all
# running at once. Comma, not colon — an IPv6 literal is made of colons. Quote it: the value reaches
# the device through `am instrument -e probeHost`, and an unquoted list is one shell word only by luck.
# A script that talks to the server calls `walk_server_require` for what it needs.
. "$(dirname "${BASH_SOURCE[0]}")/walk-server.sh"
# The phone: SERIAL in the environment, else the one attached device. Never a guess — with none attached, or
# with several, the script stops and lists what adb sees (serials are printed here, never kept in the repo).
select_serial() {
  local rows ready
  rows="$("$ADB" devices 2>/dev/null | awk 'NR > 1 && NF >= 2 { print $1 "\t" $2 }')"
  ready="$(printf '%s\n' "$rows" | awk -F'\t' '$2 == "device" { print $1 }')"
  case "$(printf '%s' "$ready" | grep -c .)" in
    1) printf '%s' "$ready" ;;
    0) echo "FATAL: no Android device in the 'device' state (adb sees: ${rows:-nothing}); attach and unlock one, or SERIAL=<serial>." >&2; return 1 ;;
    *) { echo "FATAL: more than one Android device is attached; refusing to guess. Re-run with SERIAL=<serial>:"
         printf '%s\n' "$rows" | awk -F'\t' '{ print "  " $1 "  (" $2 ")" }'; } >&2; return 1 ;;
  esac
}
if [ -z "${SERIAL:-}" ]; then
  SERIAL="$(select_serial)" || exit 1
fi
adbs() { "$ADB" -s "$SERIAL" "$@"; }
