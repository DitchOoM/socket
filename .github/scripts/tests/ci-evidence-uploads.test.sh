#!/usr/bin/env bash
# Every workflow step that uploads a core-flight folder must run when the job FAILS, is CANCELLED or TIMES OUT: its `if:` has `always()`
# or `cancelled()` without a leading `!`. `failure()` alone skips a cancel and a timeout (where a hung run is killed, which is when the
# evidence matters most); `!cancelled()` skips exactly those too. Planted: the check is run on a copy with one broken step and must fail.
set -euo pipefail
cd "$(dirname "$0")/../../.."
check() {
  python3 -I - "$@" <<'PY'
import glob, re, sys
bad = []
for f in sorted(glob.glob(sys.argv[1] + '/*.y*ml')):
    lines = open(f).read().split('\n')
    for i, l in enumerate(lines):
        if 'upload-artifact@' not in l:
            continue
        j = i
        while j > 0 and not re.match(r'\s*- (name|uses):', lines[j]):
            j -= 1
        head = lines[j:i + 1]
        tail = lines[i + 1:i + 40]
        body = []
        step_indent = len(lines[j]) - len(lines[j].lstrip())
        for t in tail:  # the step's own lines: up to the next line at the step's own indent or less
            if t.strip() and len(t) - len(t.lstrip()) <= step_indent:
                break
            body.append(t)
        if 'core-flight' not in '\n'.join(body):
            continue
        cond = ''
        for t in head + body:
            m = re.match(r'\s*if:\s*(.*)', t)
            if m:
                cond = m.group(1)
        runs_on_cancel = bool(re.search(r'always\(\)', cond)) or bool(re.search(r'(?<!!)cancelled\(\)', cond))
        if not runs_on_cancel:
            bad.append(f'{f}:{j + 1}: uploads core-flight but its condition `{cond or "(success only)"}` skips a cancelled or timed-out job')
print('\n'.join(bad))
sys.exit(1 if bad else 0)
PY
}
check .github/workflows || { echo "FAIL ci-evidence-uploads"; exit 1; }
# The planted case: a lane that uploads only on failure() must be caught.
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
cat > "$tmp/planted.yaml" <<'YAML'
jobs:
  t:
    steps:
      - name: Keep evidence
        if: failure()
        uses: actions/upload-artifact@abc # v7
        with:
          name: x
          path: |
            **/build/core-flight/
YAML
if check "$tmp" > /dev/null 2>&1; then echo "FAIL ci-evidence-uploads: the planted failure()-only upload was not caught"; exit 1; fi
echo "PASS ci-evidence-uploads"
