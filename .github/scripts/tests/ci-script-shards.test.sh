#!/usr/bin/env bash
# review.yaml runs the script tests in parts. The part without names runs every test but the ones the other parts name: the two lists must
# be the same, or a test runs twice or nowhere.
set -u
here="$(cd "$(dirname "$0")" && pwd)"
out="$(python3 -I - "$here/../../workflows/review.yaml" "$here" <<'PY'
import os, re, sys
t = open(sys.argv[1]).read()
job = re.search(r"\n  ci-scripts:\n(.*?)(?=\n  [a-z0-9-]+:\n)", t, re.S)[1]
only = re.findall(r'^            only: "([^"]*)"$', job, re.M)
named = [n for o in only for n in o.split()]
left = re.search(r'ELSEWHERE: "([^"]*)"', job)[1].split()
bad = []
if only.count("") != 1: bad.append("exactly one part must take the rest")
if sorted(named) != sorted(left) or len(set(named)) != len(named): bad.append("the named parts and what the rest leaves out differ")
bad += [f"{n} does not exist" for n in named if not os.path.exists(f"{sys.argv[2]}/{n}.test.sh")]
print("; ".join(bad) or "ok")
PY
)"
[ "$out" = ok ] && { echo "ok: every script test runs in exactly one part"; echo "passed=1 failed=0"; } || { echo "FAIL: $out"; exit 1; }
