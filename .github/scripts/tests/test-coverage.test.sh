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

printf '%s\n' ':http-testkit:linuxX64Test  # RED: 3 of 32 fail' >"$tmp/red"
printf '%s\n' 'task :http-testkit linuxX64Test' >"$tmp/redtask"; mkdir "$tmp/nowf"
runit "${L[@]}" --listing "$tmp/redtask" --workflows "$tmp/nowf" --elsewhere "$tmp/red"
check "a RED entry that names nobody fails" "$([ "$RC" -ne 0 ] && printf '%s' "$OUT" | grep -q ':http-testkit:linuxX64Test is RED and nobody has it' && echo 0 || echo 1)"
printf '%s\n' ':http-testkit:linuxX64Test  # RED: 3 of 32 fail; owner: a11/some-branch' >"$tmp/red"
runit "${L[@]}" --listing "$tmp/redtask" --workflows "$tmp/nowf" --elsewhere "$tmp/red"
check "a RED entry with an owner is accepted" "$([ "$RC" -eq 0 ] && echo 0 || echo 1)"

: >"$tmp/empty"
runit "${L[@]}" --listing "$tmp/empty" --workflows "$wfdir" --elsewhere "$else"
check "a listing that was not produced on that host kind fails instead of passing" "$([ "$RC" -ne 0 ] && printf '%s' "$OUT" | grep -q 'declares none' && echo 0 || echo 1)"

# The two host kinds' real listings (fixtures: scripts/gate-graph.init.gradle on alien and on a Mac) against the real workflows and list.
runit --tasks linuxX64Test,jvmTest,jvmAllocationTest,jvmAllocationC1Test,jsNodeTest,wasmJsNodeTest,testDebugUnitTest,coreAllocationTest,timingSensitiveTest,jvmSimTest,jvmDiagTest,mainThreadSafetyTest,retainedMemoryTest,pendingTest,replayKeptRecording,testReleaseUnitTest,test,testC1 --every-name --listing "$here/fixtures/test-tasks-linux.txt" --workflows "$wfdir" --elsewhere "$else"
check "Linux host: every declared test task is run or listed with a reason" "$([ "$RC" -eq 0 ] && echo 0 || echo 1)"
runit --tasks macosArm64Test,iosSimulatorArm64Test,tvosSimulatorArm64Test,watchosSimulatorArm64Test,macosArm64AllocationGateTest,iosX64Test --listing "$here/fixtures/test-tasks-apple.txt" --workflows "$wfdir" --elsewhere "$else"
check "Mac: every declared test task is run or listed with a reason" "$([ "$RC" -eq 0 ] && echo 0 || echo 1)"
grep -v ':js-slice:jsNodeTest' "$else" >"$tmp/else4"
runit --tasks jsNodeTest --listing "$here/fixtures/test-tasks-linux.txt" --workflows "$wfdir" --elsewhere "$tmp/else4"
check "an entry removed from the list: a module nobody runs is named again" "$([ "$RC" -ne 0 ] && printf '%s' "$OUT" | grep -q ':js-slice:jsNodeTest exists but' && echo 0 || echo 1)"

