#!/usr/bin/env python3
"""The only checks that stop a whole run: without them every job would fail the same way, or none could start.

1. Every workflow and composite action file parses as YAML.
2. Every local `uses: ./path` names a workflow or action that exists.
3. The scripts the version job needs exist (a run without a version builds nothing).

Everything else (script tests, source checks) runs beside the build and reports red without stopping it.
Usage: preflight-check.py [repo root]
"""
import glob, os, re, sys

try:
    import yaml
except ImportError:
    sys.exit("PyYAML is not installed")

root = sys.argv[1] if len(sys.argv) > 1 else "."
bad = []
files = sorted(glob.glob(f"{root}/.github/workflows/*.y*ml") + glob.glob(f"{root}/.github/actions/*/action.y*ml"))
for f in files:
    try:
        with open(f) as fh:
            yaml.safe_load(fh)
    except Exception as e:
        bad.append(f"{os.path.relpath(f, root)} does not parse: {str(e).splitlines()[0]}")
        continue
    for m in re.finditer(r"^\s*(?:-\s*)?uses:\s*(\./\S+)", open(f).read(), re.M):
        p = m.group(1).rstrip("'\"")
        target = os.path.join(root, p[2:])
        if p.startswith("./.github/workflows/"):
            ok = os.path.isfile(target)
        else:
            ok = os.path.isfile(target + "/action.yml") or os.path.isfile(target + "/action.yaml")
        if not ok:
            bad.append(f"{os.path.relpath(f, root)} uses {p}, which does not exist")
for need in (".github/scripts/ci-version.sh", ".github/workflows/compute-ci-version.yaml"):
    if not os.path.isfile(os.path.join(root, need)):
        bad.append(f"missing {need}, the run has no version")
if bad:
    for b in bad:
        print(f"::error title=Preflight::{b}")
    sys.exit(1)
print(f"ok: {len(files)} files parse, every local uses: resolves, version inputs present")
