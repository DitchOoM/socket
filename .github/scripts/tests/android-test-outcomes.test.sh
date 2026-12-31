#!/usr/bin/env bash
#
# Tests for scripts/android-test-outcomes.sh: how a module's instrumented-test run is classified, and
# which failed adb commands are left once the expected non-zero exits are removed. The fixtures are cut
# from an API 35 run in which :http3 ran 34 tests with one failure, Gradle stopped there,
# :webtransport had already started, and :quic-quiche never began.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
lib="$here/../../../scripts/android-test-outcomes.sh"
pass=0
fail=0
# shellcheck source=scripts/android-test-outcomes.sh
source "$lib"

check() { # <name> <expected> <actual>
  if [ "$2" = "$3" ]; then echo "ok: $1"; pass=$((pass + 1)); else
    echo "FAIL: $1"; printf '    expected: %s\n    actual:   %s\n' "$2" "$3"; fail=$((fail + 1))
  fi
}

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
cd "$tmp" || exit 1

result() { # <module> <testsuites header attributes>
  local dir="$1/build/outputs/androidTest-results/connected/debug"
  mkdir -p "$dir"
  printf "<?xml version='1.0' encoding='UTF-8' ?>\n<testsuites %s>\n</testsuites>\n" "$2" >"$dir/TEST-test(AVD) - 15.xml"
}
result "." 'tests="8" failures="0" errors="0" skipped="2" time="0.000"'
result http3 'tests="34" failures="1" errors="0" skipped="0" time="0.000"'
result webtransport 'tests="5" failures="0" errors="0" skipped="0" time="0.000"'
result socket-erroring 'tests="3" failures="0" errors="2" skipped="0" time="0.000"'
result socket-empty 'tests="0" failures="0" errors="0" skipped="0" time="0.000"'

# The Gradle output's task lines, in the order the run printed them.
cat >gradle-stopped.txt <<'EOF'
> Task :connectedDebugAndroidTest
> Task :http3:connectedDebugAndroidTest
> Task :http3:connectedDebugAndroidTest FAILED
> Task :webtransport:connectedDebugAndroidTest
> Task :socket-empty:connectedDebugAndroidTest
EOF

check "a module that ran tests and none failed passed" "PASSED 8" "$(module_outcome . gradle-stopped.txt 1)"
check "a module whose tests failed says how many of how many" "FAILED 1/34" "$(module_outcome http3 gradle-stopped.txt 1)"
check "errors count as failures" "FAILED 2/3" "$(module_outcome socket-erroring gradle-stopped.txt 1)"
check "a module that started after the failure and passed passed" "PASSED 5" "$(module_outcome webtransport gradle-stopped.txt 1)"
check "a module Gradle never reached was not started, not 'ran none'" "NOT_STARTED" "$(module_outcome quic gradle-stopped.txt 1)"
check "a module that started and reported zero tests ran none" "RAN_NONE 0" "$(module_outcome socket-empty gradle-stopped.txt 1)"
check "with no Gradle failure, a module with no result ran none" "RAN_NONE no result file" "$(module_outcome quic gradle-stopped.txt 0)"
check "a missing Gradle output file never hides a module with no result" "NOT_STARTED" "$(module_outcome quic missing.txt 1)"

# Verbatim from the run's adb journal (the lines it flagged FAILED), plus one install failure in the
# install guard's own wording.
cat >journal.txt <<'EOF'
21:23:58.634 end   pid=14598 rc=1 68ms FAILED adb -s emulator-5554 shell test -d /sdcard/Android/media/com.ditchoom.socket/additional_test_output | stderr: 
21:23:59.774 end   pid=13839 rc=143 13060ms FAILED adb -s emulator-5554 logcat -v threadtime -b main -b crash -T 11-10 21:23:46.000 | stderr: 
21:26:15.030 end   pid=19573 rc=1 15ms FAILED adb -s emulator-5554 shell test -d /sdcard/Android/media/com.ditchoom.http.h3/additional_test_output | stderr: 
21:26:15.200 end   pid=19104 rc=143 14604ms FAILED adb -s emulator-5554 logcat -v threadtime -b main -b crash -T 11-10 21:26:00.000 | stderr: 
21:26:16.100 end   pid=19999 (install guard) rc=1 FAILED adb -s emulator-5554 install -t -g /work/app.apk | output: Failure [INSTALL_FAILED_ALREADY_EXISTS]
21:26:17.000 end   pid=20001 rc=1 30ms FAILED adb -s emulator-5554 shell pm list packages | stderr: 
EOF
check "only abnormal adb commands remain" "2" "$(failed_adb_commands journal.txt | wc -l | tr -d ' ')"
check "the install failure is kept" "1" "$(failed_adb_commands journal.txt | grep -c INSTALL_FAILED_ALREADY_EXISTS)"
check "another probe that exits 1 is kept" "1" "$(failed_adb_commands journal.txt | grep -c 'pm list packages')"
check "a missing journal yields nothing" "0" "$(failed_adb_commands missing-journal.txt | wc -l | tr -d ' ')"

