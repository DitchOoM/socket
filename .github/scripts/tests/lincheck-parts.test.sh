#!/usr/bin/env bash
# :io's model checks run in parts, one CI job each (-PioLincheckPart=<part>/<parts>, dealt out by build.gradle.kts). Every part from 1 to
# <parts> has exactly one job, and no job runs :io's checks whole beside them: else checks are left out, or run twice, and every job is green.
set -u
here="$(cd "$(dirname "$0")" && pwd)"
wf="${LINUX_WORKFLOW:-$here/../../workflows/build-linux.yaml}"
out="$(python3 -I - "$wf" <<'PY'
import re, sys
runs = [l for l in re.findall(r'tasks: "([^"]*)"', open(sys.argv[1]).read()) if ":io:lincheckTest" in l.split()]
parts = [re.search(r"-PioLincheckPart=(\d+)/(\d+)", l) for l in runs]
if not runs or (len(runs) > 1 and None in parts):
    print("a job runs :io's checks with no part beside others, or none runs them")
elif None not in parts and (len({p[2] for p in parts}) != 1 or sorted(int(p[1]) for p in parts) != list(range(1, int(parts[0][2]) + 1))):
    print("parts: " + " ".join(f"{p[1]}/{p[2]}" for p in parts))
else:
    print(f"ok {len(runs)} job(s)")
PY
)"
case "$out" in ok*) echo "ok: $out"; echo "passed=1 failed=0" ;; *) echo "FAIL: $out"; echo "passed=0 failed=1"; exit 1 ;; esac
