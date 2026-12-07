#!/usr/bin/env bash
#
# Tests for junit-summary.py: counts come from the <testcase> elements of every Gradle (build/test-results)
# and AGP (build/outputs/androidTest-results) XML; a failure is one block with a copy-pasteable id, a rerun
# command and a capped message; a retry-passed test is flaky; skip reasons are counted; a passing tree is
# one verdict line; a failed job with no failed test and a tree with no XML are never read as a pass; the
# failure list is capped with the remainder counted; the JSON record matches its documented schema.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
script="$here/../junit-summary.py"
src="$here/fixtures/junit-summary"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
pass=0
fail=0

# The tree is built here: a checked-in build/ directory would be gitignored.
fx="$tmp/all"
place() { mkdir -p "$(dirname "$2")" && cp "$src/$1" "$2"; }
place jvm-fail.xml "$fx/mod-a/build/test-results/jvmTest/TEST-EchoTests.xml"
place js-pass.xml "$fx/mod-a/build/test-results/jsNodeTest/TEST-js.xml"
place flaky-pass.xml "$fx/mod-a/build/test-results/jvmTest/TEST-RetryTests.xml"
place android-skip.xml "$fx/mod-b/build/outputs/androidTest-results/connected/debug/TEST-emulator.xml"
place broken.xml "$fx/mod-b/build/outputs/androidTest-results/connected/debug/TEST-broken.xml"
place js-pass.xml "$tmp/green/m/build/test-results/jvmTest/TEST-js.xml"
mkdir -p "$tmp/empty"
mkdir -p "$fx/mod-a/build/core-flight/EchoTests" "$fx/mod-a/build/jvm-logs" "$fx/core-flight/EchoTests" "$fx/logs/core-flight"
: >"$fx/mod-a/build/core-flight/EchoTests-echoesLarge.trace"
: >"$fx/mod-a/build/jvm-logs/hs_err_pid123.log"
: >"$fx/mod-a/build/core-flight/EchoTests/timesOut.client-0.trace"
: >"$fx/mod-a/build/core-flight/EchoTests/timesOut.quic-loop-0.loop"
: >"$fx/mod-a/build/core-flight/EchoTests/timesOut.coroutines.txt"
: >"$fx/mod-a/build/core-flight/EchoTests/timesOut.jobs.txt"
: >"$fx/mod-a/build/core-flight/EchoTests/timesOut.resumes.txt"
: >"$fx/core-flight/EchoTests/timesOut.server-1.trace"
: >"$fx/core-flight/EchoTests/timesOut.hprof.gz"
: >"$fx/core-flight/EchoTests/timesOut.suspended.txt"
# The module's manifest (with a line that does not parse), the one Android rebuilds from logcat, and the interop client's.
{
  echo '{"test":"EchoTests.timesOut","lane":"jvm:mod-a:jvmTest","files":["mod-a/build/core-flight/EchoTests/timesOut.coroutines.txt","mod-a/build/core-flight/EchoTests/timesOut.jobs.txt","mod-a/build/core-flight/EchoTests/timesOut.resumes.txt","mod-a/build/core-flight/EchoTests/timesOut.quic-loop-0.loop","mod-a/build/core-flight/EchoTests/timesOut.client-0.trace"]}'
  echo '{"test":"EchoTests.tru'
} >"$fx/mod-a/build/core-flight/manifest.jsonl"
echo '{"test":"EchoTests.timesOut","lane":"android:mod-b:connectedDebugAndroidTest","files":["core-flight/EchoTests/timesOut.hprof.gz","core-flight/EchoTests/timesOut.suspended.txt","core-flight/EchoTests/timesOut.server-1.trace"]}' >"$fx/core-flight/manifest.jsonl"
echo '{"test":"EchoTests.timesOut","lane":"interop:client","files":["logs/core-flight/timesOut.qlog"]}' >"$fx/logs/core-flight/manifest.jsonl"
printf '%s\n' '{"name":"test-reports-jvm","id":11}' '{"name":"core-flight-linux-x64","id":12}' '{"name":"core-flight-macos-arm64","id":14}' '{"name":"native-crash-linux","id":13}' >"$tmp/artifacts.jsonl"
run=https://github.com/o/r/actions/runs/9