# Tracked paths as `git ls-files` prints them: the root project's test, a module with sources and
# resources, a Java-only module, and a module whose test set holds only resources.
tracked="src/androidInstrumentedTest/kotlin/com/ditchoom/tcp/LoopbackEchoInstrumentedTest.kt
quic-quiche/src/androidInstrumentedTest/AndroidManifest.xml
quic-quiche/src/androidInstrumentedTest/kotlin/com/ditchoom/quic/quiche/AndroidQuicTests.kt
quic-quiche/src/androidInstrumentedTest/resources/certs/cert.crt
socket-legacy/src/androidInstrumentedTest/java/com/ditchoom/LegacyTest.java
webtransport/src/androidInstrumentedTest/resources/certs/cert.crt
webtransport/src/androidInstrumentedTest/resources/certs/cert.key"
check "modules with test sources are listed, the root as '.', a resources-only set is not" \
  ". quic-quiche socket-legacy" \
  "$(modules_with_instrumented_tests <<<"$tracked" | tr '\n' ' ' | sed 's/ $//')"

modules=$'.\nhttp3\nquic-quiche\nwebtransport'
check "the quic shard runs the quiche module alone" "quic-quiche" "$(modules_of_shard quic <<<"$modules" | tr '\n' ' ' | sed 's/ $//')"
check "a quiche slice runs the quiche module alone" "quic-quiche" "$(modules_of_shard quic-edge-1 <<<"$modules" | tr '\n' ' ' | sed 's/ $//')"
check "an unknown quiche slice is refused" "2" "$(modules_of_shard quic-sideways <<<"$modules" 2>/dev/null; echo $?)"
check "the rest shard runs every other module" ". http3 webtransport" "$(modules_of_shard rest <<<"$modules" | tr '\n' ' ' | sed 's/ $//')"
check "the two shards together are every module" "$modules" "$( { modules_of_shard quic <<<"$modules"; modules_of_shard rest <<<"$modules"; } | sort)"
check "a lane that is not sharded runs every module" "$modules" "$(modules_of_shard all <<<"$modules")"
check "an unknown shard is refused" "2" "$(modules_of_shard sideways <<<"$modules" 2>/dev/null; echo $?)"
check "the rest shard's tasks leave the quiche module's out" \
  "connectedAndroidTest -x :quic-quiche:connectedAndroidTest -x :quic-quiche:connectedDebugAndroidTest" "$(shard_gradle_tasks rest)"
# `rest` as four shards: every module of `rest` in exactly one, none lost, none twice, and the root and a new module included.
more=$'.\nhttp\nhttp-core\nhttp-tunnel-testkit\nhttp1\nhttp2-testkit\nhttp3\nio\nquic-quiche\ntcp\nwebsocket\nwebtransport\nhttp4'
union=$(for s in $ANDROID_REST_SHARDS; do modules_of_shard "$s" <<<"$more"; done | sort)
check "the parts of rest are every module of rest, each once" "$(modules_of_shard rest <<<"$more" | sort)" "$union"
check "rest-http is the application-layer HTTP modules" "http http-core http-tunnel-testkit" "$(modules_of_shard rest-http <<<"$more" | tr '\n' ' ' | sed 's/ $//')"
check "rest-wire is the wire-format HTTP modules" "http1 http2-testkit http3" "$(modules_of_shard rest-wire <<<"$more" | tr '\n' ' ' | sed 's/ $//')"
check "rest-websocket is the WebSocket module alone" "websocket" "$(modules_of_shard rest-websocket <<<"$more" | tr '\n' ' ' | sed 's/ $//')"
check "rest-other is every other module, the root and a new one included" ". http4 io tcp webtransport" "$(modules_of_shard rest-other <<<"$more" | sort | tr '\n' ' ' | sed 's/ $//')"
check "an unknown part of rest is refused" "2" "$(modules_of_shard rest-sideways <<<"$more" 2>/dev/null; echo $?)"
check "rest-http runs the connected task of each of its modules" \
  ":http:connectedAndroidTest :http-core:connectedAndroidTest :http-json:connectedAndroidTest :http-quic:connectedAndroidTest :http-testkit:connectedAndroidTest :http-tunnel:connectedAndroidTest :http-tunnel-testkit:connectedAndroidTest" \
  "$(shard_gradle_tasks rest-http | tr '\n' ' ' | sed 's/ $//')"
