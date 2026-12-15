#!/usr/bin/env python3
"""Splits the cells of a parallel interop run into jobs (remote/interop-run.sh runs them N at a time).

  interop-jobs.py <peers.json> <queue dir> <lane tests, "" for every test> <serial tests, comma list> <cell>...

A job is a part of one cell, as a CI shard is (test-harness/quic-interop/shards.json): the tests that do not depend on timing
form the cell's parallel job, the serial tests (goodput, longrtt, loss, corruption, rebind: the ones a loaded machine can
change the outcome of) form its serial job. The cell's extra runs (migrating client, raised streams) belong to the parallel job,
and only when the lane was given no test list of its own, as in an unsharded run. One file per job, named in start order, in
<queue dir>/q-parallel or <queue dir>/q-serial, holding "<job id> <cell> <extras 1|0> <comma list of tests>".
"""
import json
import os
import sys


def split(default, serial):
    return [t for t in default if t not in serial], [t for t in default if t in serial]


EXTRA_ALONE = {"our-client-migrating": "transfer", "our-server-raised-streams": "multiplexing"}


def main(argv):
    peers_json, qdir, tests, serial, *cells = argv[1:]
    explicit = tests != ""
    default = tests.split(",") if explicit else json.load(open(peers_json))["tests"].split(",")
    serial = set(filter(None, serial.split(",")))
    for q in ("q-parallel", "q-serial"):
        os.makedirs(os.path.join(qdir, q), exist_ok=True)
    for n, cell in enumerate(cells):
        direction, _, peer = cell.partition(":")
        if direction in EXTRA_ALONE and peer:
            # One extra run on its own (remote/interop-cells.sh): a single parallel job, its test list only a label.
            job = f"{n:03d}p-{direction}-{peer}"
            with open(os.path.join(qdir, "q-parallel", job), "w") as f:
                f.write(f"{job} {cell} 0 {EXTRA_ALONE[direction]}\n")
            continue
        if not peer or direction not in ("our-client", "our-server"):
            sys.exit(f"not a cell: {cell}")
        parallel, serialized = split(default, serial)
        for q, ts, extras, letter in (("parallel", parallel, "0" if explicit else "1", "p"), ("serial", serialized, "0", "s")):
            if ts:
                job = f"{n:03d}{letter}-{direction}-{peer}"
                with open(os.path.join(qdir, "q-" + q, job), "w") as f:
                    f.write(f"{job} {cell} {extras} {','.join(ts)}\n")


if __name__ == "__main__":
    main(sys.argv)
