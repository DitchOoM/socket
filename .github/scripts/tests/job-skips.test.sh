#!/usr/bin/env bash
#
# .github/scripts/job-skips.py: a job that GitHub skips because one before it was skipped, and nobody said so.
set -uo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"
pass=0 fail=0
check() { if [ "$2" -eq 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; echo "${out:-}"; fail=$((fail + 1)); fi; }
grep -qE '^ +run: python3 -I \.github/scripts/job-skips\.py \.$' "$root/.github/workflows/preflight.yaml"
check "preflight runs it" $?
python="${JOB_SKIPS_PYTHON:-python3}"
if ! "$python" -I -c 'import yaml' 2>/dev/null; then echo "skip: PyYAML absent (a runner has it), the check itself is not exercised here"; echo "$pass passed, $fail failed"; exit "$fail"; fi

fx="$(mktemp -d)"; trap 'rm -rf "$fx"' EXIT
mkdir -p "$fx/.github/workflows"
judge() { out="$("$python" -I "$root/.github/scripts/job-skips.py" "${1:-$fx}" 2>&1)"; rc=$?; }
has() { grep -qF -- "$1" <<<"$out"; }
chain() { # <if of the last job>: the alpha workflow's shape
  printf '%s\n' 'on: push' 'jobs:' '  partial:' "    if: inputs.from != ''" '    runs-on: x' \
    '  build:' '    needs: [partial]' '    if: ${{ !cancelled() && (needs.partial.result == '"'success'"' || needs.partial.result == '"'skipped'"') }}' '    runs-on: x' \
    '  validate:' '    needs: build' "    if: ${1}" '    runs-on: x' >"$fx/.github/workflows/a.yaml"
}
judge "$root"; check "this repository: every such job is said" "$rc"
chain "inputs.dry_run"; judge
check "a plain if, two jobs after one that may be skipped: red, naming both and the way" "$([ $rc -eq 1 ] && has '`validate` is silently skipped whenever `partial` (through build) is' && echo 0 || echo 1)"
chain "\${{ !cancelled() && inputs.dry_run && needs.build.result == 'success' }}"; judge
check "the same job naming the result it needs: green" "$rc"
chain "inputs.from != '' && inputs.dry_run"; judge
check "a job that asks for the earlier job's own condition itself: green" "$rc"
chain "inputs.from != '' || inputs.dry_run"; judge
check "one of two conditions is not enough: red" "$([ $rc -eq 1 ] && echo 0 || echo 1)"
chain "inputs.dry_run"; echo 'a.yaml validate partial only a partial run validates' >"$fx/.github/job-skips.txt"; judge
check "listed with a reason: green" "$rc"
echo 'a.yaml validate partial' >"$fx/.github/job-skips.txt"; judge
check "listed without a reason: red" "$([ $rc -eq 1 ] && echo 0 || echo 1)"
echo 'a.yaml validate partial only a partial run validates' >"$fx/.github/job-skips.txt"; chain "always()"; judge
check "a line that is not needed any more: red" "$([ $rc -eq 1 ] && has 'remove the line' && echo 0 || echo 1)"

echo "$pass passed, $fail failed"
[ "$fail" -eq 0 ]
