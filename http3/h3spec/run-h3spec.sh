#!/usr/bin/env bash
# Run the h3spec HTTP/3 conformance suite (github.com/kazu-yamamoto/h3spec) against our PRODUCTION
# withHttp3Server, externally proving the Phase-0 / STEP-1 typed Http3Violation error codes — the
# inverse of http3/docker-interop (there WE are the client against aioquic; here h3spec is the
# client against US).
#
#   http3/h3spec/run-h3spec.sh                  # build h3spec, start our server, run, tear down
#   H3SPEC_PORT=4567 http3/h3spec/run-h3spec.sh
#   H3SPEC_ARGS='-d'  http3/h3spec/run-h3spec.sh # extra flags passed to h3spec
#   H3SPEC_HOST=::1 http3/h3spec/run-h3spec.sh   # the address h3spec connects to (default 127.0.0.1)
#
# The lane GATES on conformance, strictly: the failures must be exactly expected-failures.txt (known QUIC
# transport cases quiche owns); a new failure, or a listed one that passes, exits non-zero. Needs Docker and a
# built :quic-quiche quiche native (the server links it via the FFM backend).
set -euo pipefail

DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$DIR/../.." && pwd)"
PORT="${H3SPEC_PORT:-4433}"
HOST="${H3SPEC_HOST:-127.0.0.1}"
IMAGE="http3-h3spec"
READY_MARKER="h3spec server ready on udp/"
CERT="${H3SPEC_CERT:-$ROOT/http3/testcerts/cert.crt}"
KEY="${H3SPEC_KEY:-$ROOT/http3/testcerts/cert.key}"

[ -f "$CERT" ] && [ -f "$KEY" ] || { echo "ERROR: server cert/key not found ($CERT, $KEY)" >&2; exit 1; }

# 1. The h3spec client: H3SPEC_BIN (a prebuilt upstream release binary, which CI downloads and checks against a pinned
#    sha256: see build-linux.yaml) when set, else the image built from source (slow on a cold cache — Haskell).
if [ -z "${H3SPEC_BIN:-}" ]; then
  docker build -t "$IMAGE" "$DIR"
elif [ ! -x "$H3SPEC_BIN" ]; then
  echo "ERROR: H3SPEC_BIN=$H3SPEC_BIN is not an executable file" >&2; exit 1
fi

# 2. Start our server (gradle JavaExec) in its own process group so the whole gradle+JVM tree can be
#    torn down on exit. setsid (util-linux) gives a fresh group whose leader PID == PGID; without it
#    (e.g. a bare macOS dev box) fall back to killing the gradle PID with --no-daemon.
LOG="$(mktemp "${TMPDIR:-/tmp}/h3spec-server.XXXXXX.log")"
# One trace file per accepted connection: server-0001.trace is the server's own warm-up request, then one per case in the order
# h3spec opened them. The lane keeps them in H3SPEC_TRACE_DIR when the run fails, and CI uploads that directory, so a failed
# case is decided by reading its connection (datagrams in and out with times, the close error), not by running it again.
TRACE_DIR="${H3SPEC_TRACE_DIR:-$(mktemp -d "${TMPDIR:-/tmp}/h3spec-traces.XXXXXX")}"
start_server() {
  local cmd=(env "H3SPEC_PORT=$PORT" "H3SPEC_CERT=$CERT" "H3SPEC_KEY=$KEY" "H3SPEC_TRACE_DIR=$TRACE_DIR" \
    ./gradlew --no-daemon --console=plain -q :http3:h3specServer)
  if command -v setsid >/dev/null 2>&1; then
    ( cd "$ROOT" && exec setsid "${cmd[@]}" ) >"$LOG" 2>&1 &
    SERVER_GROUP=1
  else
    ( cd "$ROOT" && exec "${cmd[@]}" ) >"$LOG" 2>&1 &
    SERVER_GROUP=0
  fi
  SERVER_PID=$!
}

cleanup() {
  if [ "${SERVER_GROUP:-0}" = 1 ]; then
    # setsid path (Linux/CI): the leader PID == PGID, so TERM the whole group — reaps gradle + the
    # JavaExec-forked server JVM together.
    kill -TERM "-$SERVER_PID" 2>/dev/null || true
  else
    # Fallback (e.g. a macOS dev box without setsid): TERM gradle AND its descendant tree, since the
    # JavaExec-forked server JVM (the UDP listener) is a child that would otherwise outlive a bare TERM
    # of the launcher and leak the bound port across repeated local runs.
    pkill -TERM -P "$SERVER_PID" 2>/dev/null || true
    kill -TERM "$SERVER_PID" 2>/dev/null || true
  fi
  rm -f "$LOG"
  # A failed run leaves its traces for the CI upload; a passing one leaves nothing behind.
  [ "${KEEP_TRACES:-0}" = 1 ] || rm -rf "$TRACE_DIR"
}
trap cleanup EXIT

# The build is a step of its own, with its output shown: on a slow runner without a build cache it took most of the 180 s below, and a server
# that hangs looked the same as a build that was not done.
echo "[h3spec] building the server"
( cd "$ROOT" && ./gradlew --no-daemon --console=plain :http3:h3specServerClasses )

