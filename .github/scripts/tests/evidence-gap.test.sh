#!/usr/bin/env bash
#
# Tests for evidence-gap.py: a failed JVM test with a bundle (a file named after its method in build/core-flight/<Class>/, or a
# manifest line naming files) passes; a failed test with none is reported as an evidence gap with a GitHub annotation and exits 1;
# a failure of a Kotlin/JS or Kotlin/Native task is read too (the build's Gradle-side listener writes its bundle); a result file that does not parse is a gap,
# never a pass; a tree with no failure passes; a parameterised name and a [jvm] suffix find their bundle.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
script="$here/../evidence-gap.py"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
pass=0
fail=0
check() { if [ "$2" -eq 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; fail=$((fail + 1)); fi; }

xml() { # xml <classname> <name> <failure|error|none>
  local body=""
  case "$3" in failure) body='<failure message="boom">trace</failure>' ;; error) body='<error message="boom">trace</error>' ;; esac
  printf '<?xml version="1.0"?><testsuite name="%s" tests="1"><testcase classname="%s" name="%s">%s</testcase></testsuite>\n' "$1" "$1" "$2" "$body"
}
tree() { mkdir -p "$tmp/$1/build/test-results/$2"; xml "$3" "$4" "$5" >"$tmp/$1/build/test-results/$2/TEST-$3.xml"; }

# green: nothing failed
tree green/m jvmTest com.example.FineTests works none
python3 -I "$script" --root "$tmp/green" >"$tmp/out" 2>&1
check "a tree with no failure passes" $?

# a failed test with a bundle file named after its method
tree withfile/m jvmTest com.example.EchoTests echoes failure
mkdir -p "$tmp/withfile/m/build/core-flight/EchoTests"
: >"$tmp/withfile/m/build/core-flight/EchoTests/echoes.failure.txt"
python3 -I "$script" --root "$tmp/withfile" >"$tmp/out" 2>&1
check "a failed test with a bundle file passes" $?

# a failed test whose bundle is only a manifest line
tree withmanifest/m jvmTest com.example.EchoTests echoes error
mkdir -p "$tmp/withmanifest/m/build/core-flight"
echo '{"test":"EchoTests.echoes","lane":"x","files":["m/build/core-flight/EchoTests/echoes.layers.txt"]}' >"$tmp/withmanifest/m/build/core-flight/manifest.jsonl"
python3 -I "$script" --root "$tmp/withmanifest" >"$tmp/out" 2>&1
check "a failed test named by a manifest line with files passes" $?

# a manifest line with no files is no bundle
tree emptymanifest/m jvmTest com.example.EchoTests echoes failure
mkdir -p "$tmp/emptymanifest/m/build/core-flight"
echo '{"test":"EchoTests.echoes","lane":"x","files":[]}' >"$tmp/emptymanifest/m/build/core-flight/manifest.jsonl"
python3 -I "$script" --root "$tmp/emptymanifest" >"$tmp/out" 2>&1
[ $? -eq 1 ]; check "a manifest line naming no file is a gap" $?

# the gap: a failed test with no bundle
tree gap/m jvmTest com.example.WriteTimeoutContractTests bounded failure
python3 -I "$script" --root "$tmp/gap" >"$tmp/out" 2>&1
rc=$?
[ $rc -eq 1 ]; check "a failed test with no bundle exits 1" $?
grep -q '^::error title=Evidence gap::com.example.WriteTimeoutContractTests.bounded (m) failed with no evidence' "$tmp/out"
check "the gap is annotated with the test and its module" $?

# another test's bundle is not this test's
mkdir -p "$tmp/gap/m/build/core-flight/WriteTimeoutContractTests"
: >"$tmp/gap/m/build/core-flight/WriteTimeoutContractTests/other.failure.txt"
python3 -I "$script" --root "$tmp/gap" >"$tmp/out" 2>&1
[ $? -eq 1 ]; check "a bundle of a different method does not cover the failed one" $?

# a method whose name prefixes another's: bounded vs boundedTwice
: >"$tmp/gap/m/build/core-flight/WriteTimeoutContractTests/boundedTwice.failure.txt"
python3 -I "$script" --root "$tmp/gap" >"$tmp/out" 2>&1
[ $? -eq 1 ]; check "boundedTwice.* is not a bundle of bounded" $?

# names as Gradle writes them: a parameter list, a [jvm] suffix
tree names/m jvmTest com.example.EchoTests 'echoes[jvm]' failure
mkdir -p "$tmp/names/m/build/core-flight/EchoTests"
: >"$tmp/names/m/build/core-flight/EchoTests/echoes.threads.txt"
python3 -I "$script" --root "$tmp/names" >"$tmp/out" 2>&1
check "a [jvm] suffix finds the bundle of its method" $?

# a bundle written for an unnamed test is not this test's, and the gap says where it is
tree unnamed/m mainThreadSafetyTest com.example.MainLikeTests rounds failure
mkdir -p "$tmp/unnamed/m/build/core-flight/unnamed"
: >"$tmp/unnamed/m/build/core-flight/unnamed/test-0.failure.txt"
python3 -I "$script" --root "$tmp/unnamed" >"$tmp/out" 2>&1
[ $? -eq 1 ]; check "a bundle under unnamed/ does not cover the failed test" $?
grep -q 'core-flight/unnamed/ holds one' "$tmp/out"
check "the gap says the bundle is under unnamed/" $?

# a JS or Native failure is read: with no bundle it is a gap, with the Gradle-side bundle (<method>.<task>.failure.txt) it passes
tree js/m jsNodeTest com.example.JsTests broken failure
tree native/m macosArm64Test com.example.NativeTests broken failure
python3 -I "$script" --root "$tmp/js" >"$tmp/out" 2>&1
[ $? -eq 1 ]; check "a Kotlin/JS failure with no bundle is an evidence gap" $?
python3 -I "$script" --root "$tmp/native" >"$tmp/out" 2>&1
[ $? -eq 1 ]; check "a Kotlin/Native failure with no bundle is an evidence gap" $?
mkdir -p "$tmp/js/m/build/core-flight/JsTests" "$tmp/native/m/build/core-flight/NativeTests"
: >"$tmp/js/m/build/core-flight/JsTests/broken.jsNodeTest.failure.txt"
: >"$tmp/native/m/build/core-flight/NativeTests/broken.macosArm64Test.failure.txt"
python3 -I "$script" --root "$tmp/js" >"$tmp/out" 2>&1
check "a Kotlin/JS failure with the Gradle-side bundle passes" $?
python3 -I "$script" --root "$tmp/native" >"$tmp/out" 2>&1
check "a Kotlin/Native failure with the Gradle-side bundle passes" $?

# an allocation gate and Lincheck are JVM tasks
tree gate/m jvmAllocationTest com.example.AllocTests noAlloc failure
python3 -I "$script" --root "$tmp/gate" >"$tmp/out" 2>&1
[ $? -eq 1 ]; check "a failed allocation gate with no bundle is a gap" $?

# a result file that does not parse is a gap, never a pass
mkdir -p "$tmp/broken/m/build/test-results/jvmTest"
echo '<testsuite><testcase' >"$tmp/broken/m/build/test-results/jvmTest/TEST-x.xml"
python3 -I "$script" --root "$tmp/broken" >"$tmp/out" 2>&1
[ $? -eq 1 ]; check "an unreadable result file is a gap" $?

echo "passed: $pass failed: $fail"
[ "$fail" -eq 0 ]
