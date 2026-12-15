#!/usr/bin/env python3
"""The expectations the interop lane's judge is given: only the cells this run was to run.

usage: interop-judge-subset.py <expectations.json> <out.json> <tests> <cells>
  tests  "-" for every test, else a comma list (a partial run judges only those tests, and runs no extra cells)
  cells  space-separated our-client:<peer> / our-server:<peer>, the cells the lane planned

A planned cell keeps its expectations, and the extra cells that run with it when every test does (our-client-migrating beside
our-client, our-server-raised-streams beside our-server). A planned cell that produced no result is therefore still reported
MISSING by the judge, and fails. Peers the lane never runs (NOT_RUN_LOCALLY: the headless-Chrome client image and the held
haproxy image, which CI covers) are left out of the judged expectations and named on stdout, unless the run asked for them."""
import json
import sys

NOT_RUN_LOCALLY = ("chrome", "haproxy")
EXTRA_OF = {"our-client": "our-client-migrating", "our-server": "our-server-raised-streams"}


def subset(exp, tests, cells):
    keep_tests = None if tests == "-" else set(tests.split(","))
    planned = set()
    for cell in cells.split():
        direction, peer = cell.split(":", 1)
        planned.add((direction, peer))
        if keep_tests is None and direction in EXTRA_OF:
            planned.add((EXTRA_OF[direction], peer))
    out = {}
    for direction, by_peer in exp.items():
        if not isinstance(by_peer, dict):
            continue
        kept = {}
        for peer, ts in by_peer.items():
            if (direction, peer) not in planned:
                continue
            kept[peer] = {t: v for t, v in ts.items() if keep_tests is None or t in keep_tests} if isinstance(ts, dict) else ts
        if kept:
            out[direction] = kept
    asked = {peer for _, peer in planned}
    skipped = sorted(
        p for p in NOT_RUN_LOCALLY if p not in asked and any(p in by for by in exp.values() if isinstance(by, dict))
    )
    return out, skipped


def main():
    exp_path, out_path, tests, cells = sys.argv[1:5]
    out, skipped = subset(json.load(open(exp_path)), tests, cells)
    json.dump(out, open(out_path, "w"), indent=1)
    if skipped:
        print("not run locally, CI covers these: " + ", ".join(skipped))


if __name__ == "__main__":
    main()
