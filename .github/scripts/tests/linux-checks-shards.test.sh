#!/usr/bin/env bash
#
# Tests for linux-checks-shards.sh: the shards together run exactly the tasks the single Linux checks job ran, each task
# once, and the workflow takes its leg list and its tasks from the script (no second list to drift).
set -uo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
script="$here/../linux-checks-shards.sh"
root="$(cd "$here/../../.." && pwd)"
pass=0; fail=0
ok() { echo "ok: $1"; pass=$((pass + 1)); }
bad() { echo "FAIL: $1"; fail=$((fail + 1)); }

all="$(for s in $("$script" shards); do "$script" tasks "$s"; done | tr ' ' '\n' | LC_ALL=C sort)"
dups="$(echo "$all" | uniq -d)"
[ -z "$dups" ] && ok "no task is in two shards" || bad "tasks in two shards: $dups"

if diff <(echo "$all" | uniq) "$here/linux-checks-tasks.expected" >/dev/null; then ok "the shards run exactly the tasks of the former single job"
else bad "shard union differs from tests/linux-checks-tasks.expected"; diff <(echo "$all" | uniq) "$here/linux-checks-tasks.expected" | head -20; fi

for s in $("$script" shards); do
  [ -n "$("$script" compile "$s")" ] && ok "shard $s has a compile line" || bad "shard $s has an empty compile line"
done

wf="$root/.github/workflows/build-linux.yaml"
listed="$("$script" shards | tr '\n' ',' | sed 's/,$//')"
if grep -qF "default: '[$(echo "$listed" | sed 's/\([a-z]*\)/"\1"/g')]'" "$wf"; then ok "checks-shards default lists every shard"
else bad "checks-shards default in build-linux.yaml does not list: $listed"; fi
grep -q 'gradle-retry.sh :jvmTest' "$wf" && bad "build-linux.yaml still carries a hand-kept task list" || ok "no hand-kept task list in the workflow"
grep -q 'linux-checks-shards.sh tasks ${{ matrix.shard }}' "$wf" && ok "the test step takes its tasks from the script" || bad "the test step does not call the script"

echo "passed=$pass failed=$fail"
[ "$fail" -eq 0 ]
