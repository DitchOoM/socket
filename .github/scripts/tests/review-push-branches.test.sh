#!/usr/bin/env bash
#
# Which pushed branches start the whole review run: a ci/<name> does, a ci/<name>-probe and a measure/<name> do not. Two probe
# branches once took a full run each, macOS runners and all, beside a release.
set -euo pipefail
cd "$(dirname "$0")/../../.."
python3 -I - <<'P'
import re, sys
text = open(".github/workflows/review.yaml").read()
block = re.search(r"\n  push:\n    branches:\n((?:      - .*\n)+)", text)
if not block:
    sys.exit("FAIL: review.yaml has no push branch filter")
patterns = [line.strip()[2:].strip("'\"") for line in block[1].splitlines()]

def matches(pattern, name):
    parts = re.split(r"(\*\*|\*)", pattern)
    body = "".join(".*" if p == "**" else "[^/]*" if p == "*" else re.escape(p) for p in parts)
    return re.fullmatch(body, name) is not None

def starts(name):  # GitHub's rule: the last pattern that matches decides
    answer = False
    for p in patterns:
        if matches(p.removeprefix("!"), name):
            answer = not p.startswith("!")
    return answer

expected = {"ci/a11-full-17": True, "ci/deep/name": True, "ci/a10-herd-probe": False, "ci/deep/x-probe": False,
            "measure/herd": False, "integrate/5.0-alpha11": False, "main": False}
bad = [f"{n} {'starts' if starts(n) else 'does not start'} a run" for n, want in expected.items() if starts(n) != want]
if bad:
    sys.exit("FAIL: " + "; ".join(bad))
print("ok: a probe's push starts no review run")
P
