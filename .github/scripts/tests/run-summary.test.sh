#!/usr/bin/env bash
#
# Tests for run-summary.py: every job's junit-summary.json becomes one row, every failure one entry with its lane, cause,
# artifact and rerun command; a job that failed without a summary is named from `needs`; no summaries is never a pass.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
script="$here/../run-summary.py"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
pass=0
fail=0
expect() { if grep -qF -- "$3" <<<"$2"; then pass=$((pass + 1)); else fail=$((fail + 1)); printf 'FAIL %s: missing\n    %s\nin:\n%s\n' "$1" "$3" "$2"; fi; }

mkdir -p "$tmp/a/junit-summary-win" "$tmp/a/junit-summary-mac"
cat >"$tmp/a/junit-summary-win/junit-summary.json" <<'JSON'
{"schema": 1, "job": "Windows JVM Tests", "lane": "Windows-X64", "verdict": "failed",
 "totals": {"passed": 10, "failed": 1, "skipped": 2, "flaky": 0, "seconds": 3.0},
 "failures": [{"id": "p.Canary.silent", "module": "m", "task": "jvmTest", "lane": "Windows-X64", "artifact": "windows-jvm-test-results",
   "message_head": "java.lang.AssertionError: nothing to go on", "rerun": "./gradlew :m:jvmTest --tests \"p.Canary.silent\" -PquicheJvmBackend=jni",
   "evidence": [], "cause": "unnamed", "cause_detail": "x", "heavy": false}],
 "failures_omitted": 0, "evidence": [], "job_url": "https://x/job/1", "run_url": "https://x"}
JSON
echo '{"schema": 1, "job": "JVM quiche (FFM)", "verdict": "passed", "totals": {"passed": 5, "failed": 0, "skipped": 0, "flaky": 0}, "failures": [], "failures_omitted": 0}' >"$tmp/a/junit-summary-mac/junit-summary.json"
out="$(python3 "$script" --dir "$tmp/a" --needs '{"build-windows": {"result": "failure"}, "version": {"result": "success"}}' --run-url https://x)"
expect "red heading" "$out" "# ❌ Run summary — 1 failed test(s) across 2 test job(s)"
expect "totals" "$out" "✅ 15 passed, ❌ 1 failed, ⏭️ 2 skipped."
expect "failure line" "$out" '- `p.Canary.silent` · Windows JVM Tests · artifact `windows-jvm-test-results` · ⚠️ no cause named: heavy capture next run'
expect "rerun" "$out" './gradlew :m:jvmTest --tests "p.Canary.silent" -PquicheJvmBackend=jni'
expect "message head" "$out" "> java.lang.AssertionError: nothing to go on"
expect "failed job from needs" "$out" '- `build-windows`: failure'
expect "job row" "$out" "| [Windows JVM Tests](https://x/job/1) | ❌ failed | 10 | 1 | 2 |"
expect "passed row" "$out" "| JVM quiche (FFM) | ✅ passed | 5 | 0 | 0 |"
expect "artifacts link" "$out" "[All artifacts](https://x#artifacts)"
# A job with continue-on-error reads "success" in `needs` even when it failed; the API's conclusion names it, and only when it left no summary.
cat >"$tmp/jobs.json" <<'JSON'
[{"name": "Windows JVM Tests (JDK 21)", "conclusion": "failure"}, {"name": "Windows JVM Tests", "conclusion": "failure"},
 {"name": "JVM quiche (FFM)", "conclusion": "success"}, {"name": "Windows JVM Tests (JFR ring)", "conclusion": "timed_out"}]
JSON
out="$(python3 "$script" --dir "$tmp/a" --needs '{"build-windows": {"result": "success"}}' --jobs "$tmp/jobs.json")"
expect "a hidden dead job is named" "$out" "## Jobs that failed without a test summary"
expect "dead job by name" "$out" "- Windows JVM Tests (JDK 21)"
expect "timed out job by name" "$out" "- Windows JVM Tests (JFR ring)"
if grep -qx -- "- Windows JVM Tests" <<<"$out"; then fail=$((fail + 1)); echo "FAIL: a job with a summary is listed as dead"; else pass=$((pass + 1)); fi
expect "the run is red though needs says success" "$out" "# ❌ Run summary"
# A job cut by a limit or a watchdog is red with that reason, whatever GitHub calls it; one that somebody cancelled is not.
cat >"$tmp/jobs.json" <<'JSON'
[{"name": "Big job", "conclusion": "cancelled", "notes": [" The job running on runner x has exceeded the maximum execution time of 75 minutes."]},
 {"name": "Step job", "conclusion": "failure", "notes": [" The action 'Run quic JVM tests (FFM)' has timed out after 36 minutes."]},
 {"name": "Hung job", "conclusion": "failure", "notes": ["Test task hung HANG: :a:jsNodeTest was quiet for 420 s; ended its own test process(es) 7 so the other tasks go on."]},
 {"name": "Windows JVM Tests", "conclusion": "failure", "notes": ["Stopped by our hang watchdog test-hang-evidence.sh stopped the test worker(s) 97651: 1680 s had passed since the step began, whether its tests were getting on or not."]},
 {"name": "Only looked", "conclusion": "failure", "notes": ["Hang watchdog a test process was still running at the budget and no test started or finished for 808 s (last event: SUCCESS a.A.b)", " Process completed with exit code 1."]},
 {"name": "Stopped by hand", "conclusion": "cancelled", "notes": [" The operation was canceled."]},
 {"name": "Plain red", "conclusion": "failure", "notes": [" Process completed with exit code 1."]}]