# What the server's JVM and the Gradle JVMs that started it do right now, for a server that never said it was ready. Gradle may run the build in
# a JVM with a process group of its own, so the server is found by its main class, and Gradle as its parents.
tell_stacks() {
  command -v jstack >/dev/null 2>&1 || { echo "(no jstack on PATH)"; return 0; }
  local all pids pid line
  all="$(ps -A -ww -o pid=,ppid=,command=)"
  pids="$SERVER_PID $(printf '%s\n' "$all" | awk -v s="$SERVER_PID" '$2 == s { print $1 }')"
  pid="$(printf '%s\n' "$all" | awk '/[H]3SpecServerMain/ && $3 ~ /java$/ { p = $1 } END { print p }')"
  [ -n "$pid" ] || echo "(no JVM runs H3SpecServerMain: Gradle has not started the server)"
  while [ -n "$pid" ] && [ "$pid" -gt 1 ]; do
    pids="$pids $pid"
    pid="$(printf '%s\n' "$all" | awk -v p="$pid" '$1 == p { print $2 }')"
  done
  for pid in $(printf '%s\n' $pids | sort -un); do
    line="$(ps -ww -o command= -p "$pid" 2>/dev/null)" || continue
    case "${line%% *}" in *java) ;; *) continue ;; esac
    echo "--- threads of pid $pid ($(printf '%s' "$line" | grep -oE 'H3SpecServerMain|GradleDaemon|GradleWrapperMain|gradle-wrapper' | tail -1)):"
    jstack -l "$pid" 2>&1 || true
  done
}

start_server
echo "[h3spec] starting withHttp3Server on udp/$PORT (log: $LOG)"
ready=0
for _ in $(seq 1 180); do
  if grep -q "$READY_MARKER" "$LOG"; then ready=1; echo "[h3spec] server ready"; break; fi
  kill -0 "$SERVER_PID" 2>/dev/null || { echo "ERROR: server exited before becoming ready" >&2; cat "$LOG" >&2; exit 1; }
  sleep 1
done
if [ "$ready" != 1 ]; then
  echo "ERROR: server not ready within 180s; its log, then the stacks of its JVMs" >&2
  tail -40 "$LOG" >&2
  tell_stacks >&2
  KEEP_TRACES=1
  exit 1
fi

# 3. Run h3spec against the host server. --network host lets the container reach the host UDP port.
# -n (--no-validate) is h3spec's own switch for the client not checking the server certificate: the server here
# presents the self-signed CN=localhost test certificate. Nothing of our library's TLS checking is weakened.
echo "[h3spec] running: h3spec -n ${H3SPEC_ARGS:-} $HOST $PORT"
OUT="$(mktemp "${TMPDIR:-/tmp}/h3spec-out.XXXXXX")"
trap 'cleanup; rm -f "$OUT"' EXIT
# shellcheck disable=SC2086
if [ -n "${H3SPEC_BIN:-}" ]; then
  "$H3SPEC_BIN" -n ${H3SPEC_ARGS:-} "$HOST" "$PORT" 2>&1 | tee "$OUT" || true
else
  docker run --rm --network host "$IMAGE" -n ${H3SPEC_ARGS:-} "$HOST" "$PORT" 2>&1 | tee "$OUT" || true
fi

# 4. The lane holds the run to expected-failures.txt exactly (strict): a failing case not on it fails the lane, and a
#    listed case that now passes fails it too, so the list can only shrink by being edited.
# h3spec colours its output under GitHub Actions even when piped, so the summary line starts with an escape code there.
PLAIN="$(sed $'s/\x1b\\[[0-9;]*m//g' "$OUT")"
printf '%s\n' "$PLAIN" >"$OUT"
grep -qE '^[0-9]+ examples, ' "$OUT" || { echo "ERROR: h3spec did not finish (no summary line)" >&2; exit 1; }
ACTUAL="$(sed -nE 's/^ +[0-9]+\) (.*)$/\1/p' "$OUT" | sort)"
# An empty list (every line a comment) makes grep exit 1, which pipefail + set -e turn into a silent exit 1 here.
EXPECTED="$({ grep -v '^#' "$DIR/expected-failures.txt" || true; } | cut -f1 | sort)"
if [ "$ACTUAL" = "$EXPECTED" ]; then
  echo "[h3spec] OK: exactly the $(printf '%s\n' "$EXPECTED" | grep -c .) known failures (expected-failures.txt) and nothing else"
  exit 0
fi
echo "[h3spec] FAIL: the failures differ from expected-failures.txt" >&2
echo "--- server log (tail) and connection traces in $TRACE_DIR ($(ls "$TRACE_DIR" | wc -l | tr -d ' ') files):" >&2
tail -n 60 "$LOG" >&2 || true
echo "--- unexpected failures (fix, or list with a reason):" >&2
comm -13 <(printf '%s\n' "$EXPECTED") <(printf '%s\n' "$ACTUAL") >&2
echo "--- unexpected passes (remove from the list):" >&2
comm -23 <(printf '%s\n' "$EXPECTED") <(printf '%s\n' "$ACTUAL") >&2
KEEP_TRACES=1
exit 1
