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
a="$tmp/repo/quic-quiche/build/outputs/connected_android_test_additional_output/debugAndroidTest/connected/emulator-5554 - 15/core-flight"
b="$tmp/repo/http3/build/outputs/connected_android_test_additional_output/debugAndroidTest/connected/emulator-5554 - 15/core-flight"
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
apk="$repo/quic-quiche/build/outputs/apk/androidTest/debug/quic-quiche-debug-androidTest.apk"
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

# A hung run, before the lane kills it: the device's additional test output, the heap and the ART thread dump are pulled
# where core_flight_gather finds them, and a manifest line names the lane's files for the running test.
device="$tmp/device"
mkdir -p "$device/sdcard/out/core-flight/HungTests" "$device/data/anr" "$device/data/local/tmp" "$tmp/bin"
echo 'stalled at +180 s' >"$device/sdcard/out/core-flight/HungTests/hangs.stalled.jobs.txt"
echo '{"test":"HungTests.hangs","lane":"local","stalled":"+180s","files":["core-flight/HungTests/hangs.stalled.jobs.txt"]}' >"$device/sdcard/out/core-flight/manifest.jsonl"
echo '"Instr: runner" prio=5 tid=15 TimedWaiting' >"$device/data/anr/trace_00"
cat >"$tmp/bin/adb" <<'STUB'
#!/usr/bin/env bash
# A device whose filesystem is $FAKE_DEVICE: pull copies from it, and the shell answers the commands the lane sends.
case "$1" in
  pull) if [ -d "$FAKE_DEVICE$2" ]; then cp -R "$FAKE_DEVICE$2" "$3"; else cp "$FAKE_DEVICE$2" "$3"; fi ;;
  shell)
    case "$2" in
      *"am dumpheap"*) echo "$2" >>"$FAKE_DEVICE/dumpheap-calls"; head -c 5000 /dev/zero >"$FAKE_DEVICE/data/local/tmp/com.example.test.stalled.hprof" ;;
      "stat -c %s "*) wc -c <"$FAKE_DEVICE/data/local/tmp/com.example.test.stalled.hprof" | tr -d ' ' ;;
      *"/data/anr/"*) cat "$FAKE_DEVICE/data/anr/trace_00" ;;
    esac ;;
esac
STUB
chmod +x "$tmp/bin/adb"
repo="$tmp/hung"
mkdir -p "$repo"
dest="build/outputs/connected_android_test_additional_output/stalled/com.example.test"
out=$(cd "$repo" && export PATH="$tmp/bin:$PATH" FAKE_DEVICE="$device" CORE_FLIGHT_HEAP_POLL_S=0 &&
  core_flight_pull_stalled com.example.test 3951 /sdcard/out "hangs(com.example.HungTests)" "$dest")
pulled="$repo/$dest/device/core-flight"
if grep -qF 'am dumpheap 3951 /data/local/tmp/com.example.test.stalled.hprof' "$device/dumpheap-calls" 2>/dev/null &&
  [ "$(wc -c <"$pulled/lane-stall/com.example.test.hprof" | tr -d ' ')" = "5000" ]; then
  ok "the test process's heap is dumped on the device and pulled whole"
else
  bad "the heap was not dumped and pulled" "$(cat "$device/dumpheap-calls" 2>/dev/null)" "$(ls -la "$pulled/lane-stall" 2>&1)"
fi
if grep -qF 'tid=15 TimedWaiting' "$pulled/lane-stall/com.example.test.art-stacks.txt"; then ok "the ART thread dump is kept beside it"; else bad "no thread dump" "$out"; fi
if [ -f "$pulled/HungTests/hangs.stalled.jobs.txt" ]; then ok "the in-process stall watch's files survive the kill"; else bad "the watch's files were not pulled" "$(cd "$repo" && find . -type f)"; fi
if [ "$(tail -1 "$pulled/manifest.jsonl")" = '{"test":"HungTests.hangs","lane":"lane-stall","stalled":"lane","files":["core-flight/lane-stall/com.example.test.hprof","core-flight/lane-stall/com.example.test.art-stacks.txt"]}' ] &&
  [ "$(wc -l <"$pulled/manifest.jsonl" | tr -d ' ')" = "2" ]; then
  ok "a manifest line names the lane's files for the running test, after the watch's"
else
  bad "the manifest is wrong" "$(cat "$pulled/manifest.jsonl" 2>/dev/null)"
fi
(cd "$repo" && core_flight_gather . core-flight >/dev/null)
if [ -f "$repo/core-flight/lane-stall/com.example.test.hprof" ] && [ -f "$repo/core-flight/HungTests/hangs.stalled.jobs.txt" ] &&
  [ "$(wc -l <"$repo/core-flight/manifest.jsonl" | tr -d ' ')" = "2" ]; then
  ok "the gather finds the stalled run's files where the manifest says"