JSON
out="$(python3 "$script" --dir "$tmp/a" --jobs "$tmp/jobs.json")"; rc=$?
[ "$rc" = 1 ] && pass=$((pass + 1)) || { fail=$((fail + 1)); echo "FAIL: a job ended by its limit must turn the summary red (exit $rc)"; }
expect "four were ended" "$out" "## ❌ Ended by a time limit or a watchdog (4)"
expect "what test-hang-evidence.sh stopped is named (run 51134408944, exit 143 in Gradle's words)" "$out" "- Windows JVM Tests: Stopped by our hang watchdog test-hang-evidence.sh stopped the test worker(s) 97651"
expect "and its failed test is still listed: one does not hide the other" "$out" '- `p.Canary.silent` · Windows JVM Tests'
expect "a job limit" "$out" "- Big job: The job running on runner x has exceeded the maximum execution time of 75 minutes."
expect "a step limit" "$out" "- Step job: The action 'Run quic JVM tests (FFM)' has timed out after 36 minutes."
expect "a watchdog" "$out" "- Hung job: Test task hung HANG"
if grep -q -- "- Stopped by hand: \|- Plain red: \|- Only looked: " <<<"$out"; then fail=$((fail + 1)); echo "FAIL: a cancelled or plainly red job is not one that a limit ended"; else pass=$((pass + 1)); fi
echo '[{"name": "Stopped by hand", "conclusion": "cancelled", "notes": []}]' >"$tmp/jobs.json"
python3 "$script" --dir "$tmp/a" --jobs "$tmp/jobs.json" >/dev/null; [ $? = 0 ] && pass=$((pass + 1)) || { fail=$((fail + 1)); echo "FAIL: exit 1 without a limit"; }
# Only a job with continue-on-error is red: GitHub shows a success, so the first line names what is not (run 51166914391).
echo '[{"name": "Windows JVM Tests", "conclusion": "failure", "notes": [" Process completed with exit code 1."]}]' >"$tmp/jobs.json"
win=(--not-blocking "Windows=Windows JVM Tests")
out="$(python3 "$script" --dir "$tmp/a" --needs '{"build-windows": {"result": "success"}}' --jobs "$tmp/jobs.json" "${win[@]}" 2>"$tmp/err")"; rc=$?
[ "$rc" = 0 ] && pass=$((pass + 1)) || { fail=$((fail + 1)); echo "FAIL: a not-blocking job must not turn the summary red (exit $rc)"; }
expect "first line: green, except" "$(head -1 <<<"$out")" "# ⚠️ Run summary — green, except Windows: \`p.Canary.silent\`"
expect "and on the run's page" "$(cat "$tmp/err")" "::warning title=Green, except::Windows: \`p.Canary.silent\`"
expect "its details stay" "$out" "## ❌ Failed tests (1)"
echo '[{"name": "Windows JVM Tests", "conclusion": "failure", "notes": []}, {"name": "Windows JVM Tests (quic)", "conclusion": "failure", "notes": []}]' >"$tmp/jobs.json"
out="$(python3 "$script" --dir "$tmp/a" --jobs "$tmp/jobs.json" "${win[@]}" 2>/dev/null)"
expect "a red leg without a summary is in the first line too" "$(head -1 <<<"$out")" "Windows JVM Tests (quic) (failed without a test summary)"
echo '[{"name": "Windows JVM Tests", "conclusion": "failure", "notes": []}, {"name": "Lint", "conclusion": "failure", "notes": []}]' >"$tmp/jobs.json"
out="$(python3 "$script" --dir "$tmp/a" --jobs "$tmp/jobs.json" "${win[@]}" 2>/dev/null)"
expect "never green when another job is red" "$(head -1 <<<"$out")" "# ❌ Run summary"
out="$(python3 "$script" --dir "$tmp/a" --needs '{"build-linux": {"result": "failure"}}' "${win[@]}" 2>/dev/null)"
expect "nor when needs has another red one" "$(head -1 <<<"$out")" "# ❌ Run summary"
mkdir -p "$tmp/g/m" && cp "$tmp/a/junit-summary-mac/junit-summary.json" "$tmp/g/m/"
out="$(python3 "$script" --dir "$tmp/g" "${win[@]}" 2>&1)"
expect "all green stays green" "$(head -1 <<<"$out")" "# ✅ Run summary"
# The rule and the job's continue-on-error go together: before the beta both are taken out, and the job blocks.
wf="$here/../../workflows/review.yaml"
job="$(awk '/^  build-windows:$/{f=1;next} f&&/^  [a-z][a-z0-9-]*:$/{f=0} f' "$wf")"
a=0; grep -q '^    continue-on-error: true' <<<"$job" && a=1
b=0; grep -q -- '--not-blocking "Windows=Windows JVM Tests"' "$wf" && b=1
[ "$a" = "$b" ] && pass=$((pass + 1)) || { fail=$((fail + 1)); echo "FAIL: build-windows continue-on-error ($a) and the summary's not-blocking rule ($b) must change together"; }
grep -qF "(matrix.shard.testResults != 'none' || failure()) }}" "$here/../../workflows/build-apple.yaml" && pass=$((pass + 1)) || { fail=$((fail + 1)); echo "FAIL: a shard without tests must not leave a no-results summary when it is green"; }
mkdir -p "$tmp/none"
out="$(python3 "$script" --dir "$tmp/none")"
expect "no summaries is not a pass" "$out" "nothing here proves tests ran"

if [ "$fail" -ne 0 ]; then echo "$fail failed, $pass passed"; exit 1; fi
echo "ok: $pass checks"
