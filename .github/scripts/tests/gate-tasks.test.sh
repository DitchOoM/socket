#!/usr/bin/env bash
#
# Tests for scripts/gate-tasks.py (the test tasks a diff can affect) against a small fixture module graph:
#   :base <- :mid <- :top        (main edges, so a change in :base reaches :mid and :top)
#   :top --test--> :base         (a test-only edge)   :lonely depends on nothing
#   :kit-testkit is a test kit built on :base; :user tests with :kit-testkit (test edge)
#   : (root) owns the root src/
# shellcheck disable=SC2154
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
script="$here/../../../scripts/gate-tasks.sh"
tmp="$(cd "$(mktemp -d)" && pwd -P)"
trap 'rm -rf "$tmp"' EXIT
pass=0 fail=0
check() { if [ "$2" -eq 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; echo "stdout: $OUT"; echo "stderr: $ERR"; fail=$((fail + 1)); fi; }

cat >"$tmp/graph" <<'G'
dir : .
dir :base base
dir :mid mid
dir :top top
dir :lonely lonely
dir :kit-testkit kit-testkit
dir :user user
dir :udp-natives udp-natives
dir :notests notests
dir :quic-quiche quic-quiche
dir :benchmark-jvm benchmarks/jvm
edge :mid :base main
edge :top :mid main
edge :top :base test
edge :kit-testkit :base main
edge :user :kit-testkit test
edge :user :user test
edge :benchmark-jvm :base main
edge : :base main
task : jvmTest
task :base jvmTest
task :base ktlintCheck
task :base checkKotlinAbi
task :base iosSimulatorArm64Test
task :base jsBrowserTest
task :base linuxX64Test
task :base connectedDebugAndroidTest
task :base lincheckTest
task :base replayKeptRecording
task :base iosX64Test
task :mid jvmTest
task :mid macosArm64Test
task :top jvmTest
task :top jvmAllocationTest
task :lonely jvmTest
task :kit-testkit jvmTest
task :user jvmTest
task :udp-natives jvmTest
task :quic-quiche jvmTest
task :benchmark-jvm test
G
run() { # <files...> -- <options...>
  local files=() opts=() seen=0 x
  for x in "$@"; do if [ "$x" = -- ]; then seen=1; elif [ "$seen" -eq 0 ]; then files+=("$x"); else opts+=("$x"); fi; done
  printf '%s\n' "${files[@]}" >"$tmp/files"
  OUT="$("$script" --graph "$tmp/graph" --files "$tmp/files" ${opts[@]+"${opts[@]}"} HEAD 2>"$tmp/err")"; RC=$?; ERR="$(cat "$tmp/err")"
}
has() { printf ' %s ' "$OUT" | grep -q " $1 "; }
lacks() { ! has "$1"; }
cd "$tmp" && git init -q repo && cd repo && git -c user.email=a@b -c user.name=n commit -q --allow-empty -m x && cd "$here" || exit 1
export GIT_DIR="$tmp/repo/.git"

run base/src/commonMain/A.kt --
check "a change in the bottom module selects it and everything above it" "$(has :base:jvmTest && has :mid:jvmTest && has :top:jvmTest && has :mid:macosArm64Test && lacks :lonely:jvmTest && echo 0 || echo 1)"
check "ktlintCheck and checkKotlinAbi of each selected module come with it" "$(has :base:ktlintCheck && has :base:checkKotlinAbi && has :top:jvmAllocationTest && echo 0 || echo 1)"
check "a module that only tests with a changed module is selected: :top via its test edge" "$(has :top:jvmTest && echo 0 || echo 1)"
check "the root module's tasks are :jvmTest, not an unqualified name" "$(has :jvmTest && echo 0 || echo 1)"
check "device, browser, other-OS and simulator tasks are left out" "$(lacks :base:jsBrowserTest && lacks :base:linuxX64Test && lacks :base:connectedDebugAndroidTest && lacks :base:iosSimulatorArm64Test && lacks :base:iosX64Test && echo 0 || echo 1)"
check "replayKeptRecording needs a file by hand: left out" "$(lacks :base:replayKeptRecording && has :base:ktlintCheck && echo 0 || echo 1)"
check "lincheckTest is left out unless asked" "$(lacks :base:lincheckTest && echo 0 || echo 1)"
check "benchmarks are not selected, and the reason is on stderr" "$(lacks :benchmark-jvm:test && printf '%s' "$ERR" | grep -q 'not selected' && echo 0 || echo 1)"
check "the test kit built on the changed module is selected, but not what merely tests with it" "$(has :kit-testkit:jvmTest && lacks :user:jvmTest && echo 0 || echo 1)"

run mid/src/commonMain/A.kt --
check "a change in the middle does not select what it depends on" "$(has :mid:jvmTest && has :top:jvmTest && lacks :base:jvmTest && lacks :lonely:jvmTest && echo 0 || echo 1)"
run top/src/commonMain/A.kt --
check "a change at the top selects only the top" "$(has :top:jvmTest && lacks :mid:jvmTest && lacks :base:jvmTest && echo 0 || echo 1)"
run lonely/src/jvmMain/A.kt --
check "a module nothing depends on selects only itself" "$(has :lonely:jvmTest && lacks :top:jvmTest && echo 0 || echo 1)"
run kit-testkit/src/commonMain/A.kt --
check "a change in the kit selects what tests with it" "$(has :kit-testkit:jvmTest && has :user:jvmTest && echo 0 || echo 1)"
run src/commonMain/A.kt --
check "the root module owns the root src/" "$(has :jvmTest && lacks :base:jvmTest && echo 0 || echo 1)"

run docs/a.md README.md .github/workflows/x.yaml scripts/foo.sh --
check "documentation, workflows and scripts select nothing" "$([ -z "$OUT" ] && printf '%s' "$ERR" | grep -q 'no Gradle task' && echo 0 || echo 1)"
for f in gradle/libs.versions.toml build.gradle.kts settings.gradle.kts buildSrc/src/X.kt build-logic/x.kts gradle.properties rust-toolchain.toml; do
  run "$f" --
  check "$f can change every module: all modules selected" "$(has :lonely:jvmTest && has :base:jvmTest && has :user:jvmTest && echo 0 || echo 1)"
done
run something/unknown.bin --
check "a file no module owns selects everything" "$(has :lonely:jvmTest && has :user:jvmTest && echo 0 || echo 1)"
run base/src/a.kt docs/x.md --
check "mixed: the docs file adds nothing" "$(has :base:jvmTest && lacks :lonely:jvmTest && echo 0 || echo 1)"

run base/src/commonMain/A.kt -- --ios
check "--ios adds the simulator tests" "$(has :base:iosSimulatorArm64Test && echo 0 || echo 1)"
run base/src/commonMain/A.kt -- --lincheck
check "--lincheck adds lincheckTest" "$(has :base:lincheckTest && echo 0 || echo 1)"
run base/src/commonTest/FooLincheckTest.kt --
check "a changed file named Lincheck adds lincheckTest of its module" "$(has :base:lincheckTest && echo 0 || echo 1)"
run base/src/commonMain/A.kt -- --no-lint
check "--no-lint leaves ktlintCheck and checkKotlinAbi out" "$(lacks :base:ktlintCheck && lacks :base:checkKotlinAbi && has :base:jvmTest && echo 0 || echo 1)"

run base/src/commonMain/A.kt -- --linux
check "--linux prints only the linuxX64 tests of the affected modules" "$(has :base:linuxX64Test && lacks :base:jvmTest && lacks :base:ktlintCheck && echo 0 || echo 1)"
run base/src/commonMain/A.kt --
check "the default list leaves linuxX64 tasks out" "$(lacks :base:linuxX64Test && echo 0 || echo 1)"

# A C or header change, or an edit to the Android native build, must compile for bionic: the fast gate adds the qnet build for arm64.
run udp-natives/src/qnet/qnet.c --
check "a C file under udp-natives adds the Android qnet build" "$(has :udp-natives:buildAndroidQnetArm64v8a && has :udp-natives:jvmTest && echo 0 || echo 1)"
run udp-natives/src/qnet/qnet.h --
check "a header under udp-natives adds it too" "$(has :udp-natives:buildAndroidQnetArm64v8a && echo 0 || echo 1)"
run udp-natives/build.gradle.kts --
check "the udp-natives build script (where the Android build lives) adds it" "$(has :udp-natives:buildAndroidQnetArm64v8a && echo 0 || echo 1)"
run udp-natives/src/commonMain/A.kt --
check "a Kotlin-only change in udp-natives does not add the native build" "$(lacks :udp-natives:buildAndroidQnetArm64v8a && has :udp-natives:jvmTest && echo 0 || echo 1)"
run base/src/commonMain/A.kt --
check "a change elsewhere does not add it" "$(lacks :udp-natives:buildAndroidQnetArm64v8a && echo 0 || echo 1)"
run udp-natives/src/qnet/qnet.c -- --no-lint
check "--no-lint keeps it: it is a compile, not a lint" "$(has :udp-natives:buildAndroidQnetArm64v8a && echo 0 || echo 1)"
run udp-natives/src/qnet/qnet.c -- --linux
check "--linux (the second gate) does not get it" "$(lacks :udp-natives:buildAndroidQnetArm64v8a && echo 0 || echo 1)"

# "Nothing affected" is only right for a diff of documents, workflows and scripts. An empty diff (wrong base, head == base) or changes that
# select no task are an error, never a pass: a gate that names nothing proves nothing.
: >"$tmp/files"
OUT="$("$script" --graph "$tmp/graph" --files "$tmp/files" HEAD 2>"$tmp/err")"; RC=$?; ERR="$(cat "$tmp/err")"
check "an empty diff is an error that names the likely wrong base" "$([ "$RC" -ne 0 ] && printf '%s' "$ERR" | grep -qi 'empty diff' && echo 0 || echo 1)"
run docs/a.md --
check "a documents-only diff selecting nothing is still fine (exit 0)" "$([ "$RC" -eq 0 ] && [ -z "$OUT" ] && echo 0 || echo 1)"
run benchmarks/jvm/src/A.kt --
check "a diff only in not-gated benchmarks says so and exits 0" "$([ "$RC" -eq 0 ] && printf '%s' "$ERR" | grep -q 'not selected' && echo 0 || echo 1)"
run notests/src/commonMain/A.kt --
check "a diff in a module with no test task in the graph is an error, not a pass" "$([ "$RC" -ne 0 ] && printf '%s' "$ERR" | grep -q 'selects no task' && echo 0 || echo 1)"

# The real diff path: two commits in a throwaway repo.
unset GIT_DIR
r="$tmp/real"; mkdir -p "$r/lonely" "$r/docs" && cd "$r" && git init -q && git -c user.email=a@b -c user.name=n commit -q --allow-empty -m base
b="$(git rev-parse HEAD)"; echo x >lonely/A.kt; echo y >docs/a.md; git add -A; git -c user.email=a@b -c user.name=n commit -q -m change
OUT="$(cd "$r" && GIT_DIR="$r/.git" python3 -I "$here/../../../scripts/gate-tasks.py" --graph "$tmp/graph" "$b" 2>"$tmp/err")"; ERR="$(cat "$tmp/err")"
check "git diff between two commits: only the changed module" "$([ "$OUT" = ":lonely:jvmTest" ] && echo 0 || echo 1)"

echo "$pass passed, $fail failed"
[ "$fail" -eq 0 ]
