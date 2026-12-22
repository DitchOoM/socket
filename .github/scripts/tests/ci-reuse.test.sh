#!/usr/bin/env bash
#
# Tests for scripts/ci-reuse.py: which jobs a partial dry run may carry from an earlier run. Fixture module graph with a
# quiche-like module (:quic-quiche) and an unrelated one (:http2); the earlier run's jobs are a JSON fixture.
set -uo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
script="$here/../../../scripts/ci-reuse.py"
tmp="$(cd "$(mktemp -d)" && pwd -P)"; trap 'rm -rf "$tmp"' EXIT
pass=0 fail=0
check() { if [ "$2" -eq 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; echo "stdout: [$OUT]"; echo "stderr: $ERR"; fail=$((fail + 1)); fi; }

cat >"$tmp/graph" <<'G'
dir : .
dir :quic-quiche quic-quiche
dir :quic-quiche-sim quic-quiche-sim
dir :quic-quiche-diag quic-quiche-diag
dir :udp-natives udp-natives
dir :tcp-natives tcp-natives
dir :io io
dir :http2 http2
dir :kit-testkit kit-testkit
edge :quic-quiche :io main
edge :quic-quiche-sim :quic-quiche main
edge :http2 :io main
edge :quic-quiche :kit-testkit test
edge :kit-testkit :io main
G
cat >"$tmp/table.json" <<'T'
{"jobs": {
 "linux/quiche-jvm": {"match": "QUIC quiche JVM (", "modules": [":quic-quiche", ":udp-natives"]},
 "apple/jvm-tests":  {"match": "JVM quiche (", "modules": [":quic-quiche"]},
 "linux/ghost":      {"match": "Ghost", "modules": [":not-in-the-graph"]}
}}
T
cat >"$tmp/jobs.json" <<'J'
{"jobs":[
 {"name":"build-linux / QUIC quiche JVM (FFM)","conclusion":"success"},
 {"name":"build-linux / QUIC quiche JVM (JDK 21 / JNI)","conclusion":"success"},
 {"name":"build-apple / JVM quiche (FFM)","conclusion":"success"},
 {"name":"build-linux / Ghost lane","conclusion":"success"}]}
J
run() { # <jobs file> <changed files...>
  local jobs="$1"; shift
  printf '%s\n' "$@" >"$tmp/files"
  OUT="$(python3 -I "$script" --base-sha HEAD --head-sha HEAD --jobs "$jobs" --table "$tmp/table.json" --graph "$tmp/graph" --files "$tmp/files" 2>"$tmp/err")"; ERR="$(cat "$tmp/err")"
}
carried() { printf ' %s ' "$OUT" | grep -q " $1 "; }

run "$tmp/jobs.json" http2/src/commonMain/A.kt
carried linux/quiche-jvm && carried apple/jvm-tests; check "an unrelated module's change carries the green quiche jobs" $?
! carried linux/ghost; check "a job naming a module the graph does not know runs (fail safe)" $?
run "$tmp/jobs.json" quic-quiche/src/jvmTest/A.kt
! carried linux/quiche-jvm && ! carried apple/jvm-tests; check "RED CASE: a test-only change inside the module misses: nothing carried" $?
run "$tmp/jobs.json" io/src/commonMain/A.kt
! carried linux/quiche-jvm; check "a change BELOW the module (:io) misses" $?
run "$tmp/jobs.json" kit-testkit/src/commonMain/A.kt
! carried linux/quiche-jvm; check "a test kit change misses: no kit barrier in CI reuse" $?
run "$tmp/jobs.json" .github/workflows/build-linux.yaml
[ -z "$OUT" ]; check "a workflow change carries nothing" $?
run "$tmp/jobs.json" scripts/gate-host.sh
[ -z "$OUT" ]; check "a scripts change carries nothing" $?
run "$tmp/jobs.json" some-new-dir/x.kt
[ -z "$OUT" ]; check "a path no module owns carries nothing (unknown input: the job runs)" $?
run "$tmp/jobs.json" build.gradle.kts
[ -z "$OUT" ]; check "a root build script change carries nothing" $?
run "$tmp/jobs.json" docs/a.md README.md
carried linux/quiche-jvm; check "a documentation-only change carries" $?
python3 -I - "$tmp/jobs.json" "$tmp/red.json" <<'P'
import json,sys
d=json.load(open(sys.argv[1])); d["jobs"][1]["conclusion"]="failure"; json.dump(d,open(sys.argv[2],"w"))
P
run "$tmp/red.json" http2/src/A.kt
! carried linux/quiche-jvm && carried apple/jvm-tests; check "one red leg in the earlier run: that job runs, the green one is carried" $?
python3 -I - "$tmp/jobs.json" "$tmp/skipped.json" <<'P'
import json,sys
d=json.load(open(sys.argv[1])); d["jobs"][2]["conclusion"]="skipped"; json.dump(d,open(sys.argv[2],"w"))
P
run "$tmp/skipped.json" http2/src/A.kt
! carried apple/jvm-tests; check "a job skipped in the earlier run is not green: it runs" $?
echo '{"jobs":[]}' >"$tmp/none.json"
run "$tmp/none.json" http2/src/A.kt
[ -z "$OUT" ]; check "a job the earlier run never had runs" $?
echo 'not json' >"$tmp/bad.json"
run "$tmp/bad.json" http2/src/A.kt
[ -z "$OUT" ]; check "an unreadable earlier run carries nothing" $?
: >"$tmp/emptygraph"
OUT="$(python3 -I "$script" --base-sha HEAD --head-sha HEAD --jobs "$tmp/jobs.json" --table "$tmp/table.json" --graph "$tmp/emptygraph" --files "$tmp/files" 2>"$tmp/err")"; ERR="$(cat "$tmp/err")"
[ -z "$OUT" ]; check "an empty module graph carries nothing" $?

echo "passed=$pass failed=$fail"
[ "$fail" -eq 0 ]
