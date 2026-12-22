#!/usr/bin/env bash
# The preflight job: review.yaml and alpha.yaml route every other job behind it, it stays a short job, and each script test it
# runs exists and has a measured time (".github/preflight-tests.txt": `<seconds> <file>` per line, the sum within the budget).
set -u
here="$(cd "$(dirname "$0")" && pwd)"
root="${PREFLIGHT_ROOT:-$here/../../..}"
pass=0 fail=0
check() { if [ "$2" = 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; fail=$((fail + 1)); fi; }
wf="$root/.github/workflows"
python3 -I - "$root" <<'PY' > /tmp/preflight-test.$$ 2>&1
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
for need in ("CoreDefaultsCheck", "OptionsGrowthCheck", "preflight-tests.txt"):
    if need not in pre:
        bad.append("preflight.yaml does not run " + need)
for f, gate in (("review.yaml", "version"), ("alpha.yaml", "plan")):
    t = open(w + f).read()
    if not job_block(t, "preflight") or "preflight.yaml" not in t:
        bad.append(f + ": no preflight job")
    b = job_block(t, gate)
    if not b or not re.search(r"needs:\s*(\[[^\]]*\bpreflight\b[^\]]*\]|preflight\s*\n)", b):
        bad.append(f + ": job '" + gate + "' does not wait for preflight")
print("\n".join(bad) if bad else "ok")
PY
res="$(cat /tmp/preflight-test.$$)"; rm -f /tmp/preflight-test.$$
check "preflight is short, reusable, runs the checks, and review/alpha wait for it${res:+ ($res)}" "$([ "$res" = ok ] && echo 0 || echo 1)"
list="$root/.github/preflight-tests.txt"
total=0 missing=""
while read -r secs t; do
  case "$secs" in ''|'#'*) continue ;; esac
  [ -f "$root/.github/scripts/tests/$t" ] || missing="$missing $t"
  total=$((total + secs))
done < "$list"
check "every preflight script test exists${missing:+ (missing:$missing)}" "$([ -z "$missing" ] && echo 0 || echo 1)"
check "the measured seconds of the preflight script tests sum to at most 60 (is $total)" "$([ "$total" -le 60 ] && echo 0 || echo 1)"
echo "passed=$pass failed=$fail"
[ "$fail" -eq 0 ]
