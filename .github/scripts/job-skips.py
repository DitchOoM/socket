#!/usr/bin/env python3
"""No job is skipped without anybody having said so.

GitHub skips a job as soon as ANY job before it was skipped, however far back, unless its own `if` holds a status function (`!cancelled()`,
`always()`, `failure()`). The run stays green. An alpha dry run staged nothing that way: `reuse`, three jobs earlier, runs in partial runs
only, and `validate`, `coordinates` and `stage` had a plain `if` (run 51227094675).

An error, naming both jobs: a job without a status function that has, however far back, a job which may be skipped in a run where nothing
fails. That is one with an `if` that asks for more than this job's own `if` does. The remedy is to say what the job needs:

    if: ${{ !cancelled() && <its condition> && needs.<job>.result == 'success' }}

or, where the skip is meant, a line in .github/job-skips.txt: `<workflow> <job> <job before it> <why it is meant>`. A line that is not
needed any more is an error too.

Usage: job-skips.py [repo root]
"""
import glob, os, re, sys

try:
    import yaml
except ImportError:
    sys.exit("PyYAML is not installed")

root = sys.argv[1] if len(sys.argv) > 1 else "."
STATUS = re.compile(r"\b(always|cancelled|failure)\s*\(\s*\)")
# What holds in every run where nothing fails and nothing is cancelled. A result asked for by name says nothing of its own: whether that
# job can be skipped is judged at that job.
GIVEN = re.compile(r"^(!\s*cancelled\(\)|always\(\)|success\(\)|true)$")
RESULT = re.compile(r"needs\.[\w-]+\.result\s*(==|!=)\s*'(\w+)'")


def given(part):
    if GIVEN.match(part):
        return True
    results = RESULT.findall(part)
    only_results = not RESULT.sub("", part).strip("()| ")
    return only_results and any(r == ("==", "success") or (r[0] == "!=" and r[1] != "success") for r in results)


def conditions(job):
    """The parts of a job's `if` that must all hold: it is split at each `&&` outside brackets."""
    text = str(job.get("if", "true")).strip()
    text = " ".join(re.sub(r"^\$\{\{(.*)\}\}$", r"\1", text, flags=re.S).split())
    parts, depth, start, i, quoted = [], 0, 0, 0, False
    while i < len(text):
        c = text[i]
        if c == "'":
            quoted = not quoted
        elif not quoted and c in "([":
            depth += 1
        elif not quoted and c in ")]":
            depth -= 1
        elif not quoted and depth == 0 and text.startswith("||", i):
            return [text]
        elif not quoted and depth == 0 and text.startswith("&&", i):
            parts.append(text[start:i].strip())
            start = i = i + 2
            continue
        i += 1
    parts.append(text[start:].strip())
    return [p for p in parts if not given(p)]


def needs(job):
    n = job.get("needs") or []
    return [n] if isinstance(n, str) else n


meant, bad, found = {}, [], set()
listing = os.path.join(root, ".github/job-skips.txt")
if os.path.exists(listing):
    for number, line in enumerate(open(listing), 1):
        if line.strip() and not line.startswith("#"):
            words = line.split(None, 3)
            if len(words) < 4:
                bad.append(f"job-skips.txt:{number}: a line is `<workflow> <job> <job before it> <why>`")
            else:
                meant[tuple(words[:3])] = number

count = 0
for path in sorted(glob.glob(f"{root}/.github/workflows/*.y*ml")):
    workflow = os.path.basename(path)
    jobs = (yaml.safe_load(open(path)) or {}).get("jobs") or {}
    for name, job in jobs.items():
        count += 1
        if STATUS.search(str(job.get("if", ""))):
            continue
        own = set(conditions(job))
        before, todo = {}, [(n, [n]) for n in needs(job)]
        while todo:
            n, way = todo.pop(0)
            if n not in before and n in jobs:
                before[n] = way
                todo += [(m, way + [m]) for m in needs(jobs[n])]
        for n, way in before.items():
            more = [c for c in conditions(jobs[n]) if c not in own]
            if not more:
                continue
            key = (workflow, name, n)
            found.add(key)
            if key not in meant:
                through = f" (through {', '.join(way[:-1])})" if len(way) > 1 else ""
                bad.append(f"{workflow}: `{name}` is silently skipped whenever `{n}`{through} is: `{n}` runs only if {' && '.join(more)}")
for key, number in meant.items():
    if key not in found:
        bad.append(f"job-skips.txt:{number}: `{key[1]}` of {key[0]} is not skipped with `{key[2]}` any more; remove the line")
if bad:
    for b in bad:
        print(f"::error title=Skipped jobs::{b}")
    sys.exit(1)
print(f"ok: {count} jobs, {len(found)} skipped with a job before them, each with its reason")
