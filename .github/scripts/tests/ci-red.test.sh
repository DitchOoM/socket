#!/usr/bin/env bash
#
# Tests for ci-red.py, run against saved job logs (trimmed from two real red runs, under fixtures/ci-red/), never the network:
# `gh` is replaced by a stub that fails, so any call to it fails the test. The red-gate-jdk17 fixture is a run with an
# interop REGRESSION, a JDK 17 / JNI quiche failure and a Linux io-loop failure; scrub-wave is a run with a Lincheck failure,
# the same tests failing on JVM, JS, linuxX64 and macOS native, a wasm memory guard and a browser-only Node API use; infra
# has an apt lock and a compile error. Each failure is listed once with its platform, the first assertion line and the
# command that reruns it on its lane (the JDK 17 leg's flags come from the workflow's matrix); a downloaded artifact's flight
# bundle, replay file, sqlog and pcap are found by test name; a failed job with no failed test is labelled infrastructure or
# build failure, never a test failure; --coverage names the lanes that upload a flight bundle.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
script="$here/../ci-red.py"
fx="$here/fixtures/ci-red"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
pass=0
fail=0
check() { if [ "$2" -eq 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; fail=$((fail + 1)); fi; }
has() { grep -qF -- "$2" "$1"; }

mkdir -p "$tmp/bin"
printf '#!/bin/sh\necho "gh must not be called" >&2\nexit 99\n' >"$tmp/bin/gh"
chmod +x "$tmp/bin/gh"
red() { PATH="$tmp/bin:$PATH" python3 -I "$script" --offline "$1" >"$tmp/out" 2>&1; }

# --- run 1: interop REGRESSION, JDK 17 / JNI, io-loop
red "$fx/red-gate-jdk17"
[ $? -eq 1 ]; check "a run with failed jobs exits 1" $?
has "$tmp/out" "3 failed job(s)"; check "three failed jobs are named" $?
has "$tmp/out" "  test  ReadinessSeatTests.aCloseEndsTheWaitAndTheLoopLetsGoOfTheChannel [jvm] <- build-linux / Linux / JVM / JS / Android"
check "the io-loop test is in the summary with its job" $?
has "$tmp/out" "  test  CoreNativeCrossingTests.datagramsReadInBatchesCrossIntoQuicheOncePerDatagram [jvm] <- build-linux / QUIC quiche JVM (JDK 17 / JNI)"
check "the JDK 17 test is in the summary with its job" $?
has "$tmp/out" "  cell  REGRESSION our-server/quiche/handshakeloss <- quic-interop / gate"; check "the REGRESSION cell is in the summary" $?
[ "$(grep -c '^  test  ' "$tmp/out")" -eq 2 ] && [ "$(grep -c '^  cell  ' "$tmp/out")" -eq 1 ]
check "the summary lists exactly those failures" $?
has "$tmp/out" "assertion: java.lang.AssertionError: the loop still holds the closed channel's key"; check "the first assertion line is printed" $?
has "$tmp/out" '--tests "*CoreNativeCrossingTests.datagramsReadInBatchesCrossIntoQuicheOncePerDatagram*" -PjvmTestLauncher=17 -PquicheJvmBackend=jni'
check "the JDK 17 leg's rerun carries the leg's launcher and backend flags" $?
has "$tmp/out" "./gradlew :io-loop:jvmTest --tests"; check "the failed Gradle task is the rerun's task" $?
has "$tmp/out" "failed Gradle tasks: :quic-quiche:jvmTest"; check "the failed Gradle tasks are listed" $?
has "$tmp/out" "more evidence, not downloaded: leakkit-linux-quiche-jvm-3, jfr-ring-linux-quiche-jvm-jdk17-jni"
check "the lane's other artifacts are named, not downloaded" $?
has "$tmp/out" "note: attempt 1: OurFault(close): quiche-server-3d0a13097d20565f580e13257607bfae.sqlog"; check "the cell's verdict note is printed" $?
has "$tmp/out" "(shard loss)"; check "the cell's interop shard comes from shards.json" $?
has "$tmp/out" "scripts/interop-to-sim offline our-server/quiche/handshakeloss --install"; check "a gating cell prints the command that replays its network" $?

# --- run 2: Lincheck, scrub tests on every platform, wasm guard, browser N22, macOS native
red "$fx/scrub-wave"
has "$tmp/out" "  test  DatagramsAtEndLincheckTest.everyDatagramOfTheEndIsFreedOnceAndNeverReadAfterItsFree <- build-linux / Lincheck quiche (rest)"
check "the Lincheck failure is listed with its shard" $?
has "$tmp/out" "  test  ScrubTests.nothingRecordedHoldsTheRecordingBack [js, node; jvm; linuxX64] <- build-linux / Linux / JVM / JS / Android"
check "one test failing on three platforms is one summary line naming them" $?
has "$tmp/out" "  test  TcpReplayTests.wasmLinearMemoryGuard [wasmJs, node] <-"; check "the wasm memory guard is listed" $?
has "$tmp/out" "  test  WrapNodeErrorMappingTests.n22_econnabortedOnReadOrWrite_isDestroyedByOsExceptOnWindows [js, browser] <-"
check "the browser-only failure drops the browser's version from its platform" $?
has "$tmp/out" "  test  AnswerEndsTests.theBodyPiecesSurviveTheScrubSoAScrubbedFileIsCutAtEveryPieceToo [macosArm64] <- build-apple / Integration Tests (macOS ARM64)"
check "a K/N gtest [  FAILED  ] line is listed once, with the native target" $?
[ "$(grep -c 'AnswerEndsTests.theBodyPiecesSurviveTheScrubSoAScrubbedFileIsCutAtEveryPieceToo \[macosArm64\]' "$tmp/out")" -eq 2 ]
check "the gtest summary list repeating the name does not make a second failure" $?
has "$tmp/out" "--ktest_filter=com.ditchoom.http.testkit.AnswerEndsTests.theBodyPiecesSurviveTheScrubSoAScrubbedFileIsCutAtEveryPieceToo"
check "the native rerun has the gtest filter for the test binary" $?
has "$tmp/out" './gradlew :http-testkit:linuxX64Test --tests "com.ditchoom.http.testkit.ScrubTests.nothingRecordedHoldsTheRecordingBack"'
check "the linuxX64 rerun names its Gradle task" $?
has "$tmp/out" './gradlew :tcp:jsBrowserTest --tests "com.ditchoom.tcp.WrapNodeErrorMappingTests.n22_'; check "the browser rerun names jsBrowserTest" $?
has "$tmp/out" "needs a headless Chrome"; check "the browser rerun says it needs Chrome" $?
has "$tmp/out" "flight: none (artifact not available)"; check "a failure with no artifact says its flight bundle is not available" $?
has "$tmp/out" "evidence check here: not run (no artifact of this lane to read: no bundle was looked at)"; check "with nothing downloaded the check says it was not run" $?
has "$tmp/out" "evidence gap check the job itself ran: 10 of 10 failed test(s) left no bundle"; check "the job's own evidence-gap verdict is repeated, labelled as the job's" $?
has "$tmp/out" "rerun on Mac (Apple silicon): gradle: "; check "the Mac rig is named for the macOS job" $?
has "$tmp/out" "rerun on Linux rig (x64): "; check "the Linux rig is named for the Linux job" $?

# --- evidence: flight bundle, replay file, manifest, sqlog and pcap are found in a downloaded artifact
cp -R "$fx/scrub-wave" "$tmp/wave"
cp -R "$fx/red-gate-jdk17" "$tmp/gate"
lc="$tmp/wave/artifacts/test-reports-linux-lincheck-quiche-3/work/quic-quiche/build/core-flight/DatagramsAtEndLincheckTest"
mkdir -p "$lc"
: >"$lc/everyDatagramOfTheEndIsFreedOnceAndNeverReadAfterItsFree.failure.txt"
: >"$lc/everyDatagramOfTheEndIsFreedOnceAndNeverReadAfterItsFree.replay.recording"
: >"$lc/otherTest.failure.txt"
mkdir -p "$tmp/wave/artifacts/core-flight-macos-arm64-native/AnswerEndsTests"
: >"$tmp/wave/artifacts/core-flight-macos-arm64-native/AnswerEndsTests/theBodyPiecesSurviveTheScrubSoAScrubbedFileIsCutAtEveryPieceToo.layers.txt"
echo '{"test":"AnswerEndsTests.theBodyPiecesSurviveTheScrubSoAScrubbedFileIsCutAtEveryPieceToo","lane":"x","files":["manifest-named.trace"]}' >"$tmp/wave/artifacts/core-flight-macos-arm64-native/manifest.jsonl"
: >"$tmp/wave/artifacts/core-flight-macos-arm64-native/manifest-named.trace"
red "$tmp/wave"
has "$tmp/out" "flight: $tmp/wave/artifacts/test-reports-linux-lincheck-quiche-3/work/quic-quiche/build/core-flight/DatagramsAtEndLincheckTest/everyDatagramOfTheEndIsFreedOnceAndNeverReadAfterItsFree.failure.txt"
check "a flight file named after the test is listed with its local path" $?
has "$tmp/out" "replay: $lc/everyDatagramOfTheEndIsFreedOnceAndNeverReadAfterItsFree.replay.recording"; check "a .replay.recording file is listed as the replay" $?
! has "$tmp/out" "otherTest.failure.txt"; check "another test's bundle is not this test's" $?
has "$tmp/out" "flight: $tmp/wave/artifacts/core-flight-macos-arm64-native/AnswerEndsTests/theBodyPiecesSurviveTheScrubSoAScrubbedFileIsCutAtEveryPieceToo.layers.txt"
check "a core-flight-* artifact's root is a flight directory" $?
mi="$tmp/wave/artifacts/core-flight-macos-arm64-native/manifest-named.trace"
has "$tmp/out" "flight: $mi"; check "a file a manifest line names for the test is listed" $?

ql="$tmp/gate/artifacts/interop-logs-our-server-quiche-loss/logs/peer_quiche/handshakeloss"
mkdir -p "$ql/server/qlog" "$ql/sim" "$ql/client/qlog" "$tmp/gate/artifacts/interop-results-our-server-quiche-loss/failed-logs/our-server__quiche"
: >"$ql/server/qlog/quiche-server-3d0a13097d20565f580e13257607bfae.sqlog"
: >"$ql/server/qlog/quiche-server-aaaa.sqlog"
: >"$ql/sim/trace_node_left.pcap"
: >"$ql/server/keys.log"
: >"$tmp/gate/artifacts/interop-results-our-server-quiche-loss/failed-logs/our-server__quiche/handshakeloss.tar.gz"
red "$tmp/gate"
first="$(grep -m1 '      sqlog: ' "$tmp/out")"
case "$first" in *quiche-server-3d0a13097d20565f580e13257607bfae.sqlog) ok=0 ;; *) ok=1 ;; esac
check "the sqlog the verdict names is listed first" $ok
has "$tmp/out" "pcap: $ql/sim/trace_node_left.pcap"; check "the cell's pcap is listed" $?
has "$tmp/out" "keylog: $ql/server/keys.log"; check "the cell's keylog is listed" $?
has "$tmp/out" "tarball: $tmp/gate/artifacts/interop-results-our-server-quiche-loss/failed-logs/our-server__quiche/handshakeloss.tar.gz"
check "the failed-cell tarball is listed" $?

