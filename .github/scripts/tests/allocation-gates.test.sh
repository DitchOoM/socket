#!/usr/bin/env bash
# An allocation gate that did not run is red and named. The list comes from Gradle in the run itself (scripts/allocation-gates.init.gradle),
# .github/scripts/allocation-gates.py compares it with the results, and the job that runs the gates has nothing in front of them that can fail.
set -u
here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../../.." && pwd)"
py="$root/.github/scripts/allocation-gates.py"
pass=0 fail=0
check() { if [ "$2" = 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; printf '%s\n' "${OUT:-}"; fail=$((fail + 1)); fi; }
tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
printf 'gate :a:jvmAllocationTest 2\ngate :b:jvmAllocationTest 0\ngate :q:coreAllocationTest 9\n' >"$tmp/declared"
echo ':q:coreAllocationTest | job:the q job | that job runs it on every backend' >"$tmp/else"
xml() { mkdir -p "$tmp/t/$1/build/test-results/$2"; echo "<testsuite tests=\"$3\" skipped=\"$4\"/>" >"$tmp/t/$1/build/test-results/$2/TEST-x.xml"; }
run() { OUT="$(python3 -I "$py" --declared "$tmp/declared" --elsewhere "$tmp/else" "$@" 2>&1)"; }
mkdir -p "$tmp/t"
run --xml "$tmp/t"; check "RED CASE: a gate without a result is red and named" "$([ $? = 1 ] && grep -q '❌ `:a:jvmAllocationTest`: no result' <<<"$OUT" && echo 0 || echo 1)"
xml a jvmAllocationTest 3 3; run --xml "$tmp/t"; check "RED CASE: skipped tests alone are no measurement" "$([ $? = 1 ] && grep -q 'only skipped tests (3)' <<<"$OUT" && echo 0 || echo 1)"
xml a jvmAllocationTest 3 1; run --xml "$tmp/t"; check "a gate that ran is enough; a module without gate classes and another job's gate are not asked of this job" "$([ $? = 0 ] && grep -q ': 1 ran' <<<"$OUT" && echo 0 || echo 1)"
mkdir -p "$tmp/s/junit-summary-1"; echo '{"schema":1,"tasks":[{"module":"a","task":"jvmAllocationTest","passed":0,"failed":1,"skipped":0}]}' >"$tmp/s/junit-summary-1/junit-summary.json"
run --scope run --summaries "$tmp/s"; check "RED CASE: the run asks for the other job's gate too, and names that job" "$([ $? = 1 ] && grep -q 'coreAllocationTest`: no result.*expected from the q job' <<<"$OUT" && ! grep -q '❌ `:a:' <<<"$OUT" && echo 0 || echo 1)"
mkdir -p "$tmp/s/junit-summary-2"; echo '{"schema":1,"tasks":[{"module":"q","task":"coreAllocationTest@de_DE","passed":4,"failed":0,"skipped":0}]}' >"$tmp/s/junit-summary-2/junit-summary.json"
run --scope run --summaries "$tmp/s"; check "with both the run is complete" $?
printf 'gate :c:jvmAllocationTest uncompiled\n' >>"$tmp/declared"; run --xml "$tmp/t"; check "RED CASE: classes that were not compiled cannot hide a gate" "$([ $? = 1 ] && grep -q ':c:jvmAllocationTest`: its test classes were not compiled' <<<"$OUT" && echo 0 || echo 1)"
echo ':gone:jvmAllocationTest | none | it was removed from the build' >>"$tmp/else"; run --xml "$tmp/t"; check "RED CASE: a reason for a task that does not exist is stale" "$(grep -q ':gone:jvmAllocationTest` is in the elsewhere list and the build has no such task' <<<"$OUT" && echo 0 || echo 1)"
echo ':b:jvmAllocationTest | none | no' >>"$tmp/else"; run --xml "$tmp/t"; check "RED CASE: a gate is not left out without a reason" "$(grep -q 'line 3 of the elsewhere list' <<<"$OUT" && echo 0 || echo 1)"
: >"$tmp/empty"; OUT="$(python3 -I "$py" --declared "$tmp/none" --elsewhere "$tmp/empty" --xml "$tmp/t" 2>&1)"; check "RED CASE: no list at all is red, not silence" "$([ $? = 1 ] && echo 0 || echo 1)"

rm -f "$tmp/s/junit-summary-1/junit-summary.json"; printf 'gate :a:jvmAllocationTest 2\n' >"$tmp/one"
OUT="$(python3 -I "$py" --declared "$tmp/one" --elsewhere "$tmp/empty" --scope run --summaries "$tmp/s" --absent ':a:.*|a quick run has no job for it' 2>&1)"; check "a gate whose job this run does not have is listed with the reason, not red" "$([ $? = 0 ] && grep -q ':a:jvmAllocationTest`: a quick run has no job for it' <<<"$OUT" && echo 0 || echo 1)"
echo '{"schema":1,"tasks":[{"module":"a","task":"jvmAllocationTest","passed":0,"failed":1,"skipped":0}]}' >"$tmp/s/junit-summary-1/junit-summary.json"

# Both hosts' lists, joined: the Mac declares native gates the Linux host does not know, and knows nothing of classes it did not compile.
printf 'gate :a:jvmAllocationTest 2\n' >"$tmp/linux"; printf 'gate :a:jvmAllocationTest uncompiled\ngate :a:macosArm64AllocationGateTest ?\n' >"$tmp/mac"
two() { OUT="$(python3 -I "$py" --declared "$tmp/linux" --declared "$tmp/mac" --elsewhere "$tmp/empty" --scope run --summaries "$1" 2>&1)"; }
two "$tmp/s"; check "RED CASE: the Mac's native gate without a result is named" "$([ $? = 1 ] && grep -q ':a:macosArm64AllocationGateTest`: no result' <<<"$OUT" && ! grep -q uncompiled <<<"$OUT" && ! grep -q 'not compiled' <<<"$OUT" && echo 0 || echo 1)"
mkdir -p "$tmp/s/junit-summary-3"; echo '{"schema":1,"tasks":[{"module":"a","task":"macosArm64AllocationGateTest","passed":4,"failed":0,"skipped":0}]}' >"$tmp/s/junit-summary-3/junit-summary.json"
two "$tmp/s"; check "with it both hosts are complete" $?
rm "$tmp/mac"; two "$tmp/s"; check "RED CASE: a host whose list is missing is red" "$([ $? = 1 ] && grep -q 'the list of gates mac is missing' <<<"$OUT" && echo 0 || echo 1)"

# The workflow: unqualified task names, nothing before the gates that could stop them, the verdict whatever happened, and the gates nowhere
# else behind a step that can fail.
OUT="$(python3 -I - "$root" <<'PY'
import re, sys
r = sys.argv[1]; t = open(r + "/.github/workflows/build-linux.yaml").read(); v = open(r + "/.github/workflows/review.yaml").read()
code = lambda s: "\n".join(l for l in s.split("\n") if not l.lstrip().startswith("#"))
job = lambda t, n: code(re.search(r"\n  %s:\n(.*?)(?=\n  [a-z0-9-]+:\n|\Z)" % re.escape(n), t, re.S)[1])
g = job(t, "allocation-gates"); bad = []
steps = re.split(r"\n(?=      - )", g)
at = next((i for i, s in enumerate(steps) if "name: Run every allocation gate" in s), None)
if at is None: bad.append("no step runs the gates")
else:
    for n in ("jvmAllocationTest", "jvmAllocationC1Test", "jvmAllocationNarrowCacheTest", "http3AllocationTest", "http3AllocationC1Test"):
        if not re.search(r"(?<![\w:-])%s(?!\w)" % n, steps[at]): bad.append(f"{n} is not run in every module")
    if "--max-workers=1" not in steps[at] or "--continue" not in steps[at]: bad.append("the gates must run one at a time and not stop at the first red one")
    comp = [s for s in steps[:at] if "jvmTestClasses" in s]
    if not comp or "continue-on-error: true" not in comp[0]: bad.append("a module that does not compile would keep every gate from running")
    if any("allocation.gates.out" in s and "continue-on-error: true" not in s for s in steps[:at]): bad.append("a listing that fails would keep the gates from running")
    if any(re.search(r"\w+Test\b(?!Classes)", s) for s in steps[:at] if "gradle-retry" in s): bad.append("a test runs in front of the gates")
check = [s for s in steps if "allocation-gates.py" in s]
if not check or "if: ${{ !cancelled() }}" not in check[0] or "PIPESTATUS" not in check[0]: bad.append("the job does not compare its results with the list whatever happened")
if re.search(r"inputs\.mode|continue-on-error: true\n    ", re.split(r"\n    steps:", g)[0]): bad.append("the job depends on the mode or is soft")
for n in ("checks-tests", "linux-native-tests"):
    if re.search(r"(?<!-x )(?<!-x :)\S*jvmAllocation\w*Test", re.sub(r"--tasks \S+", "", job(t, n)).replace("-x :tcp:jvmAllocationTest -x :tcp-natives:jvmAllocationTest -x :io:jvmAllocationTest", "")): bad.append(f"{n} still runs a gate by name")
s = job(v, "run-summary")
if "declared-linux.txt" not in s or "declared-macos.txt" not in s: bad.append("the run summary does not join both hosts' lists")
m = code(open(r + "/.github/workflows/build-apple.yaml").read())
if "allocation-gates-declared-macos" not in m or "allocation.gates.out=/tmp/allocation-gates/declared-macos.txt" not in m: bad.append("no Mac job lists its gates")
for jn in ("measure-macos-arm64", "gates-macos-arm64"):
    if "test-summary" not in job(m, jn): bad.append(f"{jn}: the Mac's native gates leave no summary")
    mm = re.split(r"\n(?=      - )", job(m, jn))
    if "continue-on-error" in mm[0] or any("macosArm64AllocationGateTest" in s and "continue-on-error" in s for s in mm): bad.append(f"{jn}: a Mac gate that fails turns nothing red")
    if "Allocation gates on the optimized macosArm64 test binary" not in job(m, jn) or "if: ${{ !cancelled() && steps.natives.outcome == 'success' }}" not in job(m, jn): bad.append(f"{jn}: the gate after the wait is skipped when a step before it is red")
tasks = " ".join(re.findall(r":[a-z0-9-]+:macosArm64AllocationGateTest", job(m, "measure-macos-arm64") + job(m, "gates-macos-arm64")))
if sorted(set(tasks.split())) != [":http3:macosArm64AllocationGateTest", ":quic-quiche:macosArm64AllocationGateTest", ":tcp:macosArm64AllocationGateTest"] or len(tasks.split()) != 3: bad.append("the Mac's three gates are not each run once, in the two jobs")
# A check of its own does not stand behind another one that can fail: these were skipped without a word when the step before them was red.
for f, n in (("build-apple.yaml", "Allocation gates on the optimized macosArm64 test binary"), ("build-apple.yaml", "Run root JVM TCP tests (owned loops)"),
             ("build-linux.yaml", "Run ARM64 tests (udp)"), ("build-linux.yaml", "Run ARM64 tests (quic)"), ("review.yaml", "Every AAR asks apps for the same compileSdk"),
             ("review.yaml", "Assemble the minSdk 28 consumer app"), ("review.yaml", "Compare with earlier runs"), ("validate-artifacts.yaml", "Validate artifacts")):
    st = re.search(r"\n      - name: %s\n(.*?)(?=\n      - |\Z)" % re.escape(n), open(r + "/.github/workflows/" + f).read(), re.S)
    if not st or not re.search(r"^        if: .*!cancelled\(\)", st[1], re.M): bad.append(f"{f}: '{n}' is skipped when the step before it is red")
if "--scope run" not in s or "allocation-gates-declared" not in s: bad.append("the run summary does not check the gates of the whole run")
if "test-summary" not in job(t, "linux-native-tests"): bad.append("the Linux native tests leave no summary")
print("; ".join(bad) or "ok")
PY
)"; check "the workflow keeps the gates free of what can fail" "$([ "$OUT" = ok ] && echo 0 || echo 1)"
echo "passed=$pass failed=$fail"; [ "$fail" -eq 0 ]
