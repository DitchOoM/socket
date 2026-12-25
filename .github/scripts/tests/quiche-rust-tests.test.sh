#!/usr/bin/env bash
# .github/scripts/quiche-rust-tests.sh: which outputs of quiche's own suite are a red run, and that a job runs it.
set -uo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
root="$here/../../.."
script="$here/../quiche-rust-tests.sh"
fx="$(mktemp -d)"; trap 'rm -rf "$fx"' EXIT
pass=0 fail=0
check() { if [ "$2" = 0 ]; then pass=$((pass + 1)); echo "ok: $1"; else fail=$((fail + 1)); echo "FAIL: $1"; sed 's/^/    /' "$fx/said"; fi; }
printf 'a.patch\nb.patch  production,diag\nsim/c.patch  sim\n' >"$fx/series"
mkdir "$fx/sim"
printf ' fn old() {\n' | tee "$fx/a.patch" "$fx/b.patch" >"$fx/sim/c.patch"
ours() { printf '# comment\n%b' "$1" >"$fx/upstream-tests-ours"; }
ours ''
total() { printf '# comment\n%s\n' "$1" >"$fx/upstream-tests-total"; }
total 3
output() { printf 'running 3 tests\n%s\n\ntest result: FAILED. 1 passed; 2 failed; 0 ignored; 0 measured\n' "$1" >"$fx/out"; }
list() { printf '# comment\n%b' "$1" >"$fx/list"; }
judge() { bash "$script" --judge "$fx/out" "$fx/list" "$fx" >"$fx/said" 2>&1; rc=$?; }
red() { if [ "$rc" != 0 ] && grep -qF -- "$1" "$fx/said"; then echo 0; else echo 1; fi; }

both=$'test m::one ... FAILED\ntest m::two::case_1 ... FAILED\ntest m::three ... ok'
known='m::one\ta.patch\tthis\tthat\nm::two::case_1\tb.patch\tthis\tthat\n'
output "$both"; list "$known"; judge
check "the red ones are those of the list: green" "$rc"
list 'm::one\ta.patch\tthis\tthat\n'; judge
check "a red one that is not in the list" "$(red 'm::two::case_1 is red, and not in the list')"
list "${known}m::three\ta.patch\tthis\tthat\n"; judge
check "a listed one that is green" "$(red 'm::three is green: take its line out of the list')"
list "${known}m::gone\ta.patch\tthis\tthat\n"; judge
check "a listed one that did not run" "$(red 'm::gone is in the list and did not run')"
list "${known}m::one\ta.patch\tthis\tthat\n"; judge
check "one listed twice" "$(red 'm::one is listed twice')"
list 'm::one\tno.patch\tthis\tthat\nm::two::case_1\tb.patch\tthis\tthat\n'; judge
check "a patch that the series does not have" "$(red 'no patch of the series is called no.patch')"
list 'm::one\ta.patch\nm::two::case_1\tb.patch\tthis\tthat\n'; judge
check "a line without its reason" "$(red 'a line has four columns')"
list "$known"; printf '%s\n' "$both" >"$fx/out"; judge
check "a suite that broke off" "$(red 'did not come to its end')"
printf 'error: could not compile\n' >"$fx/out"; list ''; judge
check "a suite that did not compile, with an empty list" "$(red 'did not come to its end')"

# cargo's own count: two lines written into one name one test less, and the one that is lost may be a new red one.
output $'test m::one ... FAILED\ntest m::two::case_1 ... thread panicked\nFAILED\ntest m::three ... ok'; list 'm::one\ta.patch\tthis\tthat\n'; judge
check "a red one whose line is broken" "$(red "cargo counted '1 2' (passed failed), its output names '1 1'")"
output "$both"; list "$known"; sed -i.bak 's/1 passed; 2 failed/2 passed; 2 failed/' "$fx/out"; judge
check "a green one that is not named" "$(red "cargo counted '2 2'")"

# The number of tests: a lost case of a parametrised test is in no list, nor is a lost test of quiche.
output "$both"; list "$known"; total 4; judge
check "one test fewer than the committed number" "$(red "3 tests ran, and upstream-tests-total says '4'")"
total 2; judge
check "one more" "$(red "3 tests ran, and upstream-tests-total says '2'")"
printf '# comment\n' >"$fx/upstream-tests-total"; judge
check "no number" "$(red "upstream-tests-total says ''")"
total 3; judge
check "exactly that many: green" "$rc"

# The tests of our patches.
output "$both"; ours 'm::three\ta.patch\nm::two\tb.patch\n'; judge
check "ours ran, one of them in cases: green" "$rc"
ours 'm::three\ta.patch\nm::four\ta.patch\n'; judge
check "one of ours that did not run" "$(red 'm::four is a test of our patches, and did not run')"
ours 'm::thr\ta.patch\n'; judge
check "a name that only begins like one that ran" "$(red 'm::thr is a test of our patches, and did not run')"
ours 'm::three\ta.patch\nm::three\ta.patch\n'; judge
check "one of ours listed twice" "$(red 'm::three is listed twice in upstream-tests-ours')"
printf '@@ -1 +1 @@\n+    #[test]\n+    fn three() {\n' >"$fx/a.patch"
printf '@@ -1 +1 @@\n #[rstest]\n+/// Two.\n+fn two(\n+    fn helper() {\n' >"$fx/b.patch"
printf '@@ -1 +1 @@\n+#[test]\n+fn only_simulated() {\n' >"$fx/sim/c.patch"
ours 'm::three\ta.patch\nm::two\tb.patch\n'; judge
check "every test the patches add is listed, a helper and the simulation's are none: green" "$rc"
ours 'm::two\tb.patch\n'; judge
check "a patch that adds a test that is not listed" "$(red 'a.patch adds the test three, which is not in upstream-tests-ours')"

# The lists of the repository: patches of the series, four columns each for the red ones, no test twice, and every test our patches add.
patches="$root/quic-quiche/patches"
grep -v '^#' "$patches/upstream-tests-red" | cut -f1 | sed 's/^/test /; s/$/ ... FAILED/' >"$fx/out"
grep -v '^#' "$patches/upstream-tests-ours" | cut -f1 | sed 's/^/test /; s/$/ ... ok/' >>"$fx/out"
sed '/^#/d' "$patches/upstream-tests-total" >"$fx/number"
grep -qxE '[1-9][0-9]*' "$fx/number" && [ "$(wc -l <"$fx/number")" -eq 1 ] && cp "$fx/number" "$fx/said"
check "the repository's number of tests is one number" "$?"
# The rest of quiche's own tests, which no list names.
for ((i = $(grep -c '^test .* \.\.\. ' "$fx/out"); i < $(cat "$fx/number"); i++)); do echo "test quiche::own_$i ... ok"; done >>"$fx/out"
printf 'test result: FAILED. %d passed; %d failed; 0 ignored\n' "$(grep -c ok$ "$fx/out")" "$(grep -c FAILED$ "$fx/out")" >>"$fx/out"
bash "$script" --judge "$fx/out" "$root/quic-quiche/patches/upstream-tests-red" "$root/quic-quiche/patches" >"$fx/said" 2>&1
check "the repository's list is well formed" "$?"
grep -qE '^ +run: \.github/scripts/quiche-rust-tests\.sh ' "$root/.github/workflows/build-linux.yaml"
check "build-linux.yaml runs it" "$?"
echo "$pass passed, $fail failed"
[ "$fail" -eq 0 ]
