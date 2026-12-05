#!/usr/bin/env bash
#
# The abort-reporter check passes a DLL that matches its expectation and fails, naming the file, on each
# mismatch: the reporter in a release DLL, the reporter missing from the CI DLL, a missing file, a bad mode.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
script="$here/../assert-windows-abort-reporter.sh"
pass=0
fail=0

check() { # <name> <expected-exit> <actual-exit> <output> <needle>
  local name="$1" want="$2" got="$3" out="$4" needle="$5"
  if [ "$want" != "$got" ] || ! grep -qF -- "$needle" <<<"$out"; then
    echo "FAIL: $name — expected exit $want and '$needle', got exit $got"; echo "$out" | sed 's/^/    /'
    fail=$((fail + 1)); return
  fi
  echo "ok: $name"; pass=$((pass + 1))
}

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
# Binary bytes around the banner, as the linker lays it out in .rdata (NUL-separated, a newline before it).
printf 'MZ\0\0\nquiche_jni: abort() via \0 on thread \0' >"$tmp/reporter.dll"
printf 'MZ\0\0Java_com_ditchoom_socket_quic_JniQuicheApi_nConfigNew\0' >"$tmp/clean.dll"

out="$(bash "$script" present "$tmp/reporter.dll" 2>&1)"; rc=$?
check "CI DLL with the reporter" 0 "$rc" "$out" "ok: abort reporter present"
out="$(bash "$script" absent "$tmp/clean.dll" 2>&1)"; rc=$?
check "release DLL without the reporter" 0 "$rc" "$out" "ok: abort reporter absent"
out="$(bash "$script" absent "$tmp/reporter.dll" 2>&1)"; rc=$?
check "release DLL with the reporter fails" 1 "$rc" "$out" "carries the CI-only abort reporter"
out="$(bash "$script" present "$tmp/clean.dll" 2>&1)"; rc=$?
check "CI DLL without the reporter fails" 1 "$rc" "$out" "lacks the abort reporter"
out="$(bash "$script" absent "$tmp/none.dll" 2>&1)"; rc=$?
check "missing DLL fails rather than reading as absent" 1 "$rc" "$out" "is missing or empty"
out="$(bash "$script" maybe "$tmp/clean.dll" 2>&1)"; rc=$?
check "unknown expectation is a usage error" 2 "$rc" "$out" "usage:"

echo "$pass passed, $fail failed"
[ "$fail" -eq 0 ]
