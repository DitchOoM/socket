"""Summarises scripts/native-bench/ab.sh's runs.jsonl: per benchmark and metric, each side's median and min-max over the
rounds, and a verdict. REGRESSION / improvement only when the B median lies outside A's min-max in the worse / better
direction; anything else is neutral. Object counts under 1% apart are neutral; gc collections are information. A is the old side, B the new."""
import json
import statistics
import sys
from collections import defaultdict


def per_run(result):
    """One value per metric for one process: the median over its iterations (a mean of means weighted by ops for mean_ns)."""
    its = result["iterations"]
    out = {}
    if result["kind"] == "latency":
        out["p50 us"] = (statistics.median(i["p50_ns"] for i in its) / 1000, "lower")
        out["p99 us"] = (statistics.median(i["p99_ns"] for i in its) / 1000, "lower")
        ops = sum(i["ops"] for i in its)
        out["mean us"] = (sum(i["mean_ns"] * i["ops"] for i in its) / ops / 1000, "lower")
    else:
        out["%s/s" % result["unit"]] = (statistics.median(i["units_per_s"] for i in its), "higher")
    if "alloc" in result:
        out["objects/op"] = (result["alloc"]["objects_per_op_median"], "lower")
    out["gc collections"] = (result["gc"]["collections"], "lower")
    return out


def main(path):
    rows = defaultdict(lambda: {"a": defaultdict(list), "b": defaultdict(list)})
    loads = []
    target = ""
    for line in open(path):
        rec = json.loads(line)
        res = rec["result"]
        target = res["target"]
        loads.append(rec["load"].split()[0])
        for metric, (value, better) in per_run(res).items():
            rows[(res["benchmark"], metric, better)][rec["side"]][rec["round"]].append(value)
    print("Target %s; load average (1 min) before each run: min %s, max %s over %d runs.\n" % (target, min(loads, key=float), max(loads, key=float), len(loads)))
    print("| benchmark | metric | A n | A median | A min-max | B n | B median | B min-max | B vs A | verdict |")
    print("|---|---|---|---|---|---|---|---|---|---|")
    raw = []
    for (bench, metric, better), sides in sorted(rows.items()):
        a = [statistics.median(v) for v in sides["a"].values()]
        b = [statistics.median(v) for v in sides["b"].values()]
        if not a or not b:
            continue
        ma, mb = statistics.median(a), statistics.median(b)
        delta = (mb - ma) / ma * 100 if ma else 0.0
        worse = mb > max(a) if better == "lower" else mb < min(a)
        improved = mb < min(a) if better == "lower" else mb > max(a)
        verdict = "REGRESSION" if worse else "improvement" if improved else "neutral"
        if metric == "gc collections":
            verdict = "(info)"
        elif metric == "objects/op" and abs(delta) < 1.0:
            verdict = "neutral (<1%)"  # a count with a hair's breadth of spread: clear by range, too small to matter
        print("| %s | %s | %d | %.4g | %.4g-%.4g | %d | %.4g | %.4g-%.4g | %+.1f%% | %s |" % (bench, metric, len(a), ma, min(a), max(a), len(b), mb, min(b), max(b), delta, verdict))
        raw.append((bench, metric, a, b))
    print()
    for bench, metric, a, b in raw:
        if metric in ("p50 us", "objects/op") or metric.endswith("/s"):
            print("%s %s A %s B %s" % (bench, metric, [round(x, 4) for x in a], [round(x, 4) for x in b]))


if __name__ == "__main__":
    main(sys.argv[1])
