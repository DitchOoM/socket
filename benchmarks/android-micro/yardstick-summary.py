#!/usr/bin/env python3
"""Summarises yardstick.sh output: for each (protocol, phase) a table of metrics, one column per arm, each cell the median
[min-max] over the rounds, speed first with its CPU right under it. Three ratio columns follow the arms: ours-aa / ours (the A/A
control: how far two runs of the same arm differ, the noise floor), ours / cronet and ours / okhttp.

usage: yardstick-summary.py <outdir> [--md]
"""
import glob
import os
import re
import statistics
import sys
from collections import defaultdict

ARMS = ["ours", "ours-aa", "cronet", "okhttp", "okhttp-blocking"]
# Per phase: the speed metrics, then the CPU beside them, then the rest. lower_is_better only picks the ratio's reading.
ORDER = {
    "lat": ["p50us", "p99us", "rps", "cpuUsPerReq", "csVolPerReq", "csInvolPerReq", "threads", "activeThreads", "endPssKb", "tempC0", "tempC1"],
    "c64": ["rps", "p50us", "p99us", "cpuUsPerReq", "csVolPerReq", "csInvolPerReq", "threads", "activeThreads", "endPssKb", "heapKb",
            "nativePssKb", "gcPer1kReq", "tempC0", "tempC1"],
    "bulk": ["mibps", "cpuMsPerMib", "csVolPerMib", "csInvolPerMib", "threads", "activeThreads", "endPssKb", "readsPerMib", "tempC0", "tempC1"],
}
CONNECT = ["p50ms", "minms", "maxms", "cpuMsPerConnect", "cronetConnectP50ms"]

FILE = re.compile(r"cc-r(\d+)__([^_]+(?:-[^_]+)*)__([^_]+)__tls-(\w+)__p(\d+)\.txt$")
vals = defaultdict(list)  # (proto, phase, metric, arm) -> [values]
nones = {}  # (proto, arm) -> reason
for f in sorted(glob.glob(os.path.join(sys.argv[1], "cc-*.txt"))):
    m = FILE.search(f)
    if not m:
        continue
    arm = m.group(2)
    for line in open(f, errors="replace"):
        c = re.search(r"stream=CC (\S+) (\S+) (\S+)(?: (.*))?", line)
        if not c:
            continue
        stack, proto, phase, rest = c.group(1), c.group(2), c.group(3), c.group(4) or ""
        if phase == "none":
            nones[(proto, arm)] = rest.strip()
            continue
        if phase in ("mem-before", "version"):
            continue
        for k, v in re.findall(r"(\w+)=([-\d.]+|nan)", rest):
            if v != "nan":
                vals[(proto, phase, k, arm)].append(float(v))


def med(xs):
    return statistics.median(xs) if xs else None


def cell(xs):
    if not xs:
        return "-"
    return "%.4g [%.4g-%.4g]" % (statistics.median(xs), min(xs), max(xs))


def ratio(a, b):
    ma, mb = med(a), med(b)
    return "%.2f" % (ma / mb) if ma is not None and mb else "-"


protos = sorted({p for (p, _, _, _) in vals})
for proto in protos:
    phases = sorted({ph for (p, ph, _, _) in vals if p == proto}, key=lambda x: ["lat", "c64", "bulk"].index(x) if x in ORDER else 9)
    for phase in phases:
        keys = ORDER.get(phase, CONNECT if phase.startswith("connect") else [])
        present = [a for a in ARMS if any(vals.get((proto, phase, k, a)) for k in keys)]
        if not present:
            continue
        print(f"\n### {proto} {phase}\n")
        print("| metric | " + " | ".join(present) + " | aa/ours | ours/cronet | ours/okhttp |")
        print("|---|" + "---|" * (len(present) + 3))
        for k in keys:
            row = [vals.get((proto, phase, k, a), []) for a in present]
            if not any(row):
                continue
            g = lambda a: vals.get((proto, phase, k, a), [])
            print(f"| {k} | " + " | ".join(cell(x) for x in row)
                  + f" | {ratio(g('ours-aa'), g('ours'))} | {ratio(g('ours'), g('cronet'))} | {ratio(g('ours'), g('okhttp'))} |")
for (proto, arm), why in sorted(nones.items()):
    print(f"\n{arm} {proto}: none ({why})")
