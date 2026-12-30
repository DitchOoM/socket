#!/usr/bin/env python3
"""The shards of build-linux.yaml's `lincheck-quiche` job as JSON, `[{"name": ..., "args": ...}, ...]`, for a matrix elsewhere.

    lincheck-shards.py <build-linux.yaml>

Every name needs its args, and one shard must be the rest (-PlincheckExclude), which holds what no other names; anything else is an
error and not a shorter list.
"""
import json
import re
import sys

text = open(sys.argv[1]).read()
job = re.search(r"^  lincheck-quiche:\n(.*?)(?=^  [a-z0-9-]+:\n)", text, re.M | re.S)
if not job:
    sys.exit("no lincheck-quiche job")
matrix = job[1].split("    steps:\n")[0]
shards = [{"name": n, "args": a} for n, a in re.findall(r'^ +- name: "(.*)"\n(?: +#.*\n)* +args: "(.*)"$', matrix, re.M)]
if not shards or len(shards) != len(re.findall(r"^ +- name:", matrix, re.M)) or sum("-PlincheckExclude=" in s["args"] for s in shards) != 1:
    sys.exit("the lincheck-quiche matrix is not in the form this script reads")
print(json.dumps(shards))
