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
if grep -qF '2 file(s)' <<<"$out"; then ok "the count of trace files is reported"; else bad "the count was not reported" "$out"; fi

# Nothing pulled: nothing gathered, and the function does not fail.
mkdir -p "$tmp/empty"
if (cd "$tmp/empty" && core_flight_gather . core-flight >/dev/null) && [ -z "$(find "$tmp/empty/core-flight" -type f)" ]; then
  ok "a run with nothing pulled gathers nothing"
else
  bad "a run with nothing pulled failed or gathered something"
fi

echo "$pass passed, $fail failed"
[ "$fail" -eq 0 ]
