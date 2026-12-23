#!/usr/bin/env python3
"""Whether every allocation gate the build declares left a result. A gate that did not run looks like a gate that passed: `:http`'s was red on
every head for three runs and no job said so, because the job that ran it was cut short by another task's hang (runs 51093711410 to
51105345096), and eight more stood behind a step that a red native test skips.

Usage: allocation-gates.py --declared FILE [--declared FILE ...] --elsewhere FILE [--scope SCOPE] (--xml DIR | --summaries DIR)

  declared   what scripts/allocation-gates.init.gradle wrote in this run: `gate <task path> <classes>`, from Gradle itself; once per host
             (a Linux host does not declare the Mac's native gates), joined
  elsewhere  .github/allocation-gates-elsewhere.txt: `<task path> | <kind> | <reason>`; kind is
               job:<name>  another job runs it: expected in the run, not in the scope of the job that checks its own results
               none        no job of this run runs it, for the reason given
  scope      `job` (default): the gates this job runs itself; `run`: every gate of the run, the ones of other jobs too
  xml        a checkout whose **/build/test-results/<task>/ holds the JUnit files (what the job itself wrote)
  summaries  the run's junit-summary-* artifacts (review.yaml's run summary)

A gate counts when at least one of its tests passed or failed; one with skipped tests only did not measure. Exit 1 when a gate is missing,
when the elsewhere list names a task the build does not have, or when nothing was declared. Prints Markdown.
"""
import argparse, json, os, re, sys
import xml.etree.ElementTree as ET


def read_declared(paths):
    """The gates of all hosts, joined. A host that did not compile a module's tests says `uncompiled`; the one that did knows better."""
    out, bad = {}, []
    for path in paths:
        got = {}
        if os.path.exists(path):
            for line in open(path):
                f = line.split()
                if len(f) == 3 and f[0] == "gate":
                    got[f[1]] = f[2]
        if not got:
            bad.append(f"the list of gates {os.path.basename(path)} is missing or empty: nothing proves that the gates of that host ran")
        for task, classes in got.items():
            if task not in out or not out[task].isdigit() and (classes.isdigit() or classes == "?"):
                out[task] = classes
    return out, bad


def read_elsewhere(path):
    out, bad = {}, []
    for n, line in enumerate(open(path), 1):
        line = line.split("#", 1)[0].strip()
        if not line:
            continue
        f = [x.strip() for x in line.split("|")]
        if len(f) != 3 or not (f[1] == "none" or f[1].startswith("job:")) or len(f[2]) < 10:
            bad.append(f"line {n} of the elsewhere list is not `<task> | job:<name> or none | <reason>`: {line}")
        else:
            out[f[0]] = (f[1], f[2])
    return out, bad


def add(got, task, ran, skipped):
    a = got.setdefault(task, [0, 0])
    a[0] += ran
    a[1] += skipped


def from_xml(root):
    got = {}
    for dirpath, dirs, names in os.walk(root):
        dirs[:] = [d for d in dirs if d not in (".git", "node_modules", ".gradle")]
        m = re.search(r"(?:^|/)((?:[^/]+/)?)build/test-results/([^/@]+)(?:@[^/]*)?$", os.path.relpath(dirpath, root).replace(os.sep, "/"))
        if not m or not re.search("(?i)alloc", m[2]):
            continue
        for name in names:
            if name.endswith(".xml"):
                t = ET.parse(os.path.join(dirpath, name)).getroot()
                tests, skipped = int(t.get("tests", 0)), int(t.get("skipped", 0))
                add(got, f":{m[1].rstrip('/')}:{m[2]}".replace("::", ":"), tests - skipped, skipped)
    return got


def from_summaries(root):
    got = {}
    for dirpath, _, names in os.walk(root):
        if "junit-summary.json" in names:
            try:
                d = json.load(open(os.path.join(dirpath, "junit-summary.json"), encoding="utf-8"))
            except ValueError:
                continue
            for t in d.get("tasks", []):
                task = t["task"].split("@")[0]
                if re.search("(?i)alloc", task):
                    add(got, f":{t['module'].strip(':')}:{task}".replace("::", ":"), t["passed"] + t["failed"], t["skipped"])
    return got


def check(declared, elsewhere, got, scope):
    bad, ran, left = [], [], []
    for task in sorted(set(elsewhere) - set(declared)):
        bad.append(f"`{task}` is in the elsewhere list and the build has no such task")
    for task, classes in sorted(declared.items()):
        kind, reason = elsewhere.get(task, ("", ""))
        if kind == "none":
            left.append(f"`{task}`: {reason}")
        elif kind and scope == "job":
            continue
        elif classes == "uncompiled":
            bad.append(f"`{task}`: its test classes were not compiled when the gates were listed, so nothing says whether it has one")
        elif classes == "0":
            continue  # every module has the task; this one has no gate class
        elif got.get(task, [0, 0])[0] > 0:
            ran.append(task)
        else:
            why = f"only skipped tests ({got[task][1]})" if task in got else "no result"
            bad.append(f"`{task}`: {why}, {classes} gate class(es)" + (f", expected from {kind[4:]}" if kind else ""))
    return bad, ran, left


def main(argv):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--declared", required=True, action="append")
    ap.add_argument("--elsewhere", required=True)
    ap.add_argument("--scope", choices=("job", "run"), default="job")
    ap.add_argument("--absent", action="append", default=[], metavar="REGEX|REASON", help="gates whose job this run does not have (a quick run), with the reason")
    src = ap.add_mutually_exclusive_group(required=True)
    src.add_argument("--xml")
    src.add_argument("--summaries")
    a = ap.parse_args(argv)
    elsewhere, bad = read_elsewhere(a.elsewhere)
    got = from_xml(a.xml) if a.xml else from_summaries(a.summaries)
    declared, missing = read_declared(a.declared)
    for rule in a.absent:
        rx, _, reason = rule.rpartition("|")
        elsewhere.update({t: ("none", reason) for t in declared if re.fullmatch(rx, t)})
    more, ran, left = check(declared, elsewhere, got, a.scope)
    bad += missing + more
    out = [f"## {'❌' if bad else '✅'} Allocation gates: {len(ran)} ran" + (f", {len(bad)} did NOT" if bad else ""), ""]
    out += [f"- ❌ {b}" for b in bad] + ([""] if bad else [])
    if left:
        out += ["Left out of this run on purpose:", ""] + [f"- {x}" for x in left] + [""]
    print("\n".join(out))
    for b in bad:
        print("::error title=Allocation gate did not run::" + b.replace("`", ""), file=sys.stderr)
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
