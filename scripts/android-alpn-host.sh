#!/usr/bin/env bash
#
# An h2-negotiating TLS server on THIS machine, for AlpnInstrumentedTest on the emulator.
#
# The test offers ALPN `h2` to an off-device server whose address it takes from the `alpnHost` /
# `alpnPort` instrumentation arguments (the emulator reaches the host's loopback at 10.0.2.2). Without
# a server the test cannot run, so every lane that runs connected tests starts one here, on a free port,
# with a throwaway self-signed certificate made now and deleted on stop. The test trusts any certificate
# (TlsConfig.Insecure): what it checks is the negotiated protocol, not the chain. No key is ever committed.
#
# Sourced by scripts/android-emulator-tests.sh:
#   alpn_host_start   sets ALPN_HOST_PORT (and ALPN_HOST_DIR/ALPN_HOST_PID); returns non-zero if it could not listen
#   alpn_host_stop    kills the server it started and removes the key; safe to call twice
#   alpn_host_args    prints the Gradle -P arguments that carry the address to the device

ALPN_HOST_DIR=""
ALPN_HOST_PID=""
ALPN_HOST_PORT=""

alpn_host_start() {
  ALPN_HOST_DIR="$(mktemp -d)"
  ALPN_HOST_PORT="$(python3 -c 'import socket;s=socket.socket();s.bind(("127.0.0.1",0));print(s.getsockname()[1])')"
  openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes -days 1 -subj "/CN=alpn-host" \
    -keyout "$ALPN_HOST_DIR/key.pem" -out "$ALPN_HOST_DIR/cert.pem" 2>"$ALPN_HOST_DIR/req.log" || {
    cat "$ALPN_HOST_DIR/req.log" >&2
    return 1
  }
  # stdin held open by a sleeping writer: s_server must not read EOF from /dev/null and quit.
  (sleep 86400 | exec openssl s_server -quiet -accept "127.0.0.1:$ALPN_HOST_PORT" -alpn h2 \
    -cert "$ALPN_HOST_DIR/cert.pem" -key "$ALPN_HOST_DIR/key.pem" >"$ALPN_HOST_DIR/server.log" 2>&1) &
  ALPN_HOST_PID=$!
  local i
  for i in $(seq 1 50); do
    if python3 -c "import socket;socket.create_connection(('127.0.0.1',$ALPN_HOST_PORT),1).close()" 2>/dev/null; then
      echo "ALPN host server listening on 127.0.0.1:$ALPN_HOST_PORT (device: 10.0.2.2:$ALPN_HOST_PORT)"
      return 0
    fi
    sleep 0.2
  done
  echo "ALPN host server did not listen on $ALPN_HOST_PORT:" >&2
  cat "$ALPN_HOST_DIR/server.log" >&2
  return 1
}

alpn_host_stop() {
  if [ -n "$ALPN_HOST_PID" ]; then
    pkill -P "$ALPN_HOST_PID" 2>/dev/null || true
    kill "$ALPN_HOST_PID" 2>/dev/null || true
    ALPN_HOST_PID=""
  fi
  if [ -n "$ALPN_HOST_DIR" ]; then
    rm -rf "$ALPN_HOST_DIR"
    ALPN_HOST_DIR=""
  fi
}

# `alpnRequired=1` makes a missing server a FAILURE on the device; set on CI, where a lane that stops
# hosting the server must go red instead of skipping.
alpn_host_args() {
  echo "-Pandroid.testInstrumentationRunnerArguments.alpnHost=10.0.2.2" \
    "-Pandroid.testInstrumentationRunnerArguments.alpnPort=$ALPN_HOST_PORT" \
    "-Pandroid.testInstrumentationRunnerArguments.alpnRequired=${ALPN_REQUIRED:-0}"
}
