#!/usr/bin/env python3
"""Names every test that ends within a small margin of a round limit (5, 10, 20, 30 or 60 s): something in it waited for a limit to run out.

Usage: test-limit-ends.py [--root DIR] [--tasks REGEX] [--known FILE] [--base-file FILE] [--margin SECONDS] [--list] [--report-only]

A test whose time is 10.01 s did not take ten seconds of work: a wait ran to its bound (a close that waits its linger, a probe of a
server nobody started that waits out its handshake, a settle on the real clock). The wait is either the library's, which an app feels
too, or the test's own, or the limit is what the test proves. Each deserves a decision, so a new one is red.

  root       where to look (default "."): every build/test-results/**/TEST-*.xml beneath it
  tasks      which results to read, by the name of the task's folder under test-results (default ".*"; a lane passes "^jvm")
  known      the tests that end at a limit today, each with the limit and why (default .github/test-limit-ends-known.txt):
               <fully.qualified.Class.method> | <limit seconds> | <reason>
             The list only shrinks: a line that is not in --base-file (the list as the base branch has it) is red, and so is a
             reason that is empty. A line whose test no longer ends at its limit is only told, since a lane that has no peer to wait for
             (the docker servers) cannot say it is stale; --list prints them, and a person removes them.
  base-file  the known list of the branch this one merges into; absent: no growth check
  report-only  name every problem as a warning and exit 0: the first rounds on CI, until the list holds what CI's own results show
  margin     how near a limit counts (default 0.15)

Exit status: 1 when a test at a limit is not on the list, or a line was added to it, or a line has no reason; 2 on a usage error or when
no result was found (a run that produced nothing is never read as "no test is at a limit").
"""
import argparse
import os
import re
import sys
import xml.etree.ElementTree as ET

LIMITS = (5, 10, 20, 30, 60)


def ended_at_a_limit(root, margin, tasks):
    """{test id: (seconds, limit)} for every testcase under root whose time is within margin of a limit; None when no result exists."""
    found, seen = {}, 0
    for base, _, files in os.walk(root):
        parts = base.split(os.sep)
        if "test-results" not in parts:
            continue
        below = parts[parts.index("test-results") + 1 :]
        if not below or not re.search(tasks, below[0]):
            continue
        for name in files:
            if not (name.startswith("TEST-") and name.endswith(".xml")):
                continue
            try:
                tree = ET.parse(os.path.join(base, name))
            except ET.ParseError:
                continue
            for case in tree.getroot().iter("testcase"):
                seen += 1
                try:
                    seconds = float(case.get("time", "0"))
                except ValueError:
                    continue
                for limit in LIMITS:
                    if abs(seconds - limit) <= margin:
                        method = re.sub(r"\[[^\]]*\]$", "", case.get("name", ""))
                        found[f"{case.get('classname', '')}.{method}"] = (seconds, limit)
    return found if seen else None


def known_list(path):
    """{test id: (limit, reason)}; a malformed line is a usage error."""
    out = {}
    if not os.path.exists(path):
        return out
    for n, line in enumerate(open(path), 1):
        if not line.strip() or line.lstrip().startswith("#"):
            continue
        parts = [p.strip() for p in line.rstrip("\n").split("|", 2)]
        if len(parts) != 3 or not parts[0] or not parts[1].isdigit():
            sys.exit(f"test-limit-ends: {path}:{n}: want '<Class.method> | <limit seconds> | <reason>'")
        out[parts[0]] = (int(parts[1]), parts[2])
    return out


def main():
    here = os.path.dirname(os.path.abspath(__file__))
    ap = argparse.ArgumentParser()
    ap.add_argument("--root", default=".")
    ap.add_argument("--tasks", default=".*")
    ap.add_argument("--known", default=os.path.join(here, "..", "test-limit-ends-known.txt"))
    ap.add_argument("--base-file")
    ap.add_argument("--margin", type=float, default=0.15)
    ap.add_argument("--list", action="store_true", help="also name the known lines whose test no longer ends at its limit")
    ap.add_argument("--report-only", action="store_true")
    a = ap.parse_args()
    ends = ended_at_a_limit(a.root, a.margin, a.tasks)
    if ends is None:
        print(f"test-limit-ends: no test result under {a.root}", file=sys.stderr)
        return 2
    known = known_list(a.known)
    problems = []
    for test, (seconds, limit) in sorted(ends.items()):
        if test not in known:
            problems.append(
                f"{test} took {seconds:.2f} s, within {a.margin} s of the {limit} s limit: something in it waits for a limit to run out. "
                "Find what waits (a thread dump while it runs, the flight recording): if the library waits although it could go on, fix it; "
                "if the test waits for nothing, repair the test; if the limit is what it proves, give it a short one; if a server is absent, "
                "look for it once and skip. Only then, and only for the third kind, add it to the known list with the reason."
            )
    for test, (limit, reason) in sorted(known.items()):
        if not reason:
            problems.append(f"{test} is on the known list with no reason")
    if a.base_file:
        base = known_list(a.base_file)
        for test in sorted(set(known) - set(base)):
            problems.append(f"{test} was added to the known list: the list only shrinks")
    if a.list:
        for test in sorted(set(known) - set(ends)):
            print(f"known, no longer at its limit here: {test}")
    print(f"test-limit-ends: {len(ends)} test(s) end at a limit, {len(known)} known, {len(problems)} problem(s)")
    for p in problems:
        level = "warning" if a.report_only else "error"
        print(f"::{level} title=Test ends at a limit::{p}" if os.environ.get("GITHUB_ACTIONS") else f"RED {p}")
    return 1 if problems and not a.report_only else 0


if __name__ == "__main__":
    sys.exit(main())
