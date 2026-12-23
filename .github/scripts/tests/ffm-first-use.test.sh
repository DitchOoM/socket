#!/usr/bin/env bash
#
# scripts/FfmFirstUseCheck.java: its selftest compiles small foreign bindings with one fault each (a downcall linked per call, a layout
# first used by a call, handles no load initialises, ...) and a clean one, and each fault is named while the clean one passes.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../../.." && pwd)"

out="$(java "$root/scripts/FfmFirstUseCheck.java" --selftest 2>&1)" || { echo "FAIL: selftest"; echo "$out"; exit 1; }
grep -q "selftest ok" <<<"$out" || { echo "FAIL: selftest did not say ok"; echo "$out"; exit 1; }
echo "PASS ffm-first-use"
