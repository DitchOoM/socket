#!/usr/bin/env python3
"""Test-count inventory per lane x module x test task, and the "TC" comparison of the alpha06 reorg.

  test-inventory.py collect ROOT [ROOT...] [-o FILE.tsv]
  test-inventory.py compare BEFORE.tsv AFTER.tsv

collect walks every ROOT for JUnit XML under build/test-results/<task>/ (JVM, JS, K/N, simulators) and
build/outputs/androidTest-results/ (AGP), and for the junit-summary.json files that CI uploads as
junit-summary-<lane>. ROOT is a checkout (lane "local") or a directory of downloaded CI artifacts, where
each artifact's top-level directory names the lane. The TSV has one row per lane, module, task:

  lane  module  task  executed  skipped  failed

executed = <testcase> elements that ran to a verdict (passed + failed), the same count junit-summary.py makes;
skipped are counted apart. Parameterised tests repeat an id, so ids are never de-duplicated. A junit-summary.json carries only the
lane's totals, so, unless it lists "tasks" (one row each, and the lane total is still written), it gives one row with module "(lane total)" and the task named after the CI job: it is how a
lane whose XML was not uploaded is still pinned. When a lane has both, both rows are written.

A TSV line starting with # is a comment (the baseline's provenance).

compare lists every key of BEFORE whose executed count dropped in AFTER and exits 1 if there is one. A key
that AFTER lacks is a drop to 0, never "not present": a target that vanished, a results directory that was
never written, and a lane that stopped running all read the same way, as 0 executed. A key only AFTER has is
new and fine. Exit 2 is a usage or input error (an unreadable TSV, an empty BEFORE), never silence.
"""
import argparse
import json
import os
import sys
import xml.etree.ElementTree as ET

HEADER = ["lane", "module", "task", "executed", "skipped", "failed"]
LANE_TOTAL = "(lane total)"


def task_of(rel):
    """(module, task) for a results file path relative to its root, or None when it is not under a results root."""
    parts = rel.replace("\\", "/").split("/")
    for i in range(1, len(parts) - 1):
        if parts[i - 1] == "build" and parts[i] == "test-results":
            start = i - 1
        elif parts[i - 2:i + 1] == ["build", "outputs", "androidTest-results"]:
            start = i - 2
        else:
            continue
        return "/".join(parts[:start]) or ".", "/".join(parts[i + 1:-1]) or parts[i]
    return None


def lane_of(rel, is_checkout):
    """Artifact directories name the lane by their first path component (a junit-summary- prefix is dropped,
    so a lane's XML and its summary share a name); a checkout is one lane."""
    if is_checkout:
        return "local"
    lane = rel.replace("\\", "/").split("/")[0]
    return lane[len("junit-summary-"):] if lane.startswith("junit-summary-") else lane


def strip_lane(rel, is_checkout):
    return rel if is_checkout else rel.replace("\\", "/").split("/", 1)[-1]


def outcome_of(case):
    if case.find("failure") is not None or case.find("error") is not None:
        return "failed"
    if case.find("skipped") is not None:
        return "skipped"
    return "passed"


def collect(roots):
    """{(lane, module, task): [executed, skipped, failed]} over every root."""
    seen = {}  # (lane, module, task) -> [outcome, ...]
    totals = {}
    summary_tasks = {}  # lane -> [(module, task, counts)] from its junit-summary.json
    for root in roots:
        if not os.path.isdir(root):
            raise SystemExit(f"error: {root} is not a directory")
        is_checkout = os.path.exists(os.path.join(root, "gradlew"))
        for dirpath, _, names in os.walk(root):
            for name in sorted(names):
                path = os.path.join(dirpath, name)
                rel = os.path.relpath(path, root)
                if name == "junit-summary.json":
                    t = read_summary(path)
                    if t:
                        lane = lane_of(rel, is_checkout)
                        totals[(lane, LANE_TOTAL, t[0])] = t[1]
                        summary_tasks.setdefault(lane, []).extend(t[2])
                    continue
                if not name.endswith(".xml"):
                    continue
                found = task_of(strip_lane(rel, is_checkout))
                if not found:
                    continue
                key = (lane_of(rel, is_checkout),) + found
                outcomes = seen.setdefault(key, [])
                try:
                    tree = ET.parse(path)
                except (ET.ParseError, OSError):
                    print(f"warning: unreadable {rel}", file=sys.stderr)
                    continue
                outcomes.extend(outcome_of(case) for case in tree.iter("testcase"))
    rows = dict(totals)
    for lane, listed in summary_tasks.items():
        for module, task, n in listed:
            if (lane, module, task) not in seen:  # the XML, when uploaded, is the fuller record
                rows[(lane, module, task)] = n
    for key, n in seen.items():
        rows[key] = [n.count("passed") + n.count("failed"), n.count("skipped"), n.count("failed")]
    return rows


