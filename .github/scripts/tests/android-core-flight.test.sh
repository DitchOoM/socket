#!/usr/bin/env bash
#
# Tests for scripts/android-core-flight.sh: the flight files failed instrumented tests wrote into the pulled additional
# test output are gathered under one core-flight/, where their manifest lines say they are.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
# shellcheck source=scripts/android-core-flight.sh
source "$here/../../../scripts/android-core-flight.sh"
pass=0
fail=0
ok() { echo "ok: $1"; pass=$((pass + 1)); }
bad() { echo "FAIL: $1"; shift; for l in "$@"; do printf '    %s\n' "$l"; done; fail=$((fail + 1)); }

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

# Two modules' pulled output, as the Android Gradle plugin lays it out.
a="$tmp/repo/socket-quic-quiche/build/outputs/connected_android_test_additional_output/debugAndroidTest/connected/emulator-5554 - 15/core-flight"
b="$tmp/repo/socket-http3/build/outputs/connected_android_test_additional_output/debugAndroidTest/connected/emulator-5554 - 15/core-flight"
mkdir -p "$a/SharedClientLoopTests" "$b/H3Tests"
echo 'v1 1 TIMER_FIRED' >"$a/SharedClientLoopTests/echo.client-0.trace"
echo 'closed' >"$a/SharedClientLoopTests/echo.quic-core-server.loop"
echo '{"test":"SharedClientLoopTests.echo","lane":"local","files":["core-flight/SharedClientLoopTests/echo.client-0.trace"]}' >"$a/manifest.jsonl"
echo 'v1 2 TIMER_FIRED' >"$b/H3Tests/get.server-1.trace"
echo '{"test":"H3Tests.get","lane":"local","files":["core-flight/H3Tests/get.server-1.trace"]}' >"$b/manifest.jsonl"

out=$(cd "$tmp/repo" && core_flight_gather . core-flight)
got="$tmp/repo/core-flight"
if [ -f "$got/SharedClientLoopTests/echo.client-0.trace" ] && [ -f "$got/H3Tests/get.server-1.trace" ] && [ -f "$got/SharedClientLoopTests/echo.quic-core-server.loop" ]; then
  ok "every module's files land under core-flight/, by test class"
else
  bad "files were not gathered" "$(cd "$tmp/repo" && find core-flight -type f)"
fi
if [ "$(wc -l <"$got/manifest.jsonl" | tr -d ' ')" = "2" ] && grep -qF '"SharedClientLoopTests.echo"' "$got/manifest.jsonl" && grep -qF '"H3Tests.get"' "$got/manifest.jsonl"; then
  ok "the manifests are concatenated, one line per failed test"
else
  bad "the manifest is wrong" "$(cat "$got/manifest.jsonl" 2>/dev/null)"
