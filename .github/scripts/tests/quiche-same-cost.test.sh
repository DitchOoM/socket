#!/usr/bin/env bash
# quic-quiche/patches/multipath/same-cost.sh: which counts are a red run, and that a job runs it.
set -uo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../../.." && pwd)"
script="$root/quic-quiche/patches/multipath/same-cost.sh"
fx="$(mktemp -d)"
trap 'rm -rf "$fx"' EXIT
pass=0 fail=0
check() { # <what> <0 if it held>
  if [ "$2" = 0 ]; then pass=$((pass + 1)); else fail=$((fail + 1)); echo "FAIL: $1"; cat "$fx/said"; fi
}
counts() { # <cost with the patches of sending a datagram>
  for traffic in bulk duo small dgram; do for way in send receive; do
    echo "without $traffic $way 10000.0"
    if [ "$traffic $way" = "dgram send" ]; then echo "with $traffic $way $1"; else echo "with $traffic $way 10040.5"; fi
  done; done >"$fx/counts"
}
judge() { bash "$script" --judge "$fx/counts" >"$fx/said" 2>&1; }
red() { # <text>: red, and says so
  if judge; then return 1; fi
  grep -qF -- "$1" "$fx/said"
}

counts 10149.0; judge
check "just under the limit: green" "$?"
counts 9000.0; judge
check "fewer: green" "$?"
counts 10151.0; red 'FAIL: dgram send'
check "just over the limit in one of eight: red" "$?"
counts ''; red 'FAIL: dgram send: nothing was counted'
check "a cost that is empty: red" "$?"
counts 10000.0; grep -v 'small receive' "$fx/counts" >"$fx/less"; cp "$fx/less" "$fx/counts"; red 'FAIL: 7 of 8 costs were counted'
check "one of the eight is missing: red" "$?"
: >"$fx/counts"; red 'FAIL: 0 of 8 costs were counted'
check "nothing at all: red" "$?"
grep -qE '^ +run: quic-quiche/patches/multipath/same-cost\.sh ' "$root/.github/workflows/build-linux.yaml"
check "build-linux.yaml runs it" "$?"
echo "$pass passed, $fail failed"
[ "$fail" -eq 0 ]
