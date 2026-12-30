#!/usr/bin/env bash
# A check that runs BEFORE a job's tests must not stop the job: one stale line in test-elsewhere.txt cost run 5 the Linux native test
# results of the whole job. In build-linux.yaml and build-apple.yaml every step that runs one of those pure checks has an id and
# continue-on-error, and a later step of the same job reads that id's outcome and fails the job (so the check stays red).
set -uo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
wf="${CHECKS_BEFORE_TESTS_WORKFLOWS:-$here/../../workflows}"
pass=0 fail=0
check() { if [ "$2" -eq 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; printf '%s\n' "$OUT"; fail=$((fail + 1)); fi; }

scan() { python3 -I - "$@" <<'PY'
import re, sys
PURE = re.compile(r"test-coverage\.py|CoreDefaultsCheck\.java|checkSplitPackages|checkJarModules|checkResourceClashes|checkFfmFirstUse|checkClassInit|AndroidApiCheck\.java|apple-natives-check\.py")
bad = []
for path in sys.argv[1:]:
    jobs = re.split(r"\n(?=  [A-Za-z0-9_-]+:\n)", open(path).read())
    for job in jobs:
        name = job.split("\n", 1)[0].strip().rstrip(":")
        steps = re.split(r"\n(?=      - )", job)
        for n, st in enumerate(steps):
            code = "\n".join(l for l in st.split("\n") if not l.lstrip().startswith("#"))
            if not PURE.search(code) or st.split("\n")[0].lstrip().startswith("- name: Compile"):
                continue  # a compile head start is no verdict: the real invocation reports
            m = re.search(r"^        id: (\S+)", st, re.M)
            label = "%s: %s" % (name, st.split("\n")[0].strip()[:70])
            if not m:
                bad.append(label + " has no id"); continue
            if not re.search(r"^        continue-on-error: true", st, re.M):
                bad.append(label + " is not continue-on-error: the tests after it would not run")
            if not any("steps.%s.outcome" % m.group(1) in later for later in steps[n + 1:]):
                bad.append(label + " is never read by a later step: it could not turn the job red")
print("\n".join(bad))
sys.exit(1 if bad else 0)
PY
}

OUT="$(scan "$wf/build-linux.yaml" "$wf/build-apple.yaml" 2>&1)"; check "every pre-test check is continue-on-error with an id, and a later step reads it" "$([ $? -eq 0 ] && echo 0 || echo 1)"

tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
cp "$wf/build-linux.yaml" "$wf/build-apple.yaml" "$tmp/"
sed 's/^        continue-on-error: true # reported by the step.*$//' "$wf/build-linux.yaml" >"$tmp/build-linux.yaml"
OUT="$(scan "$tmp/build-linux.yaml" "$tmp/build-apple.yaml" 2>&1)"; check "without continue-on-error the scan names the steps" "$([ $? -ne 0 ] && printf '%s' "$OUT" | grep -q 'not continue-on-error' && echo 0 || echo 1)"

cp "$wf/build-linux.yaml" "$tmp/build-linux.yaml"
sed 's/steps\.pre_coverage\.outcome/steps.other.outcome/g' "$wf/build-apple.yaml" >"$tmp/build-apple.yaml"
OUT="$(scan "$tmp/build-linux.yaml" "$tmp/build-apple.yaml" 2>&1)"; check "a check nobody reads is named" "$([ $? -ne 0 ] && printf '%s' "$OUT" | grep -q 'never read' && echo 0 || echo 1)"

echo "passed=$pass failed=$fail"; [ "$fail" -eq 0 ]
