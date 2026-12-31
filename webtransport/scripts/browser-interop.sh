#!/usr/bin/env bash
# Our browser WebTransport client in a real browser against our own HTTP/3 server, as JS and as Wasm.
#
#   CHROME_BIN=/usr/bin/google-chrome webtransport/scripts/browser-interop.sh [more Gradle arguments]
#   WT_BROWSERS="safari-macos safari-ios" webtransport/scripts/browser-interop.sh [more Gradle arguments]      (on a CI runner only: safari.sh)
#
# Starts BrowserInteropServerMain (:http3's jvmTest) on a loopback port with a certificate minted for this run, then runs jsBrowserTest and
# wasmJsBrowserTest with -PwtBrowserInterop in each browser of WT_BROWSERS (headless Chrome when it is not set). Needs JAVA_HOME = a JDK 25 and
# the browsers: without one it fails, it never skips.
#
# What a red or a hang needs is in webtransport/build/wt-interop: server.log (every session and its end), server-NNNN.trace (one per connection:
# each datagram with its time, the state changes, the close), and for each run <browser>-<task>.gradle.log and its test results with the page's
# console. Of Chrome also its net log and its own log; of Safari what the page said as it said it, screenshots, the system log of its processes and crash reports.
# A green run deletes the large ones unless WT_KEEP_EVIDENCE=true.
#
# Safari has no net log. What close-after-ack.py proves in Chrome (the server's close arrives after the acknowledgement of all it finished) is not
# proven there: only what the page got is, the code and the reason of the close and that a cut stream never ends as a finished one.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$ROOT"
die() { echo "::error::browser-interop: $*" >&2; exit 1; }

: "${JAVA_HOME:?set JAVA_HOME to a JDK 25}"
WT_BROWSERS="${WT_BROWSERS:-chrome}"
for browser in $WT_BROWSERS; do
  case "$browser" in
    chrome)
      CHROME_BIN="${CHROME_BIN:-$(command -v google-chrome || command -v chromium || true)}"
      [ -n "$CHROME_BIN" ] && [ -x "$CHROME_BIN" ] || die "no Chrome (CHROME_BIN='$CHROME_BIN'): this lane tests a browser and has none"
      export CHROME_BIN
      echo "[interop] $("$CHROME_BIN" --version)"
      ;;
    safari-macos | safari-ios)
      [ "${GITHUB_ACTIONS:-}" = true ] || die "$browser takes over the Safari of this Mac: it runs on a CI runner only"
      ;;
    *) die "WT_BROWSERS names '$browser', not chrome, safari-macos or safari-ios" ;;
  esac
done

export WT_WORK="$ROOT/webtransport/build/wt-interop"
WORK="$WT_WORK"
SERVER_LOG="$WORK/server.log"
rm -rf "$WORK"
mkdir -p "$WORK"

./gradlew :http3:browserInteropServerArgs --console=plain "$@"

"$JAVA_HOME/bin/java" "@$ROOT/http3/build/browser-interop/server.args" "$WORK" >"$SERVER_LOG" 2>&1 &
SERVER_PID=$!
# Whatever way this ends, neither the server, nor a Chrome of ours (its command line names $WORK), nor a Safari outlives it.
cleanup() {
  kill "$SERVER_PID" 2>/dev/null || true
  wait "$SERVER_PID" 2>/dev/null || true
  local left
  left="$(pgrep -f -- "--log-net-log=$WORK/" || true)"
  if [ -n "$left" ]; then
    echo "[interop] ending the Chrome processes that are left: $(echo $left)"
    kill -9 $left 2>/dev/null || true
  fi
  if [ -n "${WT_SAFARI:-}" ]; then bash "$ROOT/webtransport/scripts/safari.sh" finish || true; fi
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

# A red run does not keep the others from running: whether JS and Wasm, or two browsers, agree is half the diagnosis.
RED=0
red() { echo "::error::browser-interop: $*" >&2; RED=1; }

run_browser() {
  local browser="$1" task="$2" run="$1-$2" name=Safari before kinds status=0
  before=$(wc -l <"$SERVER_LOG" | tr -d ' ')
  if [ "$browser" = chrome ]; then
    name=Chrome
    export KARMA_CHROME_FLAGS="--log-net-log=$WORK/$run.netlog.json --enable-logging --log-file=$WORK/$run.chrome.log"
  else
    KARMA_PORT=$((KARMA_PORT + 1))
    export KARMA_PORT KARMA_OPENED_BROWSER="$ROOT/webtransport/scripts/safari.sh" KARMA_PAGE_LOG="$WORK/$run.page.log"
  fi
  echo "[interop] $run"
  ./gradlew -PwtBrowserInterop ":webtransport:$task" --rerun --console=plain ${GRADLE_ARGS[@]+"${GRADLE_ARGS[@]}"} 2>&1 |
    tee "$WORK/$run.gradle.log" || status=$?
  # The next browser's run writes to the same place.
  if [ -d "webtransport/build/test-results/$task" ]; then cp -R "webtransport/build/test-results/$task" "$WORK/$run.results"; fi
  if [ "$status" != 0 ]; then
    echo "[interop] server log:"
    tail -n "+$((before + 1))" "$SERVER_LOG" | tail -60
    red "$run is red"
    return
  fi
  python3 -I .github/scripts/browser-ran-tests.py ":webtransport:$task" || { red "$run ran no test"; return; }
  # The page says which browser it is in: a run in another one than was asked for proves nothing about it.
  grep -rhoE 'the browser is (Chrome|Safari): [^<]*' "$WORK/$run.results" | sort -u >"$WORK/$run.browser.txt" || true
  cat "$WORK/$run.browser.txt"
  grep -q "^the browser is $name: " "$WORK/$run.browser.txt" || { red "$run did not say that it ran in $name"; return; }
  if [ "$browser" = safari-ios ] && ! grep -q iPhone "$WORK/$run.browser.txt"; then red "$run did not run on an iPhone"; return; fi
  kinds=$(tail -n "+$((before + 1))" "$SERVER_LOG" | sed -n 's|^session /\([a-z]*\).* from .*|\1|p' | sort -u | tr '\n' ' ' | sed 's/ $//')
  [ "$kinds" = "$EXPECTED" ] || { red "$run is green, but the server saw sessions of [$kinds], not [$EXPECTED]"; return; }
  if [ "$browser" = chrome ]; then
    python3 -I webtransport/scripts/close-after-ack.py "$WORK/$run.netlog.json" || { red "$run: a close of the server overtook what it had finished"; return; }
  fi
  echo "[interop] $run passed"
}

GRADLE_ARGS=("$@")
KARMA_PORT=9880
for browser in $WT_BROWSERS; do
  if [ "$browser" != chrome ]; then
    export WT_SAFARI="${browser#safari-}"
    if ! bash webtransport/scripts/safari.sh prepare; then
      red "$browser could not be started"
      bash webtransport/scripts/safari.sh finish || true
      unset WT_SAFARI
      continue
    fi
  fi
  run_browser "$browser" jsBrowserTest
  run_browser "$browser" wasmJsBrowserTest
  if [ "$browser" != chrome ]; then
    bash webtransport/scripts/safari.sh finish || true
    unset WT_SAFARI KARMA_OPENED_BROWSER
  fi
done
[ "$RED" = 0 ] || exit 1
[ "${WT_KEEP_EVIDENCE:-}" != true ] || exit 0
# Green: the recordings are megabytes a run and nobody reads them.
rm -f "${WORK:?}"/*.trace "${WORK:?}"/*.netlog.json "${WORK:?}"/*.chrome.log "${WORK:?}"/*.system.log "${WORK:?}"/*.png
