#!/usr/bin/env bash
#
# Tests for scripts/android-alpn-host.sh: the host-side h2 TLS server the Android ALPN test dials. It must
# listen, negotiate h2, hand the device its address, and leave no key behind once stopped.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
pass=0
fail=0
# shellcheck source=scripts/android-alpn-host.sh
source "$here/../../../scripts/android-alpn-host.sh"

check() { # <name> <expected> <actual>
  if [ "$2" = "$3" ]; then echo "ok: $1"; pass=$((pass + 1)); else
    echo "FAIL: $1"; printf '    expected: %s\n    actual:   %s\n' "$2" "$3"; fail=$((fail + 1))
  fi
}

trap alpn_host_stop EXIT
alpn_host_start >/dev/null
check "start returns zero" 0 $?
dir="$ALPN_HOST_DIR"
port="$ALPN_HOST_PORT"
check "a port was chosen" 1 "$([ "$port" -gt 0 ] && echo 1 || echo 0)"

agreed="$(echo | openssl s_client -connect "127.0.0.1:$port" -alpn h2 2>/dev/null | grep -c 'ALPN protocol: h2')"
check "an h2 offer is agreed" 1 "$agreed"
refused="$(echo | openssl s_client -connect "127.0.0.1:$port" -alpn http/1.1 2>/dev/null | grep -c 'ALPN protocol: h2')"
check "an http/1.1-only offer does not get h2" 0 "$refused"

ALPN_REQUIRED=1
args="$(alpn_host_args)"
check "args carry host" 1 "$(grep -c 'alpnHost=10.0.2.2' <<<"$args")"
check "args carry port" 1 "$(grep -c "alpnPort=$port" <<<"$args")"
check "args carry required" 1 "$(grep -c 'alpnRequired=1' <<<"$args")"

pid="$ALPN_HOST_PID"
alpn_host_stop
sleep 0.5
check "key directory removed" 0 "$([ -e "$dir" ] && echo 1 || echo 0)"
check "server process gone" 0 "$(kill -0 "$pid" 2>/dev/null && echo 1 || echo 0)"
check "port closed" 0 "$(python3 -c "import socket;socket.create_connection(('127.0.0.1',$port),1)" 2>/dev/null && echo 1 || echo 0)"
alpn_host_stop
check "second stop is harmless" 0 $?

echo "passed=$pass failed=$fail"
[ "$fail" = 0 ]
