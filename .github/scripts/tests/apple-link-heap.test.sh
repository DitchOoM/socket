#!/usr/bin/env bash
# The step that links a Kotlin/Native shard states the same daemon heap as the step that runs its tests. Without it the daemon gets a
# quarter of the host (1,792 MB), and the compiler ran out of heap linking :tcp and :http3 for tvOS.
set -euo pipefail
workflow="${1:-"$(cd "$(dirname "$0")/../../.." && pwd)/.github/workflows/build-apple.yaml"}"
heap_of() { # $1 = the step's id
  awk -v id="id: $1" '
    /^      - / { inside = 0 }
    $0 ~ "^        " id "$" { inside = 1 }
    inside && match($0, /-Dorg\.gradle\.jvmargs=[^"]*/) { print substr($0, RSTART, RLENGTH); exit }
  ' "$workflow"
}
link="$(heap_of link_first)"
run="$(heap_of run_shard)"
case "$run" in *-Xmx*) ;; *) echo "FAIL: the step run_shard states no heap" >&2; exit 1 ;; esac
[ "$link" = "$run" ] || { echo "FAIL: link_first states '${link:-no heap}', run_shard '$run'" >&2; exit 1; }
echo "ok: both steps state $run"
