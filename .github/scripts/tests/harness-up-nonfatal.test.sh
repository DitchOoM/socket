#!/usr/bin/env bash
#
# A failure to pull or start the Docker harness must not stop the steps that do not need Docker, and must still fail the run.
# Read from the workflow and script text, as harness-down-last.test.sh reads the build file:
#   - every workflow step that runs compose-up-retry.sh has an id and continue-on-error, and a later step reads that id's
#     outcome, so the job is red at its end;
#   - scripts/android-emulator-tests.sh calls it inside an `if !` and fails the run after its tests.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../../.." && pwd)"
fail=0
bad() { echo "FAIL: $*"; fail=1; }
count=0

for wf in "$root"/.github/workflows/*.yaml; do
  while IFS= read -r line; do
    n=${line%%:*}
    # The step's own lines: from its `- name:` line back to the call.
    start=$(awk -v n="$n" 'NR <= n && /^      - name:/ { s = NR } END { print s }' "$wf")
    block=$(sed -n "${start},${n}p" "$wf")
    count=$((count + 1))
    id=$(sed -n 's/^        id: *//p' <<<"$block" | head -1)
    [ -n "$id" ] || { bad "$(basename "$wf"):$n runs compose-up-retry.sh in a step with no id"; continue; }
    grep -q '^        continue-on-error: true' <<<"$block" || bad "$(basename "$wf"):$n ($id) would stop the job: no continue-on-error"
    grep -q "steps\.$id\.outcome == 'failure'" "$wf" || bad "$(basename "$wf"): nothing fails the job when steps.$id fails"
  done < <(grep -n 'compose-up-retry.sh' "$wf" | grep -v '^[0-9]*: *#' | grep 'run:')
done
[ "$count" -ge 3 ] || bad "found $count workflow steps that run compose-up-retry.sh, expected at least 3"

android="$root/scripts/android-emulator-tests.sh"
grep -q 'if ! bash test-harness/compose-up-retry.sh' "$android" || bad "android-emulator-tests.sh lets a failed harness stop the script"
grep -q 'HARNESS_UP_FAILED' "$android" && grep -q 'TEST_EXIT=1' "$android" || bad "android-emulator-tests.sh does not fail the run after a harness that did not come up"

[ "$fail" -eq 0 ] && echo "ok: every harness bring-up lets the other steps run and still fails the run ($count workflow steps)"
exit "$fail"
