#!/usr/bin/env bash
#
# Tests for browser-ran-tests.py: a browser test task with no test result, in a module that declares tests, is red.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
script="$here/../browser-ran-tests.py"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
pass=0
fail=0
check() { if [ "$2" = 0 ]; then pass=$((pass + 1)); else fail=$((fail + 1)); echo "FAIL: $1"; fi; }

mkdir -p "$tmp/has/src/commonTest/kotlin" "$tmp/has/build/test-results/jsBrowserTest" \
  "$tmp/empty/src/commonTest/kotlin" "$tmp/empty/build/test-results/jsBrowserTest" \
  "$tmp/none/src/commonTest/kotlin" "$tmp/notests/src/commonMain/kotlin" "$tmp/wasmonly/src/wasmJsTest/kotlin" \
  "$tmp/wasmonly/build/test-results/wasmJsBrowserTest"
printf 'class A {\n    @Test\n    fun a() {}\n}\n' >"$tmp/has/src/commonTest/kotlin/A.kt"
printf 'class A {\n    @Test\n    fun a() {}\n}\n' >"$tmp/empty/src/commonTest/kotlin/A.kt"
printf 'class A {\n    @Test\n    fun a() {}\n}\n' >"$tmp/none/src/commonTest/kotlin/A.kt"
printf 'class A {\n    @Test\n    fun a() {}\n}\n' >"$tmp/wasmonly/src/wasmJsTest/kotlin/A.kt"
echo '<testsuite tests="1"><testcase name="a" classname="A"/></testsuite>' >"$tmp/has/build/test-results/jsBrowserTest/TEST-A.xml"
echo '<testsuite tests="0"></testsuite>' >"$tmp/empty/build/test-results/jsBrowserTest/TEST-A.xml"

python3 -I "$script" --root "$tmp" :has:jsBrowserTest >/dev/null; check "a module with a result passes" $?
python3 -I "$script" --root "$tmp" :empty:jsBrowserTest >/dev/null; [ $? = 1 ]; check "a result file with no test case is red" $?
python3 -I "$script" --root "$tmp" :none:jsBrowserTest >/dev/null; [ $? = 1 ]; check "no result folder at all, in a module with tests, is red" $?
python3 -I "$script" --root "$tmp" :notests:jsBrowserTest >/dev/null; check "a module with no test of its own is left out" $?
python3 -I "$script" --root "$tmp" :wasmonly:wasmJsBrowserTest >/dev/null; [ $? = 1 ]; check "wasm reads its own test source set and is red with no result" $?
out="$(python3 -I "$script" --root "$tmp" :has:jsBrowserTest :empty:jsBrowserTest :none:jsBrowserTest 2>&1)"
grep -q '::error:::empty:jsBrowserTest' <<<"$out" && grep -q '::error:::none:jsBrowserTest' <<<"$out" && ! grep -q '::error:::has' <<<"$out"; check "every red module is named, a green one is not" $?
python3 -I "$script" --root "$tmp" :has:jvmTest >/dev/null 2>&1; [ $? = 2 ]; check "a task that is no browser task is refused" $?

echo "browser-ran-tests: $pass passed, $fail failed"
[ "$fail" = 0 ]
