#!/usr/bin/env bash
# Our browser WebTransport client in a real headless Chrome against our own HTTP/3 server, as JS and as Wasm.
#
#   CHROME_BIN=/usr/bin/google-chrome webtransport/scripts/browser-interop.sh [more Gradle arguments]
#
# Starts BrowserInteropServerMain (:http3's jvmTest) on a loopback port with a certificate minted for this run, then runs jsBrowserTest and
# wasmJsBrowserTest with -PwtBrowserInterop. Needs JAVA_HOME = a JDK 25 and a Chrome: without one it fails, it never skips.
#
# What a red or a hang needs is in webtransport/build/wt-interop: server.log (every session and its end), server-NNNN.trace (one per connection:
# each datagram with its time, the state changes, the close), <task>.netlog.json (Chrome's net log) and <task>.chrome.log.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$ROOT"
die() { echo "::error::browser-interop: $*" >&2; exit 1; }

: "${JAVA_HOME:?set JAVA_HOME to a JDK 25}"
CHROME_BIN="${CHROME_BIN:-$(command -v google-chrome || command -v chromium || true)}"
[ -n "$CHROME_BIN" ] && [ -x "$CHROME_BIN" ] || die "no Chrome (CHROME_BIN='$CHROME_BIN'): this lane tests a browser and has none"
export CHROME_BIN
echo "[interop] $("$CHROME_BIN" --version)"

WORK="$ROOT/webtransport/build/wt-interop"
SERVER_LOG="$WORK/server.log"
rm -rf "$WORK"
mkdir -p "$WORK"

./gradlew :http3:browserInteropServerArgs --console=plain "$@"

"$JAVA_HOME/bin/java" "@$ROOT/http3/build/browser-interop/server.args" "$WORK" >"$SERVER_LOG" 2>&1 &
SERVER_PID=$!
# Whatever way this ends, neither the server nor a Chrome of ours (its command line names $WORK) outlives it.
cleanup() {
  kill "$SERVER_PID" 2>/dev/null || true
  wait "$SERVER_PID" 2>/dev/null || true
  local left
  left="$(pgrep -f -- "--log-net-log=$WORK/" || true)"
  if [ -n "$left" ]; then
    echo "[interop] ending the Chrome processes that are left: $(echo $left)"
    kill -9 $left 2>/dev/null || true
  fi
}
trap cleanup EXIT

for _ in $(seq 1 300); do
  [ ! -f "$WORK/config.properties" ] || break
  kill -0 "$SERVER_PID" 2>/dev/null || { cat "$SERVER_LOG"; die "the server ended before it served"; }
  sleep 0.2
done
[ -f "$WORK/config.properties" ] || { cat "$SERVER_LOG"; die "the server did not serve within 60 s"; }
echo "[interop] server ready: $(tr '\n' ' ' <"$WORK/config.properties")"

# A Karma run that ran nothing is green, so each run must also have opened on the server a session of every kind the tests ask for (InteropAsk).
EXPECTED="echo give giveandclose pour refuse reset take takeone told"

# A red run does not keep the other from running: whether JS and Wasm agree is half the diagnosis.
RED=0
red() { echo "::error::browser-interop: $*" >&2; RED=1; }

run_browser() {
  local task="$1" before kinds
  before=$(wc -l <"$SERVER_LOG" | tr -d ' ')
  export KARMA_CHROME_FLAGS="--log-net-log=$WORK/$task.netlog.json --enable-logging --log-file=$WORK/$task.chrome.log"
  echo "[interop] $task"
  ./gradlew -PwtBrowserInterop ":webtransport:$task" --rerun --console=plain "${GRADLE_ARGS[@]}" ||
    { echo "[interop] server log:"; tail -n "+$((before + 1))" "$SERVER_LOG" | tail -60; red "$task is red"; return; }
  python3 -I .github/scripts/browser-ran-tests.py ":webtransport:$task" || { red "$task ran no test"; return; }
  kinds=$(tail -n "+$((before + 1))" "$SERVER_LOG" | sed -n 's|^session /\([a-z]*\).* from .*|\1|p' | sort -u | tr '\n' ' ' | sed 's/ $//')
  [ "$kinds" = "$EXPECTED" ] || { red "$task is green, but the server saw sessions of [$kinds], not [$EXPECTED]"; return; }
  python3 -I webtransport/scripts/close-after-ack.py "$WORK/$task.netlog.json" || { red "$task: a close of the server overtook what it had finished"; return; }
  echo "[interop] $task passed"
}

GRADLE_ARGS=("$@")
run_browser jsBrowserTest
run_browser wasmJsBrowserTest
[ "$RED" = 0 ] || exit 1
# Green: the recordings are megabytes a run and nobody reads them.
rm -f "$WORK"/*.trace "$WORK"/*.netlog.json "$WORK"/*.chrome.log
