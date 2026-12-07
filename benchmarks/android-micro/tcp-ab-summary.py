#!/usr/bin/env python3
"""tcp-ab-summary.py <outdir>: tcp-ab.sh's rounds as median [min-max] per transport, loop/nio2, and OVERLAP flags."""
import collections
import glob
import json
import os
import re
import statistics
import sys

out = sys.argv[1]
values = collections.defaultdict(list)  # (metric, backend) -> per-round values

for path in glob.glob(os.path.join(out, "micro-r*-*", "**", "*benchmarkData.json"), recursive=True):
    backend = re.search(r"micro-r\d+-(\w+)", path).group(1)
    for b in json.load(open(path))["benchmarks"]:
        name = b["name"]
        values[(f"{name} median ns", backend)].append(b["metrics"]["timeNs"]["median"])
        if "allocationCount" in b["metrics"]:
            values[(f"{name} allocs", backend)].append(b["metrics"]["allocationCount"]["median"])

for path in glob.glob(os.path.join(out, "*.txt")):
    for line in open(path, errors="replace"):
        m = re.search(r"TCPAB (what=\S+ backend=\S+ .*)", line)
        if not m:
            continue
        kv = dict(p.split("=", 1) for p in m.group(1).split() if "=" in p)
        what, backend, conns = kv["what"], kv["backend"], kv.get("conns")
        if what == "many":
            values[(f"many{conns} ops/s", backend)].append(float(kv["ops_per_s"]))
            values[(f"many{conns} cpu us/op", backend)].append(float(kv["cpu_us_per_op"]))
        elif what == "wakelock":
            values[("idle wakelock held by test", backend)].append(float(kv["held_by_test"]))
        elif what == "idle":
            for k, v in kv.items():
                if k in ("awake_fraction", "wakeups_per_min") or k.startswith("wpm_"):
                    values[(f"idle{conns} {k}", backend)].append(float(v))

print(f"{'metric':42s} {'nio2':30s} {'loop':30s} loop/nio2")
for metric in sorted({k[0] for k in values}):
    a, b = values.get((metric, "nio2"), []), values.get((metric, "loop"), [])

    def fmt(xs):
        return f"{statistics.median(xs):.1f} [{min(xs):.1f}-{max(xs):.1f}] n={len(xs)}" if xs else "-"

    ratio = overlap = ""
    if a and b:
        ratio = f"{statistics.median(b) / statistics.median(a):.2f}" if statistics.median(a) else "n/a"
        overlap = " OVERLAP" if max(min(a), min(b)) <= min(max(a), max(b)) else ""
    print(f"{metric:42s} {fmt(a):30s} {fmt(b):30s} {ratio}{overlap}")
