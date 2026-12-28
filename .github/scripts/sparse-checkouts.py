#!/usr/bin/env python3
"""A job that checks out only some files has every script it runs.

A `sparse-checkout` lists files by hand, and a local action (`uses: ./.github/actions/x`) brings scripts of its own that the list has to name
as well. One was missing (`jdk-source.sh`, behind `setup-jdk`), and the job ended with exit code 127 in its first minute.

An error names the workflow, the job and the file: a script under `.github/scripts/`, `.github/actions/` or `scripts/` that the job's steps, or
the local actions they use, name after the checkout, that exists in the repository and that no line of the list covers.

Usage: sparse-checkouts.py [repo root]
"""
import glob, os, re, sys

try:
    import yaml
except ImportError:
    sys.exit("PyYAML is not installed")

root = sys.argv[1] if len(sys.argv) > 1 else "."
SCRIPT = re.compile(r"(?<![\w-])(\.github/scripts/[\w./-]+|scripts/[\w./-]+)")


def scripts_in(step):
    """The scripts a step names, those of a local action (and of the local actions it uses) included."""
    text = " ".join([str(step.get("run", "")), *map(str, (step.get("env") or {}).values()), *map(str, (step.get("with") or {}).values())])
    found = {m.rstrip(".") for m in SCRIPT.findall(text)}
    uses = str(step.get("uses", ""))
    if uses.startswith("./"):
        folder = uses[2:]
        found.add(folder)
        for name in ("action.yml", "action.yaml"):
            path = os.path.join(root, folder, name)
            if os.path.exists(path):
                for inner in (yaml.safe_load(open(path)).get("runs") or {}).get("steps") or []:
                    found |= scripts_in(inner)
    return found


def covered(path, lines):
    return any(path == line or path.startswith(line.rstrip("/") + "/") or line in ("/*", "*") for line in lines)


errors, looked = [], 0
for path in sorted(glob.glob(os.path.join(root, ".github/workflows/*.y*ml"))):
    for job, body in (yaml.safe_load(open(path)).get("jobs") or {}).items():
        lines = None
        for step in body.get("steps") or []:
            if "actions/checkout@" in str(step.get("uses", "")):
                given = step.get("with") or {}
                if given.get("path") or given.get("repository"):
                    continue
                sparse = given.get("sparse-checkout")
                lines = [l.strip().lstrip("/") or l for l in str(sparse).split("\n") if l.strip()] if sparse else None
                looked += bool(sparse)
                continue
            if lines is None:
                continue
            for script in sorted(scripts_in(step)):
                if os.path.exists(os.path.join(root, script)) and not covered(script, lines):
                    errors.append(f"{os.path.basename(path)}: job `{job}` runs `{script}`, which its sparse-checkout does not bring")

for error in dict.fromkeys(errors):
    print(f"::error title=Sparse checkout::{error}")
if errors:
    sys.exit(1)
print(f"ok: {looked} sparse checkouts bring what their jobs run")
