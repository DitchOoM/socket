#!/usr/bin/env bash
# A harness-backed test that cannot run says so (requireHarness records a counted skip): `if (!isHarnessAvailable()) return@...` reads as a
# pass in the report although nothing ran (SniStrictHarnessTests never ran in CI that way). No test source may hold that early return.
set -u
root="$(cd "$(dirname "$0")/../../.." && pwd)"
bad="$(cd "$root" && git grep -nE 'if \(!isHarnessAvailable\(\)\) return' -- '*.kt' || true)"
if [ -n "$bad" ]; then
  echo "FAIL: a silent early return on an absent harness (use requireHarness(Class::class)):"; echo "$bad"; exit 1
fi
echo "ok: no test returns silently when the harness is absent"