other_tasks=" $(shard_gradle_tasks rest-other | tr '\n' ' ') "
check "rest-other is the aggregate task less the quiche module's and the other parts'" "1" \
  "$(case "$other_tasks" in " connectedAndroidTest -x :quic-quiche:connectedAndroidTest "*) echo 1 ;; *) echo 0 ;; esac)"
every_other_left_out=1
for m in $ANDROID_REST_HTTP_MODULES $ANDROID_REST_WIRE_MODULES $ANDROID_REST_WEBSOCKET_MODULES; do
  case "$other_tasks" in *" -x :$m:connectedAndroidTest -x :$m:connectedDebugAndroidTest "*) ;; *) every_other_left_out=0 ;; esac
done
check "rest-other leaves out every module of the other parts" "1" "$every_other_left_out"
# Every module a part names is a module of the tree: a rename that left the old name here would run nothing of it.
named_missing=""
for m in $ANDROID_REST_HTTP_MODULES $ANDROID_REST_WIRE_MODULES $ANDROID_REST_WEBSOCKET_MODULES; do
  [ -f "$here/../../../$m/build.gradle.kts" ] || named_missing="$named_missing $m"
done
check "every module the thirds name exists" "" "$named_missing"
check "the quic shard's tasks are the quiche module's" ":quic-quiche:connectedAndroidTest" "$(shard_gradle_tasks quic)"


# The quiche shards cover every test class, and the workflow runs exactly them.
root="$(cd "$here/../../.." && pwd)"
check "a slice's tasks are the quiche module's" ":quic-quiche:connectedAndroidTest" "$(shard_gradle_tasks quic-core)"
check "the workflow's matrix is the quiche slices and the three thirds of rest" "$ANDROID_QUIC_SHARDS $ANDROID_REST_SHARDS" \
  "$(sed -nE 's/^ *shard: \[(.*)\]$/\1/p' "$root/.github/workflows/android_integration.yaml" | tr -d ',' )"
for s in $ANDROID_QUIC_SHARDS; do
  check "slice $s has runner arguments" "1" "$([ -n "$(shard_runner_args "$s")" ] && echo 1 || echo 0)"
done
# Every test class in the quiche module's instrumented APK (androidInstrumentedTest, coreTest, coreDeviceTest) lands in one slice:
# the edge slices are halves of one package by hash, so the two are the one package's whole.
unassigned=""
edge_parts=$(for s in $ANDROID_QUIC_SHARDS; do case "$s" in quic-edge-*) shard_runner_args "$s" ;; esac; done)
check "the edge package is run by eight parts" "8" "$(grep -c 'numShards=8' <<<"$edge_parts")"
check "each part has an index of its own, 0 to 7" "0 1 2 3 4 5 6 7" "$(grep -o 'shardIndex=[0-9]*' <<<"$edge_parts" | cut -d= -f2 | sort | tr '\n' ' ' | sed 's/ $//')"
check "a ninth part is refused" "2" "$(shard_runner_args quic-edge-8 2>/dev/null; echo $?)"
while IFS= read -r f; do
  pkg=$(sed -nE 's/^package +([A-Za-z0-9_.]+).*/\1/p' "$root/$f" | head -1)
  [ -n "$pkg" ] || continue
  grep -qE '@Test|@org.junit.Test' "$root/$f" || continue
  shard=$(quic_shard_of_class "$pkg.X")
  case "$shard" in
    quic-device | quic-core | quic-edge-\*) ;;
    *) unassigned="$unassigned $f" ;;
  esac
done < <(cd "$root" && git ls-files -- 'quic-quiche/src/androidInstrumentedTest/*.kt' 'quic-quiche/src/coreTest/*.kt' 'quic-quiche/src/coreDeviceTest/*.kt')
check "every instrumented test class is in a shard" "" "$unassigned"

echo "---"
echo "$pass passed, $fail failed"
[ "$fail" -eq 0 ]
