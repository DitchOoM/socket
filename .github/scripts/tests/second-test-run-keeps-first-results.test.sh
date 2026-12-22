#!/usr/bin/env bash
# A Test task empties its result directories when it runs, and `clean<Name>Test` does it on purpose: the h2spec step's `:http2:cleanJvmTest`
# erased the whole module's results before the artifact was taken (run 51046758225: two H2SpecRealTest rows left of :http2:jvmTest).
# Forbidden in every workflow: (1) a clean...Test task, unless the same step copies test-results away first; (2) a test task a job already ran
# in an earlier step and runs again without -PtestResultsLabel=<label>, which sends that run's results to test-results/<task>@<label>.
# junit-summary.py then reads the label as the same task.
set -u
here="$(cd "$(dirname "$0")" && pwd)"
dir="${WORKFLOWS_DIR:-$here/../../workflows}"
pass=0 fail=0
check() { if [ "$2" = 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; fail=$((fail + 1)); fi; }
res="$(python3 -I - "$dir" "$here/../junit-summary.py" <<'PY'
import collections, glob, os, re, sys
bad_clean, bad_rerun = [], []
for p in sorted(glob.glob(os.path.join(sys.argv[1], "*.y*ml"))):
    t = open(p).read()
    jobs = re.split(r"\n  ([a-z0-9][a-z0-9-]*):\n(?=    (?:name|runs-on|needs|if|uses|timeout|strategy|permissions|env|steps)\b)", t)
    for k in range(1, len(jobs), 2):
        job, body = jobs[k], jobs[k + 1]
        seen = {}
        for s in re.split(r"\n      - ", body):
            step = re.match(r"(?:name: )?([^\n]*)", s).group(1)[:60]
            code = "\n".join(l for l in s.split("\n") if not l.strip().startswith("#"))
            code = code.replace("\\\n", " ")
            if not re.search(r"gradlew|gradle-retry", code):
                continue
            if re.search(r"[:\w]*\bclean\w*Test\b", code) and "test-results" not in code:
                bad_clean.append("%s:%s:%s" % (os.path.basename(p), job, step))
            labelled = "testResultsLabel" in code
            for m in re.finditer(r"(?:gradlew|gradle-retry\.sh)([^\n]*)", code):
                for w in set(re.findall(r"(?<![\w.=\-$%])(:?[\w:-]*[Tt]est)\b(?![\w.-])", m.group(1))):
                    if w in ("test", "Test") or re.match(r"clean|assemble|compile", w.split(":")[-1]):
                        continue
                    if w in seen and seen[w] != step and not labelled:
                        bad_rerun.append("%s:%s:%s reruns %s (first in '%s')" % (os.path.basename(p), job, step, w, seen[w]))
                    seen.setdefault(w, step)
print("clean=" + ("none" if not bad_clean else "; ".join(bad_clean)))
print("rerun=" + ("none" if not bad_rerun else "; ".join(bad_rerun)))
src = open(sys.argv[2]).read()
print("summary=" + ("yes" if '@.*' in src else "no"))
PY
)"
get() { printf '%s\n' "$res" | sed -n "s/^$1=//p"; }
check "no workflow step runs a clean...Test task without copying results away ($(get clean))" "$([ "$(get clean)" = none ] && echo 0 || echo 1)"
check "a test task run twice in a job labels its later run ($(get rerun))" "$([ "$(get rerun)" = none ] && echo 0 || echo 1)"
check "junit-summary.py reads a labelled results directory as its task" "$([ "$(get summary)" = yes ] && echo 0 || echo 1)"
echo "passed=$pass failed=$fail"
[ "$fail" -eq 0 ]
