#!/usr/bin/env bash
# .github/scripts/quiche-rust-tests.sh: which outputs of quiche's own suite are a red run, and that a job runs it.
set -uo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
root="$here/../../.."
script="$here/../quiche-rust-tests.sh"
fx="$(mktemp -d)"; trap 'rm -rf "$fx"' EXIT
pass=0 fail=0
check() { if [ "$2" = 0 ]; then pass=$((pass + 1)); echo "ok: $1"; else fail=$((fail + 1)); echo "FAIL: $1"; sed 's/^/    /' "$fx/said"; fi; }
printf 'a.patch\nb.patch  production,diag\n' >"$fx/series"
output() { printf 'running 3 tests\n%s\n\ntest result: FAILED. 1 passed; 2 failed\n' "$1" >"$fx/out"; }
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

# The list of the repository names patches of the series, four columns each, and no test twice.
grep -v '^#' "$root/quic-quiche/patches/upstream-tests-red" | cut -f1 | sed 's/^/test /; s/$/ ... FAILED/' >"$fx/out"
printf 'test x ... ok\ntest result: FAILED.\n' >>"$fx/out"
bash "$script" --judge "$fx/out" "$root/quic-quiche/patches/upstream-tests-red" "$root/quic-quiche/patches" >"$fx/said" 2>&1
check "the repository's list is well formed" "$?"
grep -qE '^ +run: \.github/scripts/quiche-rust-tests\.sh ' "$root/.github/workflows/build-linux.yaml"
check "build-linux.yaml runs it" "$?"
echo "$pass passed, $fail failed"
[ "$fail" -eq 0 ]
