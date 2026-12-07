#!/usr/bin/env python3
"""Summarizes cronet-compare.sh output: median [min-max] over rounds for each (protocol, phase, metric), ours beside Cronet.

usage: cronet-compare-summary.py <outdir>
"""
import glob
import re
import statistics
import sys
from collections import defaultdict

METRICS = ["p50us", "p99us", "rps", "cpuUsPerReq", "mibps", "cpuMsPerMib", "heapKb", "nativePssKb", "dalvikPssKb", "p50ms", "cronetConnectP50ms", "gcs", "gcPer1kReq", "readsPerMib", "writesPerMib", "readsPerReq", "writesPerReq"]
vals = defaultdict(list)  # (proto, phase, metric, stack) -> [values]
for f in sorted(glob.glob(sys.argv[1] + "/cc-*.txt")):
    for line in open(f, errors="replace"):
        m = re.search(r"stream=CC (\S+) (\S+) (\S+) (.*)", line)
        if not m or m.group(3) in ("mem-before", "version"):
            continue
        stack, proto, phase, rest = m.groups()
        if f.endswith("-loop.txt"):  # ours on the owned TCP loop instead of the default transport
            proto += "-loop"
        for k, v in re.findall(r"(\w+)=([-\d.]+)", rest):
            if k in METRICS:
                vals[(proto, phase, k, stack)].append(float(v))


def fmt(xs):
    if not xs:
        return "-"
    return "%.4g [%.4g-%.4g] n=%d" % (statistics.median(xs), min(xs), max(xs), len(xs))


rows = sorted({(p, ph, k) for (p, ph, k, _) in vals})
print("| protocol | phase | metric | ours | cronet | ours/cronet |")
print("|---|---|---|---|---|---|")
for p, ph, k in rows:
    o, c = vals.get((p, ph, k, "ours"), []), vals.get((p, ph, k, "cronet"), [])
    ratio = "%.2f" % (statistics.median(o) / statistics.median(c)) if o and c and statistics.median(c) else "-"
    print(f"| {p} | {ph} | {k} | {fmt(o)} | {fmt(c)} | {ratio} |")
