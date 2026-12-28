#!/usr/bin/env bash
#
# .github/scripts/sparse-checkouts.py: a partial checkout that leaves out a script which its job runs.
set -uo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"
pass=0 fail=0
check() { if [ "$2" -eq 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; echo "${out:-}"; fail=$((fail + 1)); fi; }
grep -qE '^ +run: python3 -I \.github/scripts/sparse-checkouts\.py \.$' "$root/.github/workflows/preflight.yaml"
check "preflight runs it" $?
if ! python3 -I -c 'import yaml' 2>/dev/null; then echo "skip: PyYAML absent (a runner has it), the check itself is not exercised here"; echo "$pass passed, $fail failed"; exit "$fail"; fi

fx="$(mktemp -d)"; trap 'rm -rf "$fx"' EXIT
mkdir -p "$fx/.github/workflows" "$fx/.github/scripts" "$fx/.github/actions/jdk"
touch "$fx/.github/scripts/own.sh" "$fx/.github/scripts/of-the-action.sh"
printf '%s\n' 'runs:' '  using: composite' '  steps:' '    - run: "$GITHUB_WORKSPACE/.github/scripts/of-the-action.sh"' >"$fx/.github/actions/jdk/action.yml"
judge() { out="$(python3 -I "$root/.github/scripts/sparse-checkouts.py" "${1:-$fx}" 2>&1)"; rc=$?; }
job() { # the lines of the sparse checkout
  { printf '%s\n' 'on: push' 'jobs:' '  one:' '    runs-on: x' '    steps:' '      - uses: actions/checkout@v7' '        with:' '          sparse-checkout: |'
    printf '            %s\n' "$@"
    printf '%s\n' '      - uses: ./.github/actions/jdk' '      - run: .github/scripts/own.sh'; } >"$fx/.github/workflows/a.yaml"
}
judge "$root"; check "this repository: every partial checkout is complete" "$rc"
job .github/actions .github/scripts/own.sh; judge
check "a script of a local action is missing: red, by its name" "$([ $rc -eq 1 ] && grep -qF '`.github/scripts/of-the-action.sh`' <<<"$out" && echo 0 || echo 1)"
job .github/actions .github/scripts/of-the-action.sh; judge
check "a script of the job's own step is missing: red" "$([ $rc -eq 1 ] && grep -qF '`.github/scripts/own.sh`' <<<"$out" && echo 0 || echo 1)"
job .github/actions .github/scripts; judge
check "a folder covers what is in it: green" "$rc"

echo "$pass passed, $fail failed"
[ "$fail" -eq 0 ]