expect() { # <name> <output> <line-that-must-appear>
  if grep -qF -- "$3" <<<"$2"; then
    pass=$((pass + 1))
  else
    fail=$((fail + 1))
    printf 'FAIL %s: missing line\n    %s\n  in output:\n%s\n' "$1" "$3" "$2"
  fi
}
refute() { # <name> <output> <text-that-must-not-appear>
  if grep -qF -- "$3" <<<"$2"; then
    fail=$((fail + 1))
    printf 'FAIL %s: unexpected\n    %s\n' "$1" "$3"
  else
    pass=$((pass + 1))
  fi
}

out="$(python3 "$script" --root "$fx" --title "Linux JVM" --lane Linux-X64 --artifact test-reports-jvm --json-out "$tmp/out/summary.json" --artifacts-file "$tmp/artifacts.jsonl" --run-url $run --job-url $run/job/5)"
expect "heading" "$out" "## ❌ Linux JVM — 2 failed"
expect "counts sentence" "$out" "✅ 5 passed, ❌ 2 failed, ⏭️ 2 skipped, ⚠️ 1 flaky in 5s across 3 Gradle task(s)."
expect "failure id is the qualified id" "$out" "<code>com.ditchoom.socket.EchoTests.echoesLarge</code> · mod-a · jvmTest"
expect "error is a failure too" "$out" "<code>com.ditchoom.socket.EchoTests.timesOut</code>"
expect "rerun command" "$out" './gradlew :mod-a:jvmTest --tests "com.ditchoom.socket.EchoTests.echoesLarge"'
expect "message in a text fence" "$out" "java.lang.AssertionError: expected:<5> but was:<4>"
expect "lane and artifact on the failure" "$out" 'Lane: Linux-X64 · Artifact: `test-reports-jvm`'
expect "flaky section" "$out" "- \`com.ditchoom.socket.RetryTests.sometimes\` · mod-a · jvmTest"
expect "skip reason counted" "$out" '| `host-lacks-ipv6`'
expect "android row" "$out" "connectedDebugAndroidTest"
expect "right-aligned numbers" "$out" "---: |"
expect "legend" "$out" "✅ passed · ❌ failed · ⏭️ skipped"
expect "unparseable file reported" "$out" "Could not parse"
expect "json block" "$out" "<summary>machine-readable</summary>"
expect "flight evidence linked to its artifact" "$out" '- 🔗 flight: [`core-flight-linux-x64`](https://github.com/o/r/actions/runs/9/artifacts/12) · `mod-a/build/core-flight/EchoTests-echoesLarge.trace`'
expect "a module manifest's loop file is flight evidence" "$out" '- 🔗 flight: [`core-flight-linux-x64`](https://github.com/o/r/actions/runs/9/artifacts/12) · `mod-a/build/core-flight/EchoTests/timesOut.quic-loop-0.loop`'
expect "a module manifest's coroutine dump is its own kind" "$out" '- 🔗 coroutines: [`core-flight-linux-x64`](https://github.com/o/r/actions/runs/9/artifacts/12) · `mod-a/build/core-flight/EchoTests/timesOut.coroutines.txt`'
expect "a module manifest's job tree is the coroutines kind" "$out" '- 🔗 coroutines: [`core-flight-linux-x64`](https://github.com/o/r/actions/runs/9/artifacts/12) · `mod-a/build/core-flight/EchoTests/timesOut.jobs.txt`'
expect "a module manifest's resume trail is the coroutines kind" "$out" '- 🔗 coroutines: [`core-flight-linux-x64`](https://github.com/o/r/actions/runs/9/artifacts/12) · `mod-a/build/core-flight/EchoTests/timesOut.resumes.txt`'
expect "an Android heap dump is the heap kind" "$out" '- 🔗 heap: '
expect "the heap dump's file" "$out" '`core-flight/EchoTests/timesOut.hprof.gz`'
expect "the suspended coroutines read from a heap dump are the coroutines kind" "$out" '- 🔗 coroutines: [`core-flight-linux-x64`](https://github.com/o/r/actions/runs/9/artifacts/12) · `core-flight/EchoTests/timesOut.suspended.txt`'
expect "a module manifest's trace is flight evidence" "$out" '- 🔗 flight: [`core-flight-linux-x64`](https://github.com/o/r/actions/runs/9/artifacts/12) · `mod-a/build/core-flight/EchoTests/timesOut.client-0.trace`'
expect "the Android manifest is read" "$out" '`core-flight/EchoTests/timesOut.server-1.trace`'
expect "the interop client's manifest is read" "$out" '- 🔗 qlog: '
expect "the interop client's file" "$out" '`logs/core-flight/timesOut.qlog`'
refute "a manifest is not evidence itself" "$out" 'manifest.jsonl`'
expect "job-level evidence section" "$out" "### Evidence (1)"
expect "crash log linked" "$out" '- 🔗 crash: [`native-crash-linux`](https://github.com/o/r/actions/runs/9/artifacts/13) · `mod-a/build/jvm-logs/hs_err_pid123.log`'
expect "job log link" "$out" "[Job log](https://github.com/o/r/actions/runs/9/job/5)"
expect "artifact link" "$out" '[`test-reports-jvm`](https://github.com/o/r/actions/runs/9/artifacts/11)'
refute "another test in the class does not get the trace" "$(sed -n '/timesOut<\/code>/,/<\/details>/p' <<<"$out")" "EchoTests-echoesLarge.trace"
refute "a pass is not a failure entry" "$out" "echoesOneByte"
first_section="$(grep -n '^### ' <<<"$out" | head -1)"
expect "failures come first" "$first_section" "Failures (2)"
if python3 - "$tmp/out/summary.json" <<'PY'; then
import json, sys
d = json.load(open(sys.argv[1]))
assert d["schema"] == 1 and d["verdict"] == "failed" and d["lane"] == "Linux-X64"
assert d["totals"] == {"passed": 5, "failed": 2, "skipped": 2, "flaky": 1, "seconds": 5.1}, d["totals"]
f = d["failures"][0]
assert f["id"] == "com.ditchoom.socket.EchoTests.echoesLarge" and f["task"] == "jvmTest" and f["artifact"] == "test-reports-jvm"
assert set(f) == {"id", "module", "task", "lane", "message_head", "artifact", "rerun", "evidence", "cause", "cause_detail", "heavy"}
assert f["cause"] == "unnamed" and f["heavy"] is False, f
assert d["failures_omitted"] == 0
e = f["evidence"][0]
assert e == {"kind": "flight", "artifact": "core-flight-linux-x64", "artifact_url": "https://github.com/o/r/actions/runs/9/artifacts/12", "path": "mod-a/build/core-flight/EchoTests-echoesLarge.trace"}, e
assert d["evidence"][0]["kind"] == "crash" and d["job_url"].endswith("/job/5")
PY
  pass=$((pass + 1))