fi
# Every path a manifest line names exists relative to the repository root.
missing=$(cd "$tmp/repo" && python3 -I -c 'import json,os,sys
for l in open("core-flight/manifest.jsonl"):
    for f in json.loads(l)["files"]:
        if not os.path.isfile(f): print(f)')
if [ -z "$missing" ]; then ok "the manifest's paths are where it says"; else bad "the manifest names missing files" "$missing"; fi
if grep -qF '2 trace file(s) among 3 file(s)' <<<"$out"; then ok "the count of trace files and of all files is reported"; else bad "the count was not reported" "$out"; fi

# Nothing pulled: nothing gathered, and the function does not fail.
mkdir -p "$tmp/empty"
if (cd "$tmp/empty" && core_flight_gather . core-flight >/dev/null) && [ -z "$(find "$tmp/empty/core-flight" -type f)" ]; then
  ok "a run with nothing pulled gathers nothing"
else
  bad "a run with nothing pulled failed or gathered something"
fi

# A heap dump: its suspended coroutines listed by the analyzer, given the test APKs, then gzipped for the upload.
repo="$tmp/heap"
apk="$repo/socket-quic-quiche/build/outputs/apk/androidTest/debug/socket-quic-quiche-debug-androidTest.apk"
mkdir -p "$repo/core-flight/EchoTests" "$(dirname "$apk")"
: >"$apk"
head -c 100000 /dev/zero >"$repo/core-flight/EchoTests/stalls.hprof"
echo '{"test":"EchoTests.stalls","lane":"local","files":["core-flight/EchoTests/stalls.hprof"]}' >"$repo/core-flight/manifest.jsonl"
cat >"$tmp/analyzer" <<'STUB'
#!/usr/bin/env bash
printf '%s\n' "$@" >"$ANALYZER_ARGS"
dir="${1#-PheapDir=}"
echo 'coroutine "reader" StandaloneCoroutine' >"$dir/EchoTests/stalls.suspended.txt"
sed -i.bak 's|stalls.hprof"|stalls.hprof","core-flight/EchoTests/stalls.suspended.txt"|' "$dir/manifest.jsonl" && rm -f "$dir/manifest.jsonl.bak"
STUB
chmod +x "$tmp/analyzer"
export ANALYZER_ARGS="$tmp/analyzer-args"
out=$(cd "$repo" && CORE_FLIGHT_ANALYZER="$tmp/analyzer" && core_flight_analyze_heaps . core-flight 35)
if [ "$(sed -n 1p "$ANALYZER_ARGS")" = "-PheapDir=$repo/core-flight" ] && [ "$(sed -n 2p "$ANALYZER_ARGS")" = "-PheapClasses=$apk" ]; then
  ok "the analyzer reads the gathered directory with the test APK as its classes"
else
  bad "the analyzer was not given the directory and the APK" "$(cat "$ANALYZER_ARGS" 2>/dev/null)"
fi
if [ -f "$repo/core-flight/EchoTests/stalls.suspended.txt" ] && [ -z "$out" ]; then ok "the suspended coroutines are listed beside the dump, quietly"; else bad "no list, or noise" "$out"; fi
out=$(core_flight_compress_heaps "$repo/core-flight")
if [ ! -e "$repo/core-flight/EchoTests/stalls.hprof" ] && gzip -t "$repo/core-flight/EchoTests/stalls.hprof.gz" &&
  [ "$(gzip -dc "$repo/core-flight/EchoTests/stalls.hprof.gz" | wc -c | tr -d ' ')" = "100000" ]; then
  ok "the dump is gzipped whole"
else
  bad "the dump was not gzipped whole" "$(ls -la "$repo/core-flight/EchoTests")"
fi
if grep -qF '"files":["core-flight/EchoTests/stalls.hprof.gz","core-flight/EchoTests/stalls.suspended.txt"]' "$repo/core-flight/manifest.jsonl"; then
  ok "the manifest names the gzipped dump and the list"
else
  bad "the manifest is wrong" "$(cat "$repo/core-flight/manifest.jsonl")"
fi
if grep -qE '^heap dump: EchoTests/stalls.hprof 100000 bytes, [0-9]+ gzipped$' <<<"$out"; then ok "the raw and gzipped sizes are reported"; else bad "the sizes were not reported" "$out"; fi

# An analyzer that fails is its own annotation, and the step goes on.
mkdir -p "$tmp/broken/core-flight/T"
: >"$tmp/broken/core-flight/T/m.hprof"
if out=$(cd "$tmp/broken" && CORE_FLIGHT_ANALYZER=false && core_flight_analyze_heaps . core-flight 29) &&
  grep -qF '::error title=Heap dump analyzer failed (API 29)::' <<<"$out"; then
  ok "a failed analyzer is annotated and does not fail the step"
else
  bad "a failed analyzer was not annotated, or failed the step" "$out"
fi

# No heap dump: the analyzer does not run.
rm -f "$ANALYZER_ARGS"
mkdir -p "$tmp/noheap/core-flight"
(cd "$tmp/noheap" && CORE_FLIGHT_ANALYZER="$tmp/analyzer" && core_flight_analyze_heaps . core-flight 35)
if [ ! -e "$ANALYZER_ARGS" ]; then ok "without a heap dump the analyzer does not run"; else bad "the analyzer ran without a heap dump"; fi

echo "$pass passed, $fail failed"
[ "$fail" -eq 0 ]
