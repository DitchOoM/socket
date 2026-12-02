#!/usr/bin/env bash
# Tests for jdk-source.sh: which distribution is named for each combination of step outcomes,
# including the stubbed failure of zulu's metadata API.
set -uo pipefail
script="$(cd "$(dirname "$0")" && pwd)/../jdk-source.sh"
pass=0; fail=0

check() { # <name> <want-exit> <must-contain> <args...>
  local name="$1" want="$2" needle="$3"; shift 3
  local out rc
  out="$("$script" "$@" 2>&1)"; rc=$?
  if [ "$rc" = "$want" ] && grep -qF -- "$needle" <<<"$out"; then
    echo "ok: $name"; pass=$((pass + 1))
  else
    echo "FAIL: $name (exit $rc, want $want): $out"; fail=$((fail + 1))
  fi
}

check "zulu works"                    0 "supplied by: zulu"        21 success skipped skipped
check "zulu metadata timeout -> temurin" 0 "FALLBACK temurin"      21 failure success skipped
check "zulu+temurin fail -> microsoft" 0 "FALLBACK microsoft"      25 failure failure success
check "all three fail is an error"    1 "no JDK 25 could be set up" 25 failure failure failure
check "multi-line version is flattened" 0 "JDK 17 21 supplied"      "$(printf '17\n21')" success skipped skipped

echo "$pass passed, $fail failed"
[ "$fail" = 0 ]
