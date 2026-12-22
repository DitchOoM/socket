#!/usr/bin/env bash
# The scope step of .github/actions/pr-build-cache: who may write, and what the key holds. A fork's pull request reads the lane and never
# writes it; commit-key adds the commit so one job's save is found exactly by the other jobs of the same run; main and publishable
# refs take no part at all.
set -u
here="$(cd "$(dirname "$0")" && pwd)"
act="${PR_BUILD_CACHE_ACTION:-$here/../../actions/pr-build-cache/action.yml}"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
pass=0 fail=0
check() { if [ "$2" = 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; fail=$((fail + 1)); fi; }
python3 -I - "$act" "$tmp/scope.sh" <<'PY'
import re, sys
t = open(sys.argv[1]).read()
m = re.search(r"id: scope\n(?:.*\n)*?      run: \|\n((?:        .*\n|\n)+)", t)
open(sys.argv[2], "w").write("\n".join(l[8:] for l in m.group(1).split("\n")))
PY
run() { # EVENT REF COMMIT_KEY HEAD_REPO
  : >"$tmp/out"
  GITHUB_OUTPUT="$tmp/out" EVENT="$1" PR=7 BUILD_HASH=h1 LANE=gradle-bc-macos-ios COMMIT_KEY="$3" HEAD_REPO="$4" \
    GITHUB_REF="$2" GITHUB_REF_NAME="${2#refs/heads/}" GITHUB_SHA=abc123 GITHUB_REPOSITORY=DitchOoM/socket bash "$tmp/scope.sh" >/dev/null 2>&1
}
get() { sed -n "s/^$1=//p" "$tmp/out"; }
run pull_request refs/pull/7/merge false DitchOoM/socket
check "our own PR: writable, the lane's key, no commit" "$([ "$(get writable)" = true ] && [ "$(get key)" = "gradle-bc-macos-ios-pr7-h1" ] && echo 0 || echo 1)"
run pull_request refs/pull/7/merge false someone/socket
check "a fork's PR: enabled for reading, never writable" "$([ "$(get enabled)" = true ] && [ "$(get writable)" = false ] && echo 0 || echo 1)"
run pull_request refs/pull/7/merge true DitchOoM/socket
check "commit-key: the key holds the commit, the prefix does not" "$([ "$(get key)" = "gradle-bc-macos-ios-pr7-h1-abc123" ] && [ "$(get prefix)" = "gradle-bc-macos-ios-pr7-" ] && echo 0 || echo 1)"
run pull_request refs/pull/7/merge true someone/socket
check "a fork with commit-key still cannot write" "$([ "$(get writable)" = false ] && echo 0 || echo 1)"
run push refs/heads/integrate/5.0-alpha11 false ""
check "an integrate branch writes, keyed on the commit" "$([ "$(get writable)" = true ] && echo "$(get key)" | grep -q -- '-abc123$' && echo 0 || echo 1)"
run push refs/heads/main false ""
check "main takes no part (publishable runs have no cache)" "$([ "$(get enabled)" = false ] && echo 0 || echo 1)"
run push refs/tags/v1.0 false ""
check "a tag takes no part" "$([ "$(get enabled)" = false ] && echo 0 || echo 1)"
save_if="$(python3 -I - "$act" <<'PY'
import re, sys
t = open(sys.argv[1]).read()
for name in ("prune", "save"):
    m = re.search(r"id: " + name + r"\n\s+if: (.*)", t)
    print(name, "writable" in m.group(1))
PY
)"
check "the prune and the save steps both wait for writable" "$([ "$save_if" = "$(printf 'prune True\nsave True')" ] && echo 0 || echo 1)"
echo "passed=$pass failed=$fail"
[ "$fail" -eq 0 ]