# `test` and `testC1` (the tasks of the JVM-only modules) are checked too: a module whose test nobody runs is named, a bare word `test` in a
# command (`cargo test`) is no run, and a task name nobody answers for is refused.
TN=(--tasks test,testC1 --every-name)
printf '# nothing is run elsewhere\n' >"$tmp/noelse"
printf '%s\n' 'task :newjvm test' 'task :newjvm testC1' 'task :api-ksp test' >"$tmp/jvmonly"
mkdir "$tmp/wfx"; printf '%s\n' 'jobs:' '  a:' '    steps:' '      - run: cargo test && ./gradlew :api-ksp:test' >"$tmp/wfx/x.yaml"
runit "${TN[@]}" --listing "$tmp/jvmonly" --workflows "$tmp/wfx" --elsewhere "$tmp/noelse"
check "a module's test and testC1 that nobody runs are named; cargo test is no run" "$([ "$RC" -ne 0 ] && printf '%s' "$OUT" | grep -q ':newjvm:test exists but' && printf '%s' "$OUT" | grep -q ':newjvm:testC1 exists but' && ! printf '%s' "$OUT" | grep -q ':api-ksp:test exists' && echo 0 || echo 1)"
printf '%s\n' 'task :api-ksp test' 'task :api-ksp fooTest' >"$tmp/newname"
runit "${TN[@]}" --listing "$tmp/newname" --workflows "$tmp/wfx" --elsewhere "$tmp/noelse"
check "a test task name nobody answers for is refused" "$([ "$RC" -ne 0 ] && printf '%s' "$OUT" | grep -q 'named fooTest, which no check answers for' && echo 0 || echo 1)"
printf '%s\n' 'task :api-ksp test' >"$tmp/oldname"
runit "${TN[@]}" --listing "$tmp/oldname" --workflows "$tmp/wfx" --elsewhere "$tmp/noelse"
check "without a new name the same listing is clean" "$([ "$RC" -eq 0 ] && echo 0 || echo 1)"
mkdir "$tmp/wf3"; sed 's/ :api-ksp:test / /' "$wfdir/build-linux.yaml" >"$tmp/wf3/build-linux.yaml"
runit --tasks test,testC1 --listing "$here/fixtures/test-tasks-linux.txt" --workflows "$tmp/wf3" --elsewhere "$else"
check "the real list: :api-ksp:test dropped from the lane is named" "$([ "$RC" -ne 0 ] && printf '%s' "$OUT" | grep -q ':api-ksp:test exists but' && echo 0 || echo 1)"

# A step's printed text runs nothing: `echo "::error::a jvmTest task logged ..."` hid that six modules' jvmTest ran in no lane.
printf 'task :a jvmTest\n' >"$tmp/one"; mkdir -p "$tmp/said"
printf 'jobs:\n  a:\n    steps:\n      - run: |\n          echo "::error title=x::a jvmTest task logged \\"y\\" jvmTest"\n          for t in $S; do echo "${t%%jvmTest}cleanJvmTest"; done\n' >"$tmp/said/w.yaml"
runit --tasks jvmTest --listing "$tmp/one" --workflows "$tmp/said" --elsewhere "$tmp/empty"
check "RED CASE: a task named only in a printed text is not run" "$([ "$RC" -ne 0 ] && printf '%s' "$OUT" | grep -q ':a:jvmTest exists but no workflow runs it' && echo 0 || echo 1)"
printf '          echo "now"; ./gradlew jvmTest\n' >>"$tmp/said/w.yaml"
runit --tasks jvmTest --listing "$tmp/one" --workflows "$tmp/said" --elsewhere "$tmp/empty"
check "a real call on a line that also prints is seen" "$([ "$RC" -eq 0 ] && echo 0 || echo 1)"

runit --tasks linuxArm64Test --alias linkDebugTestLinuxArm64=linuxArm64Test --listing "$here/fixtures/linux-arm64-link-tasks.txt" --workflows "$wfdir" --elsewhere "$else"
check "linuxArm64: every module's arm64 test binary is run on the arm64 runner or listed with a reason" "$([ "$RC" -eq 0 ] && echo 0 || echo 1)"
sed 's/ :sans-io:linuxArm64Test//' "$wfdir/build-linux.yaml" >"$tmp/wf/build-linux.yaml"
runit --tasks linuxArm64Test --alias linkDebugTestLinuxArm64=linuxArm64Test --listing "$here/fixtures/linux-arm64-link-tasks.txt" --workflows "$tmp/wf" --elsewhere "$else"
check "a module dropped from the arm64 list is named" "$([ "$RC" -ne 0 ] && printf '%s' "$OUT" | grep -q ':sans-io:linuxArm64Test exists but' && echo 0 || echo 1)"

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

# finalizedBy: naming :quic-quiche:jvmTest runs its five finalizers unless one is excluded in that command.
cat >"$tmp/qg" <<'G'
task :quic-quiche jvmTest
task :quic-quiche jvmSimTest
task :quic-quiche jvmDiagTest
task :quic-quiche coreAllocationTest
G
cat >"$tmp/wf2/x.yaml" <<'Y'
      - run: ./gradlew :quic-quiche:jvmTest