else
  bad "the gather missed the stalled run" "$(cd "$repo" && find core-flight -type f 2>&1)"
fi

# A run the lane stopped mid-pull: the plugin's pull holds recordings but not manifest.jsonl (pulled last), which the device
# still has. The gather says so, and the lane's re-pull of the device's directory brings the manifest where it looks.
cut="$tmp/cut"
cutdir="$cut/quic-quiche/build/outputs/connected_android_test_additional_output/debugAndroidTest/connected/emulator-5554/core-flight"
mkdir -p "$cutdir/BigTests"
echo 'v1 1 TIMER_FIRED' >"$cutdir/BigTests/many.server-1.trace"
out=$(cd "$cut" && core_flight_gather . core-flight)
if grep -qF '::warning title=Core flight recordings have no manifest::' <<<"$out" && [ -f "$cut/core-flight/BigTests/many.server-1.trace" ]; then
  ok "recordings without a manifest are kept and warned about"
else
  bad "no warning for recordings without a manifest" "$out"
fi
mkdir -p "$device/sdcard/Android/media/com.example.test/additional_test_output/core-flight/BigTests"
echo 'v1 1 TIMER_FIRED' >"$device/sdcard/Android/media/com.example.test/additional_test_output/core-flight/BigTests/many.server-1.trace"
echo 'v1 2 TIMER_FIRED' >"$device/sdcard/Android/media/com.example.test/additional_test_output/core-flight/BigTests/many.server-2.trace"
echo '{"test":"BigTests.many","lane":"local","files":["core-flight/BigTests/many.server-1.trace","core-flight/BigTests/many.server-2.trace"]}' >"$device/sdcard/Android/media/com.example.test/additional_test_output/core-flight/manifest.jsonl"
cat >"$tmp/bin/adb" <<'STUB'
#!/usr/bin/env bash
case "$1" in
  pull) mkdir -p "$3" && cp -R "$FAKE_DEVICE$2" "$3" ;;
  shell)
    case "$2" in
      *"-type f"*) find "$FAKE_DEVICE"/sdcard/Android -path '*core-flight*' -type f 2>/dev/null | sed "s|^$FAKE_DEVICE||" ;;
      *) find "$FAKE_DEVICE"/sdcard/Android/media "$FAKE_DEVICE"/sdcard/Android/data -maxdepth 5 -type d -name core-flight 2>/dev/null | sed "s|^$FAKE_DEVICE||" ;;
    esac ;;
esac
STUB
rm -rf "$cut/core-flight"
out=$(cd "$cut" && export PATH="$tmp/bin:$PATH" FAKE_DEVICE="$device" &&
  core_flight_repull_device build/outputs/connected_android_test_additional_output/repulled && core_flight_gather . core-flight)
if [ "$(wc -l <"$cut/core-flight/manifest.jsonl" 2>/dev/null | tr -d ' ')" = "1" ] && [ -f "$cut/core-flight/BigTests/many.server-2.trace" ] &&
  ! grep -qF '::warning' <<<"$out"; then
  ok "the device's directory is re-pulled: its manifest and the files the cut pull missed reach core-flight/"
else
  bad "the re-pull did not complete the gather" "$out" "$(cd "$cut" && find . -type f 2>&1)"
fi

# API 29 and below: the instrumentation's output is under /sdcard/Android/data/<pkg>/files, not /sdcard/Android/media. The re-pull
# finds it there, and the follower, running beside the tests, has pulled it before the plugin uninstalls the test app.
old29="$tmp/old29"
mkdir -p "$old29" "$device/sdcard/Android/data/com.example.old/files/core-flight/OldTests"
echo 'v1 9 TIMER_FIRED' >"$device/sdcard/Android/data/com.example.old/files/core-flight/OldTests/red.server-1.trace"
echo '{"test":"OldTests.red","lane":"local","files":["core-flight/OldTests/red.server-1.trace"]}' >"$device/sdcard/Android/data/com.example.old/files/core-flight/manifest.jsonl"
out=$(cd "$old29" && export PATH="$tmp/bin:$PATH" FAKE_DEVICE="$device" &&
  timeout 3 bash -c 'source "$1"; core_flight_follow_device build/outputs/connected_android_test_additional_output/repulled 1' _ "$here/../../../scripts/android-core-flight.sh" || true
  core_flight_gather . core-flight)
if [ -f "$old29/core-flight/OldTests/red.server-1.trace" ] && grep -qF '"OldTests.red"' "$old29/core-flight/manifest.jsonl"; then
  ok "an API 29 device's /sdcard/Android/data output is followed and gathered before the test app is gone"
else
  bad "the API 29 output was not pulled" "$out" "$(cd "$old29" && find . -type f 2>&1)"
fi

echo "$pass passed, $fail failed"
[ "$fail" -eq 0 ]
