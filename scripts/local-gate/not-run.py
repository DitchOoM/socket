#!/usr/bin/env python3
"""Records what a local-gate lane could not run, so a lane never reports it as passed or as a build failure.

  not-run.py named   <summary.json> <reason> <name>...     shards or suites that were not run, by name
  not-run.py blocked <summary.json> <results root> <marker> <label>
      failed test cases whose failure text holds <marker> did not run: a rig fault, not a test failure. They leave the
      failed total, are counted as not run, and are named by class. Prints "<not run> <still failed>" on one line.

The summary is the lane's junit-summary.json (schema of .github/scripts/junit-summary.py) plus a "not_run" list; the
junit-summary.md beside it gets a "NOT RUN" section.
"""
import glob
import json
import os
import sys
import xml.etree.ElementTree as ET


def load(path):
    try:
        with open(path) as f:
            return json.load(f)
    except (OSError, ValueError):
        return {"schema": 1, "verdict": "none", "totals": {"passed": 0, "failed": 0, "skipped": 0, "flaky": 0, "seconds": 0.0},
                "tasks": [], "failures": [], "failures_omitted": 0, "evidence": [], "job_url": "", "run_url": ""}


def save(path, data, lines):
    with open(path, "w") as f:
        json.dump(data, f, indent=1)
    md = os.path.splitext(path)[0] + ".md"
    with open(md, "a") as f:
        f.write("\n### NOT RUN\n\n" + "\n".join("- " + line for line in lines) + "\n")


def named(path, reason, names):
    data = load(path)
    data.setdefault("not_run", []).extend({"name": n, "reason": reason} for n in names)
    save(path, data, ["%s: %s" % (n, reason) for n in names])


def blocked(path, root, marker, label):
    classes, other, hit = {}, 0, 0
    for f in glob.glob(os.path.join(root, "**", "TEST-*.xml"), recursive=True):
        try:
            suite = ET.parse(f).getroot()
        except ET.ParseError:
            continue
        for tc in suite.iter("testcase"):
            for kind in ("failure", "error"):
                e = tc.find(kind)
                if e is None:
                    continue
                if marker in (e.get("message") or "") + (e.text or ""):
                    hit += 1
                    classes[tc.get("classname")] = classes.get(tc.get("classname"), 0) + 1
                else:
                    other += 1
                break
    data = load(path)
    t = data["totals"]
    t["failed"] = max(0, t["failed"] - hit)
    t["not_run"] = t.get("not_run", 0) + hit
    data["failures"] = [x for x in data.get("failures", []) if marker not in (x.get("message_head") or "")]
    if hit:
        shown = sorted(classes, key=lambda c: -classes[c])
        data.setdefault("not_run", []).append({"name": label, "reason": "%d test cases did not run (%d classes)" % (hit, len(classes)), "classes": shown})
        save(path, data, ["%s: %d test cases did not run, in %d classes (largest: %s)" % (label, hit, len(classes), ", ".join(shown[:5]))])
    print(hit, other)


if __name__ == "__main__":
    cmd = sys.argv[1] if len(sys.argv) > 1 else ""
    if cmd == "named" and len(sys.argv) >= 5:
        named(sys.argv[2], sys.argv[3], sys.argv[4:])
    elif cmd == "blocked" and len(sys.argv) == 6:
        blocked(*sys.argv[2:6])
    else:
        sys.exit(__doc__)
