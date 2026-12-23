#!/usr/bin/env python3
"""Every check of .github/ci-check-wiring.txt is still run by the workflow and job named there.

    ci-check-wiring.py [--wiring FILE] [--workflows DIR]

A line is `<check> | <workflow file> | <job key> | <text>`. The job must exist under `jobs:` in that workflow and hold a line that is
not a comment and contains the text. Exit 1 names each check that is lost, so a merge that drops a step, or a rename of a job, is red.
"""
import argparse
import os
import re
import sys


def jobs(path):
    """`{job key: its non-comment lines}` of the workflow's `jobs:` section."""
    text = open(path).read()
    if "\njobs:\n" not in text:
        return {}
    found, current = {}, None
    for line in text.split("\njobs:\n", 1)[1].split("\n"):
        m = re.match(r"^  ([A-Za-z0-9_-]+):\s*$", line)
        if m:
            current = m.group(1)
            found[current] = []
        elif current is not None and not line.strip().startswith("#"):
            found[current].append(line)
    return found


def entries(path):
    out = []
    for n, line in enumerate(open(path), 1):
        if not line.strip() or line.lstrip().startswith("#"):
            continue
        parts = [p.strip() for p in line.rstrip("\n").split(" | ")]
        if len(parts) != 4 or not all(parts):
            sys.exit(f"ci-check-wiring: {path}:{n}: want '<check> | <workflow> | <job> | <text>'")
        out.append(parts)
    return out


def main():
    here = os.path.dirname(os.path.abspath(__file__))
    ap = argparse.ArgumentParser()
    ap.add_argument("--wiring", default=os.path.join(here, "..", "ci-check-wiring.txt"))
    ap.add_argument("--workflows", default=os.path.join(here, "..", "workflows"))
    a = ap.parse_args()
    cache, problems, rows = {}, [], entries(a.wiring)
    if not rows:
        problems.append("the wiring list is empty")
    for check, workflow, job, text in rows:
        if workflow not in cache:
            p = os.path.join(a.workflows, workflow)
            cache[workflow] = jobs(p) if os.path.exists(p) else None
        j = cache[workflow]
        if j is None:
            problems.append(f"{check}: {workflow} does not exist")
        elif job not in j:
            problems.append(f"{check}: {workflow} has no job '{job}'")
        elif not any(text in line for line in j[job]):
            problems.append(f"{check}: job '{job}' of {workflow} no longer runs '{text}'")
    for p in problems:
        print(f"ci-check-wiring: LOST {p}")
    print(f"ci-check-wiring: {len(rows)} checks, {len(problems)} lost")
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())
