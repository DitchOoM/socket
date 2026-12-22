#!/usr/bin/env bash
# The preflight job: review.yaml and alpha.yaml route every other job behind it, and it stops a run ONLY for what makes it worthless
# (workflow parse, local uses, version inputs). Script tests and source checks must not be in it: a red one used to stop the whole
# run (run 6 built nothing because of gradle-continue.test.sh). The checker is exercised on a good tree and on three broken ones.
set -u
here="$(cd "$(dirname "$0")" && pwd)"
root="${PREFLIGHT_ROOT:-$here/../../..}"
pass=0 fail=0
check() { if [ "$2" = 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; fail=$((fail + 1)); fi; }
res="$(python3 -I - "$root" <<'PY' 2>&1
import re, sys
root = sys.argv[1]
w = root + "/.github/workflows/"
def job_block(text, name):
    m = re.search(r"\n  " + re.escape(name) + r":\n((?:    [^\n]*\n|\s*\n)*)", text)
    return m.group(1) if m else None
bad = []
pre = open(w + "preflight.yaml").read()
m = re.search(r"timeout-minutes: (\d+)", pre)
if not m or int(m.group(1)) > 3:
    bad.append("preflight.yaml: timeout-minutes above 3")
if "workflow_call" not in pre:
    bad.append("preflight.yaml is not reusable")
if "preflight-check.py" not in pre:
    bad.append("preflight.yaml does not run preflight-check.py")
for stop in ("CoreDefaultsCheck", "OptionsGrowthCheck", ".test.sh", "run-preflight-tests"):
    if stop in re.sub(r"(?m)^\s*#.*$", "", pre):
        bad.append("preflight.yaml runs " + stop + ": that belongs beside the build, not in front of it")
for f, gate in (("review.yaml", "version"), ("alpha.yaml", "plan")):
    t = open(w + f).read()
    if not job_block(t, "preflight") or "preflight.yaml" not in t:
        bad.append(f + ": no preflight job")
    b = job_block(t, gate)
    if not b or not re.search(r"needs:\s*(\[[^\]]*\bpreflight\b[^\]]*\]|preflight\s*\n)", b):
        bad.append(f + ": job '" + gate + "' does not wait for preflight")
    if "source-checks.yaml" not in t:
        bad.append(f + ": no source-checks job")
print("\n".join(bad) if bad else "ok")
PY
)"
check "preflight is short, reusable, runs only the worthless-run checks, and review/alpha wait for it${res:+ ($res)}" "$([ "$res" = ok ] && echo 0 || echo 1)"
# The checker itself needs PyYAML (the runner has it); skip the behaviour checks where it is absent.
if python3 -I -c 'import yaml' 2>/dev/null; then
  chk="$root/.github/scripts/preflight-check.py"
  fx="$(mktemp -d)"; mkdir -p "$fx/.github/workflows" "$fx/.github/scripts" "$fx/.github/actions/a"
  cp "$root/.github/scripts/ci-version.sh" "$fx/.github/scripts/"; : > "$fx/.github/workflows/compute-ci-version.yaml"
  printf 'name: a\non: push\njobs:\n  j:\n    uses: ./.github/workflows/compute-ci-version.yaml\n' > "$fx/.github/workflows/a.yaml"
  python3 -I "$chk" "$fx" > /dev/null 2>&1; check "the checker passes a good tree" "$([ $? -eq 0 ] && echo 0 || echo 1)"
  printf 'name: [unclosed\n' > "$fx/.github/workflows/b.yaml"
  python3 -I "$chk" "$fx" 2>&1 | grep -q 'b.yaml does not parse'; check "the checker names a workflow that does not parse" "$([ $? -eq 0 ] && echo 0 || echo 1)"
  rm "$fx/.github/workflows/b.yaml"
  printf 'name: c\non: push\njobs:\n  j:\n    uses: ./.github/workflows/nope.yaml\n' > "$fx/.github/workflows/c.yaml"
  python3 -I "$chk" "$fx" 2>&1 | grep -q 'nope.yaml, which does not exist'; check "the checker names a local uses that is missing" "$([ $? -eq 0 ] && echo 0 || echo 1)"
  rm "$fx/.github/workflows/c.yaml" "$fx/.github/scripts/ci-version.sh"
  python3 -I "$chk" "$fx" 2>&1 | grep -q 'ci-version.sh'; check "the checker names a missing version input" "$([ $? -eq 0 ] && echo 0 || echo 1)"
  rm -rf "$fx"
else
  echo "skip: PyYAML absent, checker behaviour not exercised here"
fi
echo "passed=$pass failed=$fail"
[ "$fail" -eq 0 ]
