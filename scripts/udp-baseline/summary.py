#!/usr/bin/env python3 -I
"""Median [min..max] over rounds, per row and benchmark, from runs.jsonl of run.py. Each round's value is the median of its iterations."""
import json, statistics, sys
from collections import defaultdict

cells = defaultdict(list)
for l in open(sys.argv[1]):
    j = json.loads(l)
    if j["result"]:
        cells[(j["row"], j["bench"])].append(j)


def med(v):
    return statistics.median(v)


def fmt(v, d=1):
    v = sorted(v)
    return f"{med(v):,.{d}f} [{v[0]:,.{d}f}..{v[-1]:,.{d}f}]"


print("| row | benchmark | rounds | units/s (unit) | p50 us | p99 us | client CPU us/unit | server CPU us/unit (its whole run: an upper bound, compare across stages only) | alloc/op | load (client / server) |")
print("|---|---|---|---|---|---|---|---|---|---|")
for (row, bench), recs in sorted(cells.items()):
    ups, p50, p99, cpu, scpu, alloc, ld = [], [], [], [], [], [], []
    unit = recs[0]["result"]["unit"]
    for r in recs:
        res = r["result"]; its = res["iterations"]
        ups.append(med([i["units_per_s"] for i in its])); p50.append(med([i["p50_ns"] for i in its]) / 1e3); p99.append(med([i["p99_ns"] for i in its]) / 1e3)
        units = sum(i["ops"] for i in its) * res["units_per_op"]
        cpu.append(res["gc"].get("cpu_s", 0) / units * 1e6 if units else 0)
        if r["server_cpu_s"] is not None:
            sunits = units * 1.0  # server CPU spans warm-up + timed + allocation passes; reported per timed unit as an upper bound
            scpu.append(r["server_cpu_s"] / sunits * 1e6 if sunits else 0)
        a = res.get("alloc") or {}
        if a.get("bytes_per_op_median") is not None: alloc.append((a["bytes_per_op_median"], "B"))
        elif a.get("objects_per_op_median") is not None: alloc.append((a["objects_per_op_median"], "obj"))
        ld.append(f'{r["load_client"]}/{r["load_server"]}')
    al = f"{med([x[0] for x in alloc]):,.0f} {alloc[0][1]}" if alloc else "-"
    print(f"| {row} | {bench} | {len(recs)} | {fmt(ups)} {unit}/s | {fmt(p50)} | {fmt(p99)} | {fmt(cpu, 2)} | {fmt(scpu, 2) if scpu else '-'} | {al} | {ld[0]} .. {ld[-1]} |")
