#!/usr/bin/env python3
"""Which jobs of a dry run may be carried forward from an earlier run (alpha.yaml, reuse_from). Iteration only.

    scripts/ci-reuse.py --base-sha <sha> --head-sha <sha> --jobs <jobs.json of the earlier run> [--table .github/ci-reuse.json]

stdout: the carried job keys, space separated ("linux/quiche-jvm apple/jvm-tests"), empty when nothing may be carried.
stderr: why each listed job ran or was carried. Exit 0 always for an answer, including "carry nothing"; any failure to
decide (no graph, no diff, unreadable jobs) prints nothing and exits 0: an input this script cannot read means the job runs.
Rules are in .github/ci-reuse.json. A partial run is never published (release-promote.sh find refuses its marker).
"""
import argparse
import json
import os
import subprocess
import sys

HERE = os.path.dirname(os.path.abspath(__file__))


def lines(cmd):
    r = subprocess.run(cmd, capture_output=True, text=True)
    if r.returncode != 0:
        sys.stderr.write("ci-reuse: gate-tasks failed: %s\n" % r.stderr.strip()[:300])
        return None
    return [l for l in r.stdout.splitlines() if l.strip()]


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--base-sha", required=True)
    ap.add_argument("--head-sha", required=True)
    ap.add_argument("--jobs", required=True, help="JSON of the earlier run's jobs (gh api .../runs/<id>/jobs)")
    ap.add_argument("--table", default=os.path.join(HERE, "..", ".github", "ci-reuse.json"))
    ap.add_argument("--graph", help="module graph file instead of asking Gradle (tests)")
    ap.add_argument("--files", help="changed files instead of git diff (tests)")
    a = ap.parse_args()
    try:
        table = json.load(open(a.table))["jobs"]
        base_jobs = json.load(open(a.jobs))["jobs"]
    except (OSError, ValueError, KeyError) as e:
        sys.stderr.write("ci-reuse: cannot read the table or the earlier run's jobs (%s): nothing is carried\n" % e)
        return 0
    gt = [sys.executable, "-I", os.path.join(HERE, "gate-tasks.py"), "--modules", "--strict"]
    if a.graph:
        gt += ["--graph", a.graph]
    if a.files:
        gt += ["--files", a.files]
    affected = lines(gt + [a.base_sha, a.head_sha])
    universe = lines(gt + ["--universe", a.base_sha, a.head_sha])
    if affected is None or universe is None or not universe:
        sys.stderr.write("ci-reuse: no answer from the module graph: nothing is carried\n")
        return 0
    affected, universe = set(affected), set(universe)
    carried = []
    for key, rule in sorted(table.items()):
        mods = rule.get("modules", [])
        if not mods:
            sys.stderr.write("ci-reuse: %s lists no module: runs\n" % key)
            continue
        unknown = [m for m in mods if m not in universe]
        if unknown:
            sys.stderr.write("ci-reuse: %s names modules the graph does not know (%s): runs\n" % (key, " ".join(unknown)))
            continue
        hit = [m for m in mods if m in affected]
        if hit:
            sys.stderr.write("ci-reuse: %s runs: %s changed or is below the change\n" % (key, hit[0]))
            continue
        mine = [j for j in base_jobs if rule["match"] in j.get("name", "")]
        if not mine:
            sys.stderr.write("ci-reuse: %s runs: the earlier run has no job named like %r\n" % (key, rule["match"]))
            continue
        bad = [j for j in mine if j.get("conclusion") != "success"]
        if bad:
            sys.stderr.write("ci-reuse: %s runs: %s was %s in the earlier run\n" % (key, bad[0]["name"], bad[0].get("conclusion")))
            continue
        sys.stderr.write("ci-reuse: %s carried (%d job%s green in the earlier run, no listed module affected)\n"
                         % (key, len(mine), "" if len(mine) == 1 else "s"))
        carried.append(key)
    print(" ".join(carried))
    return 0


if __name__ == "__main__":
    sys.exit(main())
