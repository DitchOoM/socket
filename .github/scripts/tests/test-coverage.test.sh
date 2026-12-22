#!/usr/bin/env bash
# Tests for .github/scripts/test-coverage.py: every test task the build declares is run by a workflow or named in test-elsewhere.txt with a
# reason. The Linux fixture is `./gradlew linuxX64Test -m` on alien; CI repeats the listing live, which catches a module added after it.
set -uo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
py="$here/../test-coverage.py"
wfdir="${TEST_COVERAGE_WORKFLOWS:-$here/../../workflows}"
else="$here/../../test-elsewhere.txt"
known="$here/fixtures/linux-x64-test-tasks.txt"
tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
pass=0 fail=0
check() { if [ "$2" -eq 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; echo "$OUT"; fail=$((fail + 1)); fi; }
runit() { OUT="$(python3 -I "$py" "$@" 2>&1)"; RC=$?; }
L=(--tasks linuxX64Test)

runit "${L[@]}" --listing "$known" --workflows "$wfdir" --elsewhere "$else"
check "the real workflows run or list every known linuxX64Test task" "$([ "$RC" -eq 0 ] && echo 0 || echo 1)"

cat "$known" >"$tmp/known"; printf '%s\n' ':newmodule:linuxX64Test SKIPPED' >>"$tmp/known"
runit "${L[@]}" --listing "$tmp/known" --workflows "$wfdir" --elsewhere "$else"
check "a new module nobody runs fails and is named" "$([ "$RC" -ne 0 ] && printf '%s' "$OUT" | grep -q ':newmodule:linuxX64Test exists but no workflow runs it' && echo 0 || echo 1)"

mkdir "$tmp/wf"; sed 's/ :address:linuxX64Test//' "$wfdir/build-linux.yaml" >"$tmp/wf/build-linux.yaml"
runit "${L[@]}" --listing "$known" --workflows "$tmp/wf" --elsewhere "$else"
check "a module dropped from the job fails and is named" "$([ "$RC" -ne 0 ] && printf '%s' "$OUT" | grep -q ':address:linuxX64Test exists but' && echo 0 || echo 1)"

printf '%s\n' ':gone:linuxX64Test  # was a module' | cat - "$else" >"$tmp/else"
runit "${L[@]}" --listing "$known" --workflows "$wfdir" --elsewhere "$tmp/else"
check "an elsewhere entry the build no longer has fails" "$([ "$RC" -ne 0 ] && printf '%s' "$OUT" | grep -q ':gone:linuxX64Test is listed' && echo 0 || echo 1)"

printf '%s\n' ':tcp:linuxX64Test  # also elsewhere' | cat - "$else" >"$tmp/else2"
runit "${L[@]}" --listing "$known" --workflows "$wfdir" --elsewhere "$tmp/else2"
check "an entry that a workflow also runs fails" "$([ "$RC" -ne 0 ] && printf '%s' "$OUT" | grep -q 'both run by a workflow' && echo 0 || echo 1)"

sed 's/  # .*//' "$else" >"$tmp/else3"
runit "${L[@]}" --listing "$known" --workflows "$wfdir" --elsewhere "$tmp/else3"
check "an entry without a reason fails" "$([ "$RC" -ne 0 ] && printf '%s' "$OUT" | grep -q 'without a reason' && echo 0 || echo 1)"

: >"$tmp/empty"
runit "${L[@]}" --listing "$tmp/empty" --workflows "$wfdir" --elsewhere "$else"
check "a listing that was not produced on that host kind fails instead of passing" "$([ "$RC" -ne 0 ] && printf '%s' "$OUT" | grep -q 'declares none' && echo 0 || echo 1)"

# The two host kinds' real listings (fixtures: scripts/gate-graph.init.gradle on alien and on a Mac) against the real workflows and list.
runit --tasks linuxX64Test,jvmTest,jvmAllocationTest,jvmAllocationC1Test,jsNodeTest,wasmJsNodeTest,testDebugUnitTest --listing "$here/fixtures/test-tasks-linux.txt" --workflows "$wfdir" --elsewhere "$else"
check "Linux host: every declared test task is run or listed with a reason" "$([ "$RC" -eq 0 ] && echo 0 || echo 1)"
runit --tasks macosArm64Test,iosSimulatorArm64Test,tvosSimulatorArm64Test,watchosSimulatorArm64Test --listing "$here/fixtures/test-tasks-apple.txt" --workflows "$wfdir" --elsewhere "$else"
check "Mac: every declared test task is run or listed with a reason" "$([ "$RC" -eq 0 ] && echo 0 || echo 1)"
grep -v ':file:wasmJsNodeTest' "$else" >"$tmp/else4"
runit --tasks wasmJsNodeTest --listing "$here/fixtures/test-tasks-linux.txt" --workflows "$wfdir" --elsewhere "$tmp/else4"
check "an entry removed from the list: a module nobody runs is named again" "$([ "$RC" -ne 0 ] && printf '%s' "$OUT" | grep -q ':file:wasmJsNodeTest exists but' && echo 0 || echo 1)"

# Gradle semantics: bare = every module, -x removes within its own command only, jsTest runs jsNodeTest, comments and names do not run.
cat >"$tmp/graph" <<'G'
task :a jvmTest
task :b jvmTest
task :c jvmTest
task :a jsNodeTest
task :b jsNodeTest
task : jvmTest
G
mkdir "$tmp/wf2"
cat >"$tmp/wf2/x.yaml" <<'Y'
jobs:
  j:
    steps:
      - name: Run jvmTest everywhere
        run: |
          # gradle jvmTest :c:jvmTest in a comment is nothing
          ./gradlew jvmTest -x :c:jvmTest \
            --continue
          ./gradlew :c:jsTest :a:jsTest
          ./gradlew :b:jsNodeTest
Y
: >"$tmp/none"
runit --tasks jvmTest,jsNodeTest --listing "$tmp/graph" --workflows "$tmp/wf2" --elsewhere "$tmp/none" --report
check "bare = every module; -x excludes only :c; the root runs with bare; jsTest runs jsNodeTest" "$(printf '%s' "$OUT" | grep -qx ':c:jvmTest' && ! printf '%s' "$OUT" | grep -q ':a:jvmTest\|:b:jvmTest\|:b:jsNodeTest\|:a:jsNodeTest\|^:jvmTest$' && echo 0 || echo 1)"
cat >"$tmp/wf2/x.yaml" <<'Y'
      - name: jvmTest in a name only
        run: ./gradlew :a:jvmTest -x :a:jvmTest :b:jvmTest
      - run: ./gradlew jvmTest -x :c:jvmTest
Y
runit --tasks jvmTest --listing "$tmp/graph" --workflows "$tmp/wf2" --elsewhere "$tmp/none" --report
check "an exclusion in one command does not remove a task another command runs" "$(! printf '%s' "$OUT" | grep -q ':a:jvmTest' && printf '%s' "$OUT" | grep -qx ':c:jvmTest' && echo 0 || echo 1)"
printf '%s\n' '*:jvmTest  # every jvm test of these modules runs by hand' >"$tmp/wild"
runit --tasks jvmTest --listing "$tmp/graph" --workflows "$tmp/wf2" --elsewhere "$tmp/wild"
check "a wildcard entry covers every module for that task" "$([ "$RC" -eq 0 ] && echo 0 || echo 1)"

echo "passed=$pass failed=$fail"
[ "$fail" -eq 0 ]
