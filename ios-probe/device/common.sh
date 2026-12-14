#!/usr/bin/env bash
# Shared by every script here. Source it.
BUNDLE="com.ditchoom.quicprobe"
# The physical iPhone, read from devicectl's JSON: its table lists simulators too, and its columns
# shift when a device has no hostname. DEVICE in the environment wins. With none, or more than one,
# visible the script stops and lists what devicectl sees (printed only, never kept in the repo): it
# never picks one.
select_device() {
  local j udids; j=$(mktemp)
  xcrun devicectl list devices --json-output "$j" >/dev/null 2>&1
  udids="$(jq -r '.result.devices[] | select(.hardwareProperties.reality == "physical" and .hardwareProperties.deviceType == "iPhone") | .hardwareProperties.udid' "$j" 2>/dev/null)"
  rm -f "$j"
  case "$(printf '%s' "$udids" | grep -c .)" in
    1) printf '%s' "$udids" ;;
    0) echo "FATAL: no physical iPhone visible to devicectl (plug it in, or pair it over Wi-Fi, and unlock it); DEVICE=<udid> overrides." >&2; return 1 ;;
    *) { echo "FATAL: more than one physical iPhone is visible; refusing to guess. Re-run with DEVICE=<udid>:"
         printf '%s\n' "$udids" | sed 's/^/  /'; } >&2; return 1 ;;
  esac
}
if [ -z "${DEVICE:-}" ]; then
  DEVICE="$(select_device)" || exit 1
fi
DD="${DD:-/tmp/qp-dd}"
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
# The walk server (SERVER_HOST, SERVER_PORT) — the same local config the Android scripts read:
# quic-quiche/device-probe/walk-server.env, see walk-server.env.example there.
. "$ROOT/quic-quiche/device-probe/walk-server.sh"
