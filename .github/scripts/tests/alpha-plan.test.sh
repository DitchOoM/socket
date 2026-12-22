#!/usr/bin/env bash
#
# Tests for alpha.yaml's "Validate inputs" step, run as the workflow has it: which alpha numbers it takes, which version and
# branch each names.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
workflow="$here/../../workflows/alpha.yaml"
pass=0; fail=0
work="$(mktemp -d)"; trap 'rm -rf "$work"' EXIT

# The step's own script: the block under its `run: |`, up to the next line that is indented less.
awk '/- name: Validate inputs/ { step = 1 }
     step && /^        run: \|/ { body = 1; next }
     body && /^ {0,9}[^ ]/ { exit }
     body { sub(/^          /, ""); print }' "$workflow" >"$work/plan.sh"
grep -q 'GITHUB_OUTPUT' "$work/plan.sh" || { echo "FAIL: the step was not found in alpha.yaml"; exit 1; }

plan() { # <alpha> <dry_run> <ref>
  : >"$work/out"
  OUT="$(ALPHA="$1" DRY_RUN="$2" REF="$3" GITHUB_OUTPUT="$work/out" GITHUB_STEP_SUMMARY="$work/summary" bash "$work/plan.sh" 2>&1)"; RC=$?
}
ok() { echo "ok: $1"; pass=$((pass + 1)); }
no() { echo "FAIL: $1 (exit $RC): $OUT $(cat "$work/out")"; fail=$((fail + 1)); }

for alpha in 07 10 11 10.1 10.9; do
  plan "$alpha" true refs/heads/ci/x
  if [ "$RC" = 0 ] && grep -qx "version=5.0.0-alpha$alpha" "$work/out" && grep -qx "alpha=$alpha" "$work/out"; then ok "$alpha is taken"; else no "$alpha is taken"; fi
done
for alpha in '' 7 007 1.1 10. 10.0 10.10 10.1.1 10.x 10-1 ' 10' '10.1 ' alpha10 10.1-SNAPSHOT; do
  plan "$alpha" true refs/heads/ci/x
  if [ "$RC" = 1 ] && [ ! -s "$work/out" ]; then ok "'$alpha' is refused"; else no "'$alpha' is refused"; fi
done

plan 10.1 false refs/heads/integrate/5.0-alpha10.1
if [ "$RC" = 0 ]; then ok "a fix release publishes from its own branch"; else no "a fix release publishes from its own branch"; fi
plan 10.1 false refs/heads/integrate/5.0-alpha10
if [ "$RC" = 1 ]; then ok "a fix release is refused on the branch of the release it fixes"; else no "a fix release is refused on the branch of the release it fixes"; fi
plan 10 false refs/heads/integrate/5.0-alpha10.1
if [ "$RC" = 1 ]; then ok "a release is refused on the branch of its fix release"; else no "a release is refused on the branch of its fix release"; fi

echo "alpha-plan.test.sh: $pass passed, $fail failed"
[ "$fail" -eq 0 ]