else
  fail=$((fail + 1)); echo "FAIL json record"
fi

# A rerun carries the job's Gradle arguments and the failure's own [REPRO] ones (env first); a typed end with its code
# or a crash report names the cause, anything else puts the test on the lane's escalation file, which counts its
# greens and clears it after --clear-after of them.
esc="$tmp/esc"
mkdir -p "$esc/m/build/test-results/jvmTest"
cat >"$esc/m/build/test-results/jvmTest/TEST-Canary.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<testsuite name="p.Canary" tests="3" failures="2" errors="0" time="1">
  <testcase name="ended" classname="p.Canary" time="0.1"><failure message="m">java.lang.AssertionError: canary
connections ended (1):
  client-0: peer: application 0x1ab, no reason
[REPRO] -Dquic.seed=71
[REPRO] CORE_FLIGHT_STALL=5</failure></testcase>
  <testcase name="silent" classname="p.Canary" time="0.1"><failure message="m">java.lang.AssertionError: nothing to go on
connections ended (2):
  client-0: local: NoError (0x0)
  server-1: peer: transport NoError (0x0), no frame named, no reason</failure></testcase>
  <testcase name="healed" classname="p.Canary" time="0.1"/>
</testsuite>
XML
echo '{"schema": 1, "clear_after": 2, "tests": {"p.Canary.healed": {"task": ":m:jvmTest", "why": "w", "first_run": "r", "greens": 1}, "p.Canary.ended": {"task": ":m:jvmTest", "why": "w", "first_run": "r", "greens": 1}}}' >"$tmp/esc-in.json"
out="$(python3 "$script" --root "$esc" --title T --status failure --gradle-args='-PquicheJvmBackend=jni' --escalation-in "$tmp/esc-in.json" --escalation-out "$tmp/esc-out.json" --clear-after 2 --run-url $run)"
expect "rerun with job args and its own REPRO args" "$out" 'CORE_FLIGHT_STALL=5 ./gradlew :m:jvmTest --tests "p.Canary.ended" -PquicheJvmBackend=jni -Dquic.seed=71'
expect "a typed end names the cause" "$out" "Cause: named, a typed end: peer: application 0x1ab"
expect "an assertion alone does not" "$out" "⚠️ Cause: not named"
expect "an escalated test says it ran heavy" "$out" "ran with the heavy capture."
expect "escalation section" "$out" "### 🔬 Capture escalation (2 test(s) on the next run)"
expect "the unnamed red is added" "$out" '- added (no cause named): `p.Canary.silent`'
expect "a green clears at clear-after" "$out" '- cleared after 2 green runs: `p.Canary.healed`'
if python3 - "$tmp/esc-out.json" <<'PY'; then
import json, sys
d = json.load(open(sys.argv[1]))
assert d["schema"] == 1 and d["clear_after"] == 2, d
t = d["tests"]
assert set(t) == {"p.Canary.ended", "p.Canary.silent"}, t
assert t["p.Canary.ended"]["greens"] == 0, "a red resets an escalated test's greens"
assert t["p.Canary.silent"] == {"task": ":m:jvmTest", "why": "no typed connection end with a code and no crash report in the failure", "first_run": "https://github.com/o/r/actions/runs/9", "greens": 0}, t
PY
  pass=$((pass + 1))