def read_summary(path):
    """(job, [executed, skipped, failed], [(module, task, counts)]) of a junit-summary.json; the task list is empty
    in a record written before it carried "tasks"."""
    try:
        with open(path, encoding="utf-8") as f:
            d = json.load(f)
        t = d["totals"]
        tasks = [(x["module"], x["task"], [x["passed"] + x["failed"], x["skipped"], x["failed"]])
                 for x in d.get("tasks", [])]
        return d.get("job") or "?", [t["passed"] + t["failed"], t["skipped"], t["failed"]], tasks
    except (OSError, ValueError, KeyError, TypeError):
        print(f"warning: unreadable {path}", file=sys.stderr)
        return None


def write_tsv(rows, out):
    out.write("\t".join(HEADER) + "\n")
    for key in sorted(rows):
        out.write("\t".join(list(key) + [str(n) for n in rows[key]]) + "\n")


def read_tsv(path):
    try:
        with open(path, encoding="utf-8") as f:
            lines = [ln.rstrip("\n") for ln in f if ln.strip() and not ln.startswith("#")]
        if not lines or lines[0].split("\t") != HEADER:
            raise ValueError("header is not " + "\t".join(HEADER))
        rows = {}
        for ln in lines[1:]:
            c = ln.split("\t")
            rows[(c[0], c[1], c[2])] = [int(c[3]), int(c[4]), int(c[5])]
        return rows
    except (OSError, ValueError, IndexError) as e:
        raise SystemExit(f"error: {path}: {e}")


# Modules folded into another since the recorded baseline (docs/reorg/r0-test-inventory-alpha05.tsv).
FOLDED = {"socket-quic-quiche": "socket-quic", "socket-quic-default": "socket-quic"}


def folded(rows):
    """[rows] under today's module names, the counts of modules that became one added up."""
    out = {}
    for (lane, module, task), n in rows.items():
        key = (lane, FOLDED.get(module, module), task)
        out[key] = [a + b for a, b in zip(out.get(key, [0, 0, 0]), n)]
    return out


def compare(before, after):
    """[(key, executed before, executed after)] for every key whose executed count dropped; a missing key is 0."""
    return [(k, b[0], after.get(k, [0])[0]) for k, b in sorted(before.items()) if after.get(k, [0])[0] < b[0]]


def lane_totals(rows):
    """{lane: [executed, skipped, failed]}: the lane's junit-summary total when it has one (the XML of a lane may
    be a subset of its modules), else the sum of its XML rows. Never both, which would count twice."""
    out = {}
    for (lane, module, _), n in sorted(rows.items(), key=lambda kv: kv[0][1] != LANE_TOTAL):
        if module == LANE_TOTAL:
            out[lane] = list(n)
        elif lane not in out or not any(m == LANE_TOTAL and l == lane for (l, m, _) in rows):
            t = out.setdefault(lane, [0, 0, 0])
            out[lane] = [t[0] + n[0], t[1] + n[1], t[2] + n[2]]
    return out


def main(argv):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)
    c = sub.add_parser("collect")
    c.add_argument("roots", nargs="+")
    c.add_argument("-o", "--out")
    k = sub.add_parser("compare")
    k.add_argument("before")
    k.add_argument("after")
    a = ap.parse_args(argv)
    if a.cmd == "collect":
        rows = collect(a.roots)
        if not rows:
            print("error: no test results found under " + ", ".join(a.roots), file=sys.stderr)
            return 2
        if a.out:
            with open(a.out, "w", encoding="utf-8", newline="\n") as f:
                write_tsv(rows, f)
        else:
            write_tsv(rows, sys.stdout)
        for lane, t in sorted(lane_totals(rows).items()):
            print(f"{lane}\texecuted={t[0]}\tskipped={t[1]}\tfailed={t[2]}", file=sys.stderr)
        return 0
    before, after = folded(read_tsv(a.before)), folded(read_tsv(a.after))
    if not before:
        print("error: BEFORE has no rows", file=sys.stderr)
        return 2
    drops = compare(before, after)
    for (lane, module, task), b, n in drops:
        why = "MISSING" if (lane, module, task) not in after else "dropped"
        print(f"{why}\t{lane}\t{module}\t{task}\t{b} -> {n}")
    print(f"{len(drops)} of {len(before)} module x target rows lost executed tests")
    return 1 if drops else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
