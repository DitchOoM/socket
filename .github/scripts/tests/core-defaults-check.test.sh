#!/usr/bin/env bash
# CoreDefaultsCheck's own selftest (every rule, planted violations caught, clean code passes) runs with the script tests, so a
# rule that stops catching its planted violations fails before CI's lint lane does.
set -euo pipefail
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
out="$(java "$root/scripts/CoreDefaultsCheck.java" --selftest 2>&1)" || { echo "$out"; echo "FAIL: CoreDefaultsCheck --selftest"; exit 1; }
echo "$out" | grep -q "rule T: planted" || { echo "$out"; echo "FAIL: the selftest did not exercise rule T"; exit 1; }
echo "PASS core-defaults-check"
