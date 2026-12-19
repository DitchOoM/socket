#!/usr/bin/env bash
#
# Composite-action metadata must not contain a dollar-brace expression outside `runs:` except as an `outputs.*.value`.
# The runner evaluates it in `description:` too (a `!cancelled()` in evidence-gap's prose failed 'Failed to load
# action.yml' in every job that used it: run 50504967626). Comments (#) are not evaluated.
set -uo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"
fail=0
for f in "$root"/.github/actions/*/action.y*ml; do
  bad=$(awk '
    /^runs:/ { exit }
    /^[[:space:]]*#/ { next }
    /^outputs:/ { in_out = 1; next }
    /^[a-z]/ { in_out = 0 }
    /\$\{\{/ { if ($0 ~ /^[[:space:]]+value:/ && in_out) next; print NR ": " $0 }
  ' "$f")
  if [ -n "$bad" ]; then echo "FAIL: $f has an expression outside outputs.*.value:"; echo "$bad"; fail=1; fi
done
[ "$fail" = 0 ] && echo "ok" ; exit "$fail"
