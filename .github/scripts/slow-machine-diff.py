#!/usr/bin/env python3
"""Compares two runs of the same tests, one ordinary and one on a throttled machine, and lists every test whose verdict changed.

Usage: slow-machine-diff.py --ordinary DIR --slow DIR [--limit-seconds-from-message] [--report-only] [--json-out FILE]

A test whose verdict changes when only the machine gets slower depends on how fast the machine is. Each DIR is searched for
build/test-results/**/TEST-*.xml (JUnit XML as Gradle writes it). A row is
  test | ordinary verdict + seconds | slow verdict + seconds | the limit the slow run hit
where the limit is the first duration the failure message names ("timed out after 10s", "15 s deadline"), or "?" when it names none.
A test that passed in both runs is not listed even when it got slower: the in-test deadline meter (testkit DeadlineMeter) is what
catches a pass that used most of a real deadline. A test that failed in BOTH runs is not a speed change and is counted apart.

Exit status: 1 when any verdict changed (so the nightly lane is red), 0 otherwise or with --report-only; 2 on a usage error or when
either side has no result at all (a run that produced nothing is never read as "no change").
"""
import argparse
import json
import os
import re
import sys
import xml.etree.ElementTree as ET

LIMIT = re.compile(
    r"(?:timed out after|timeout of|within|deadline of|limit of|after)\s+(\d+(?:\.\d+)?)\s*(ms|milliseconds|s|sec|seconds|m|min|minutes)\b"
    r"|(\d+(?:\.\d+)?)\s*(ms|s|sec|seconds)\s+(?:deadline|timeout|limit|read|handshake)",
    re.IGNORECASE,
)


def results(root):
    """{test id: (verdict, seconds, message)} for every testcase under root; the last one wins when a test ran twice."""
    out = {}
    for base, _, files in os.walk(root):
        if os.sep + "test-results" + os.sep not in base + os.sep and not base.endswith("test-results"):
            continue
        for name in files:
            if not name.startswith("TEST-") or not name.endswith(".xml"):
                continue
            try:
                tree = ET.parse(os.path.join(base, name))
            except ET.ParseError:
                continue
            for case in tree.getroot().iter("testcase"):
                tid = (case.get("classname") or "") + "." + (case.get("name") or "")
                seconds = float(case.get("time") or 0)
                bad = case.find("failure")
                if bad is None:
                    bad = case.find("error")
                if bad is not None:
                    out[tid] = ("FAIL", seconds, (bad.get("message") or bad.text or "").strip())
                elif case.find("skipped") is not None:
                    out[tid] = ("SKIP", seconds, "")
                else:
                    out[tid] = ("PASS", seconds, "")
    return out


def limit_of(message):
    m = LIMIT.search(message or "")
    if not m:
        return "?"
    value, unit = (m.group(1), m.group(2)) if m.group(1) else (m.group(3), m.group(4))
    return f"{value} {unit}"


def compare(ordinary, slow):
    changed, both_red, only_slow = [], 0, 0
    for tid, (verdict, seconds, _) in sorted(ordinary.items()):
        if tid not in slow:
            only_slow += 1
            continue
        s_verdict, s_seconds, message = slow[tid]
        if verdict == "FAIL" and s_verdict == "FAIL":
            both_red += 1
        elif verdict != s_verdict and "SKIP" not in (verdict, s_verdict):
            changed.append(
                {
                    "test": tid,
                    "ordinary": verdict,
                    "ordinary_seconds": round(seconds, 2),
                    "slow": s_verdict,
                    "slow_seconds": round(s_seconds, 2),
                    "limit": limit_of(message),
                }
            )
    return changed, both_red, only_slow


def render(changed, both_red, missing, total):
    lines = []
    if not changed:
        lines.append(f"No verdict changed on the slow machine ({total} tests compared, {both_red} red in both runs, {missing} missing from the slow run).")
        return "\n".join(lines)
    lines.append(f"## {len(changed)} test(s) depend on how fast the machine is")
    lines.append("")
    lines.append("| test | ordinary | slow machine | limit it hit |")
    lines.append("|---|---|---|---|")
    for c in changed:
        lines.append(f"| `{c['test']}` | {c['ordinary']} {c['ordinary_seconds']} s | {c['slow']} {c['slow_seconds']} s | {c['limit']} |")
    lines.append("")
    lines.append(f"{total} tests compared; {both_red} red in both runs (not a speed change); {missing} missing from the slow run.")
    return "\n".join(lines)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--ordinary", required=True)
    ap.add_argument("--slow", required=True)
    ap.add_argument("--report-only", action="store_true")
    ap.add_argument("--json-out")
    a = ap.parse_args()
    ordinary, slow = results(a.ordinary), results(a.slow)
    if not ordinary or not slow:
        print(f"slow-machine-diff: no test results in {'--ordinary ' + a.ordinary if not ordinary else '--slow ' + a.slow}; refusing to read an empty run as no change", file=sys.stderr)
        return 2
    changed, both_red, missing = compare(ordinary, slow)
    total = len(set(ordinary) & set(slow))
    print(render(changed, both_red, missing, total))
    if a.json_out:
        with open(a.json_out, "w") as f:
            json.dump({"changed": changed, "red_in_both": both_red, "missing_from_slow": missing, "compared": total}, f, indent=1)
    return 0 if a.report_only or not changed else 1


if __name__ == "__main__":
    sys.exit(main())
