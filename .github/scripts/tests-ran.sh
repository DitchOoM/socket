#!/usr/bin/env bash
# tests-ran.sh <:module:task> <file touched before the run> [root]: how many tests that task wrote results for since then. Never closes a pipe on
# its writer (`find | head` under pipefail fails once find has more to say).
set -euo pipefail
path="${1#:}"; task="${path##*:}"; module="${path%"$task"}"; module="${module%:}"
dir="${3:-.}/${module//://}/build/test-results/$task"
[ -d "$dir" ] || { echo 0; exit 0; }
find "$dir" -name '*.xml' -newer "$2" -exec sed -n 's/^<testsuite .* tests="\([0-9]*\)".*/\1/p' {} + | awk '{ n += $1 } END { print n + 0 }'