else
  fail=$((fail + 1)); echo "FAIL escalation file"
fi
expect "heavy ids for the Gradle environment" "$(python3 "$script" --heavy-ids "$tmp/esc-out.json")" "p.Canary.ended,p.Canary.silent"
expect "a missing escalation file is empty" "$(python3 "$script" --heavy-ids "$tmp/none.json"; echo "[end]")" "[end]"

out="$(python3 "$script" --root "$tmp/green" --title T --status success)"
expect "green verdict" "$out" "## ✅ T — all passed"
refute "green has no failure section" "$out" "Failures"
refute "green has no skips section" "$out" "Skips"

out="$(python3 "$script" --root "$tmp/green" --title T --status failure)"
expect "failed job without failed tests" "$out" "## ❌ T — failed outside the tests"

out="$(python3 "$script" --root "$tmp/empty" --title T --status success)"
expect "empty tree is a warning" "$out" "## ⚠️ T — no test results"
out="$(python3 "$script" --root "$tmp/empty" --title T --status failure)"
expect "empty tree on a failed job" "$out" "## ❌ T — failed, no test results"

# Windows runners give Python a cp1252 stdout, which cannot encode the verdict's emoji. The summary is UTF-8
# whatever the console's code page.
# A lane that uploads its own flight files is never pointed at another platform's flight artifact (Windows run 47740678716).
out="$(python3 "$script" --root "$fx" --title "Windows JVM" --lane Windows-X64 --artifact windows-jvm-test-results --artifacts-file "$tmp/artifacts.jsonl" --run-url $run)"
expect "another platform's flight artifact is not this lane's" "$out" '- 🔗 flight: [`windows-jvm-test-results`](https://github.com/o/r/actions/runs/9#artifacts) · `mod-a/build/core-flight/EchoTests-echoesLarge.trace`'
refute "no Linux flight artifact on a Windows lane" "$out" 'core-flight-linux-x64'

out="$(PYTHONIOENCODING=cp1252 python3 "$script" --root "$tmp/green" --title T --status success)"
expect "UTF-8 on a cp1252 console" "$out" "## ✅ T — all passed"

out="$(python3 "$script" --root "$fx" --max-failures 1)"
expect "cap says how many were cut" "$out" "1 more failure(s) are not listed (cap 1"

out="$(printf '\x1b[31mred\x1b[0m' | python3 -c "
import sys; sys.path.insert(0, '$here/..')
import importlib.util
s = importlib.util.spec_from_file_location('j', '$here/../junit-summary.py'); m = importlib.util.module_from_spec(s); s.loader.exec_module(m)
print(m.clip(sys.stdin.read()))")"
expect "ANSI stripped" "$out" "red"
refute "ANSI stripped (escape)" "$out" $'\x1b'

if [ "$fail" -ne 0 ]; then
  echo "$fail failed, $pass passed"
  exit 1
fi
echo "ok: $pass checks"
