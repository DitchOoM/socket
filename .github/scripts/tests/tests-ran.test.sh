#!/usr/bin/env bash
set -euo pipefail
here="$(cd "$(dirname "$0")/.." && pwd)"; t="$(mktemp -d)"; trap 'rm -rf "$t"' EXIT
fail() { echo "FAIL: $1"; exit 1; }
xml() { mkdir -p "$(dirname "$1")"; printf '<?xml version="1.0"?>\n<testsuite name="x" tests="%s" skipped="0">\n' "$2" > "$1"; }
xml "$t/quic/build/test-results/jvmTest/TEST-old.xml" 50; touch -t 202001010000 "$t/quic/build/test-results/jvmTest/TEST-old.xml"
touch -t 202101010000 "$t/start"
[ "$(bash "$here/tests-ran.sh" :quic:jvmTest "$t/start" "$t")" = 0 ] || fail "results of an earlier run were counted"
for i in $(seq 1 3000); do xml "$t/quic/build/test-results/jvmSimTest/TEST-a-class-of-another-task-with-a-long-name-$i.xml" 1; done
[ "$(bash "$here/tests-ran.sh" :quic:jvmTest "$t/start" "$t")" = 0 ] || fail "another task's results were counted"
xml "$t/quic/build/test-results/jvmTest/TEST-a.xml" 7; xml "$t/quic/build/test-results/jvmTest/TEST-b.xml" 4
[ "$(bash "$here/tests-ran.sh" :quic:jvmTest "$t/start" "$t")" = 11 ] || fail "7 and 4 tests are not 11"
xml "$t/build/test-results/jvmTest/TEST-r.xml" 2
[ "$(bash "$here/tests-ran.sh" jvmTest "$t/start" "$t")" = 2 ] || fail "the root module's task"
[ "$(bash "$here/tests-ran.sh" :none:jvmTest "$t/start" "$t")" = 0 ] || fail "a module without results"
echo "ok"
