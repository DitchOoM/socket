#!/usr/bin/env python3
"""The rows of file-compare.sh as a table: median of the rounds' medians [lowest, highest round], and the median of their p90, in us."""
import collections
import pathlib
import statistics
import sys

for path in sorted(pathlib.Path(sys.argv[1]).glob("*.txt")):
    rows = collections.OrderedDict()
    for line in path.read_text().splitlines():
        words = line.split()
        if words[:1] == ["ROW"]:
            rows.setdefault((words[1], words[2]), []).append([int(w) / 1000 for w in words[4:]])
        elif words[:1] in (["PROBE"], ["PARTS"], ["FIRST"]) or "failed" in line:
            print(path.stem, line)
    for (kind, way), rounds in rows.items():
        p50 = [r[0] for r in rounds]
        p90 = statistics.median(r[1] for r in rounds)
        print(f"{path.stem:28} {kind:10} {way:11} {statistics.median(p50):8.1f} [{min(p50):.1f}..{max(p50):.1f}]  p90 {p90:.1f}")