Y
runit --tasks jvmTest,jvmSimTest,jvmDiagTest,coreAllocationTest --listing "$tmp/qg" --workflows "$tmp/wf2" --elsewhere "$tmp/none" --report
check "jvmTest of quic-quiche runs its finalizers (jvmSimTest, jvmDiagTest, coreAllocationTest)" "$(printf '%s' "$OUT" | grep -q ' 0 unrun' && echo 0 || echo 1)"
cat >"$tmp/wf2/x.yaml" <<'Y'
      - run: ./gradlew :quic-quiche:jvmTest -x :quic-quiche:jvmSimTest
Y
runit --tasks jvmTest,jvmSimTest,jvmDiagTest,coreAllocationTest --listing "$tmp/qg" --workflows "$tmp/wf2" --elsewhere "$tmp/none" --report
check "an -x of one finalizer leaves that one unrun" "$(printf '%s' "$OUT" | grep -qx ':quic-quiche:jvmSimTest' && ! printf '%s' "$OUT" | grep -q 'jvmDiagTest' && echo 0 || echo 1)"
# UNRUN debt must carry the date it was found.
printf '%s\n' ':quic-quiche:jvmSimTest  # UNRUN: green, no job runs it' >"$tmp/dated"
runit --tasks jvmSimTest --listing "$tmp/qg" --workflows "$tmp/wf2" --elsewhere "$tmp/dated"
check "an UNRUN entry without a date fails" "$([ "$RC" -ne 0 ] && printf '%s' "$OUT" | grep -q 'UNRUN without a date' && echo 0 || echo 1)"
printf '%s\n' ':quic-quiche:jvmSimTest  # UNRUN: green on 2026-12-22, no job runs it' >"$tmp/dated"
runit --tasks jvmSimTest --listing "$tmp/qg" --workflows "$tmp/wf2" --elsewhere "$tmp/dated"
check "an UNRUN entry with a date passes" "$([ "$RC" -eq 0 ] && echo 0 || echo 1)"

# A host that cannot declare a task lists what links it: linkDebugTestLinuxArm64 stands for linuxArm64Test on an x64 host.
printf '%s\n' ':a:linkDebugTestLinuxArm64 SKIPPED' ':b:linkDebugTestLinuxArm64 SKIPPED' >"$tmp/arm"
cat >"$tmp/wf2/x.yaml" <<'Y'
      - run: for t in :a:linuxArm64Test; do true; done
Y
runit --tasks linuxArm64Test --alias linkDebugTestLinuxArm64=linuxArm64Test --listing "$tmp/arm" --workflows "$tmp/wf2" --elsewhere "$tmp/none" --report
check "--alias: the arm64 test of a module nobody runs is named, the one in the list is run" "$(printf '%s' "$OUT" | grep -qx ':b:linuxArm64Test' && ! printf '%s' "$OUT" | grep -qx ':a:linuxArm64Test' && echo 0 || echo 1)"

# The fixtures above are a snapshot and go stale (bogoJvmTest was registered after them and reached CI as a red). A task registered as a Test in a
# Gradle script must be answered for by name: in the Linux job's --tasks, or as `*:name` in the elsewhere list. Read from the sources, no Gradle.
root="$(cd "$here/../../.." && pwd)"
names="$(cd "$root" && grep -rhoE 'register(<Test>)?\("[A-Za-z0-9]+"(, *Test::class)?' --include=*.kts --include=*.gradle . 2>/dev/null | grep Test | sed -E 's/.*\("([A-Za-z0-9]+)".*/\1/' | grep -vE '^(printJvmTestLaunch|startQuicTestServer|stopQuicTestServer|verifyGeneratedTestCerts|androidQuicIntegrationTest)$' | sort -u)"
answered="$(grep -E 'test-coverage\.py --tasks .*--every-name' "$wfdir/build-linux.yaml" | head -1 | sed -E 's/.*--tasks ([^ ]+).*/\1/' | tr ',' '\n'; grep -oE '^\*:[A-Za-z0-9]+' "$else" | cut -c3-)"
missing="$(comm -23 <(printf '%s\n' "$names") <(printf '%s\n' "$answered" | sort -u))"
check "every Test task a Gradle script registers is answered for by name (missing: $(echo $missing))" "$([ -z "$missing" ] && echo 0 || echo 1)"

echo "passed=$pass failed=$fail"
[ "$fail" -eq 0 ]
