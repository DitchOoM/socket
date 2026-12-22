#!/usr/bin/env bash
# One ktlint line in a module's linuxMain failed "Run checks and tests" and, because every later step had the default
# `if: success()`, skipped the de_DE phrase tables, the netns route tests, h3spec and h2spec (run 50941305898). Those steps run
# whenever the step before them ran (its outcome is not 'skipped'), and lint is a job of its own that needs nothing before it.
set -u
here="$(cd "$(dirname "$0")" && pwd)"
wf="${CI_LINT_FIRST_WORKFLOW:-$here/../../workflows/build-linux.yaml}"
pass=0 fail=0
check() { if [ "$2" = 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; fail=$((fail + 1)); fi; }
res="$(python3 -I - "$wf" <<'PY'
import re, sys
text = open(sys.argv[1]).read()
steps = re.split(r'\n(?=      - (?:name|uses): )', text)
def step(name):
    for s in steps:
        if re.match(r'      - name: ' + re.escape(name) + r'\s*\n', s):
            return s
    return None
bad = []
need = ["OS error phrase tables under a translated locale (de_DE)",
        "NetworkMonitor route resolution — netns integration (Linux)",
        "Wi-Fi link-kind classification — mac80211_hwsim (Linux, best-effort)",
        "HTTP/3 conformance (h3spec vs withHttp3Server)",
        "HTTP/2 conformance (h2spec vs H2Server)"]
chk = step("Run checks and tests")
if chk is None or not re.search(r'\n        id: checks\n', chk):
    bad.append("the test step has no id 'checks'")
for n in need:
    s = step(n)
    if s is None:
        bad.append("missing step: " + n)
    elif "steps.checks.outcome != 'skipped'" not in s or "!cancelled()" not in s:
        bad.append("still skipped by a red test step: " + n)
if not re.search(r'\n  lint:\n    name: "[^"]*"\n(?:    [^\n]*\n)*?    runs-on: ', text):
    bad.append("no lint job")
else:
    m = re.search(r'\n  lint:\n((?:    [^\n]*\n|      [^\n]*\n|\s*\n)*)', text)
    body = m.group(1)
    if re.search(r'^    needs:', body, re.M):
        bad.append("the lint job waits for another job")
    if 'ktlintCheck' not in body or 'ktlintKotlinScriptCheck' not in body:
        bad.append("the lint job does not run ktlintCheck and ktlintKotlinScriptCheck")
print("\n".join(bad) if bad else "ok")
PY
)"
check "later steps run after a red test step, and lint is its own job without needs${res:+ ($res)}" "$([ "$res" = ok ] && echo 0 || echo 1)"
echo "passed=$pass failed=$fail"
[ "$fail" -eq 0 ]
