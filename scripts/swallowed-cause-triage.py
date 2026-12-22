#!/usr/bin/env python3
"""Triage of the baselined hits of rule Y (scripts/swallowed-cause-baseline.txt): a table sorted by risk and by the seconds the file's tests run,
and the conversion a script can do.

Usage: swallowed-cause-triage.py table [--results DIR]...   a Markdown table on stdout
       swallowed-cause-triage.py apply --category NAME      adds the `// swallowed-cause-ok: <reason>` line above each hit of the category
                                                           and removes its baseline entry (only categories whose cause is no information)

Risk (what a swallowed cause costs when a test is slow):
  high    the swallowed call is a read, accept, connect, await, a loop of reads or a timeout: a deadline error disappears into it
  medium  anything else that can fail for a reason the test would want to see
  low     a close in cleanup, or a gate that asks whether a native library exists: the failure is the answer or has no consequence
Categories a script converts: close-in-cleanup (a `runCatching { x.close() }` statement), host-gate (`runCatching { <X>Host.ofThisJvm() }`
whose failure IS the answer "no library for this host").
Everything else needs the cause kept (rethrown, added to the failure, asserted) by hand.
"""
import argparse
import collections
import os
import re
import sys
import xml.etree.ElementTree as ET

BASELINE = "scripts/swallowed-cause-baseline.txt"
HIGH = re.compile(r"\b(read|accept|connect|await|receive|withTimeout|handshake|send|write|open|dial|bind)\w*\s*[({]|while \(true\)|\bjoin\(\)")
CLOSE = re.compile(r"^(?:val \w+ = )?runCatching \{ [\w.()!]*?\.(?:close|closeNow|stop|shutdown)\(\)[^}]* \}\s*$|^runCatching \{ [\w.()]+\.getCompleted\(\)\.close\(\) \}$")
GATE = re.compile(r"runCatching \{ \w+Host\.ofThisJvm\(\) \}|runCatching \{ loadQuicheApi\(\)")
REASONS = {
    "close-in-cleanup": "best-effort close in cleanup; what the test asserts has already been read",
    "host-gate": "the failure is the answer: no native library is built for this host",
}


def read_baseline(root):
    out = []
    for line in open(os.path.join(root, BASELINE), encoding="utf-8"):
        if line.startswith("#") or not line.strip():
            continue
        f, s = line.rstrip("\n").split("|", 1)
        out.append((f, s))
    return out


def category(statement):
    if GATE.search(statement):
        return "host-gate"
    if CLOSE.match(statement):
        return "close-in-cleanup"
    return "by-hand"


def lines_of(root, path):
    return open(os.path.join(root, path), encoding="utf-8").read().split("\n")


def body_of(lines, i):
    """The statement at line i with up to 6 lines of its block, for the risk reading."""
    return "\n".join(lines[i : i + 7])


def seconds_by_class(dirs):
    secs = collections.defaultdict(float)
    for d in dirs:
        for base, _, files in os.walk(d):
            for n in files:
                if n.startswith("TEST-") and n.endswith(".xml"):
                    try:
                        for c in ET.parse(os.path.join(base, n)).getroot().iter("testcase"):
                            secs[(c.get("classname") or "").split(".")[-1]] += float(c.get("time") or 0)
                    except ET.ParseError:
                        pass
    return secs


def risk(statement, body):
    cat = category(statement)
    if cat != "by-hand":
        return "low"
    return "high" if HIGH.search(body) else "medium"


def locate(root, path, statement, used):
    lines = lines_of(root, path)
    for i, l in enumerate(lines):
        if l.strip() == statement and (path, i) not in used:
            used.add((path, i))
            return lines, i
    return lines, -1


def table(root, results):
    secs = seconds_by_class(results)
    rows, used = [], set()
    for path, statement in read_baseline(root):
        lines, i = locate(root, path, statement, used)
        body = body_of(lines, i) if i >= 0 else statement
        cls = os.path.basename(path).removesuffix(".kt")
        rows.append((risk(statement, body), secs.get(cls, 0.0), path, i + 1, category(statement), statement))
    order = {"high": 0, "medium": 1, "low": 2}
    rows.sort(key=lambda r: (order[r[0]], -r[1], r[2], r[3]))
    print("| risk | class seconds | file:line | script converts | statement |")
    print("|---|---:|---|---|---|")
    for r, s, p, n, c, st in rows:
        print(f"| {r} | {s:.1f} | {p}:{n} | {'yes: ' + c if c != 'by-hand' else 'no'} | `{st[:90].replace('|', '/')}` |")
    counts = collections.Counter((r[0], r[4] != "by-hand") for r in rows)
    print(f"\n{len(rows)} hits: " + ", ".join(f"{k[0]}{'/script' if k[1] else ''} {v}" for k, v in sorted(counts.items())))


def apply(root, cat):
    if cat not in REASONS:
        print(f"no script converts '{cat}'", file=sys.stderr)
        return 2
    base = read_baseline(root)
    keep, edits, used = [], collections.defaultdict(list), set()
    for path, statement in base:
        if category(statement) != cat:
            keep.append((path, statement))
            continue
        _, i = locate(root, path, statement, used)
        if i < 0:
            keep.append((path, statement))
            continue
        edits[path].append(i)
    done = 0
    for path, idxs in edits.items():
        lines = lines_of(root, path)
        for i in sorted(idxs, reverse=True):
            indent = re.match(r"\s*", lines[i]).group(0)
            lines.insert(i, f"{indent}// swallowed-cause-ok: {REASONS[cat]}")
            done += 1
        open(os.path.join(root, path), "w", encoding="utf-8").write("\n".join(lines))
    header = [l for l in open(os.path.join(root, BASELINE), encoding="utf-8") if l.startswith("#")]
    with open(os.path.join(root, BASELINE), "w", encoding="utf-8") as f:
        f.writelines(header)
        for path, statement in sorted(keep):
            f.write(f"{path}|{statement}\n")
    print(f"{done} hits marked, {len(keep)} left in the baseline")
    return 0


def main():
    ap = argparse.ArgumentParser()
    sub = ap.add_subparsers(dest="cmd", required=True)
    t = sub.add_parser("table")
    t.add_argument("--results", action="append", default=[])
    a = sub.add_parser("apply")
    a.add_argument("--category", required=True)
    args = ap.parse_args()
    root = os.getcwd()
    if args.cmd == "table":
        table(root, args.results)
        return 0
    return apply(root, args.category)


if __name__ == "__main__":
    sys.exit(main())