# --- a browser cannot write files: a bundle file printed to the log between markers is decoded and listed for its test
cp -R "$fx/scrub-wave" "$tmp/mark"
b64="$(printf 'the failure text' | base64 | tr -d '\n')"
printf "LOG: '::core-flight-file::tcp/build/core-flight/ScrubTests/nothingRecordedHoldsTheRecordingBack.failure.txt::%s::end::'\n" "$b64" >>"$tmp/mark/logs/1202.log"
red "$tmp/mark"
has "$tmp/out" "browser bundle files printed to the log: 1"; check "a marker line in the log is counted" $?
f="$(grep -m1 '      flight: .*mark.*nothingRecordedHoldsTheRecordingBack.failure.txt' "$tmp/out" | sed 's/.*flight: //')"
[ -n "$f" ] && [ "$(cat "$f")" = "the failure text" ]; check "the marker's file is decoded and listed as the test's flight file" $?

# --- --no-download says the evidence check was not run (it used to repeat the job's "every one has a bundle" beside "artifact not available")
python3 -I "$script" --offline "$fx/scrub-wave" >"$tmp/out" 2>&1
has "$tmp/out" "evidence check here: not run"; check "with no artifact the check says it was not run" $?

# --- infrastructure and build failures are labelled, and are not tests
red "$fx/infra"
has "$tmp/out" "INFRA FAILURE (no test failed): apt/dpkg lock held by another process"; check "an apt lock is labelled infrastructure" $?
has "$tmp/out" "BUILD/SETUP FAILURE (no test failed, no infra signature)"; check "a compile error is a build failure, not a test or infra" $?
[ "$(grep -c '^  test  ' "$tmp/out")" -eq 0 ]; check "an infra run lists no failed test" $?
! has "$tmp/out" "build-linux / Linux / JVM / JS / Android"; check "a green job is not listed" $?
red "$fx/infra"; python3 -I "$script" --offline "$fx/infra" --job malloc >"$tmp/out" 2>&1
[ "$(grep -c '^JOB ' "$tmp/out")" -eq 1 ]; check "--job narrows to the jobs whose name has the text" $?

# --- the lanes that leave a flight bundle
python3 -I "$script" --coverage >"$tmp/out" 2>&1
has "$tmp/out" "build-linux : quiche-jvm"; check "--coverage lists the quiche JVM lane" $?
grep -E "^build-linux : quiche-jvm" "$tmp/out" | grep -q " yes "; check "the quiche JVM lane uploads its flight bundles" $?
grep -E "^quic-interop-native : linux-kn " "$tmp/out" | grep -q " yes "; check "the native interop lane uploads its flight bundles" $?
grep -E "^build-linux : abi-linux" "$tmp/out" | grep -q " NO "; check "a lane that runs no test of ours is still named as uploading none" $?

echo "passed: $pass failed: $fail"
[ "$fail" -eq 0 ]
