#!/usr/bin/env python3
"""One night on one page: every test that was red, where, on which commit and how often; every other job that did not end green.

    nightly-report.py --jobs FILE --artifacts FILE --results DIR --run-url URL --commit SHA --branch NAME [--self 'Report']

--jobs and --artifacts are the `jobs` and `artifacts` arrays of the run (GitHub's API). --results holds the result.json files of the
timing legs, in any folders (timing-loop.py; flake-hunt.yaml writes the same form).

Prints markdown. The last line of standard error is `red=<n>`, the number of red tests and jobs together, for the caller.
A job that was skipped is listed as NOT RUN and is not red: the night stepped aside for a release, or the natives were there already.
"""
import argparse
import glob
import json
import os
import sys

# Skipped on every night that finds this commit's natives of an earlier run: not a check that is missing.
BUILDS = ("natives-linux", "natives-apple", "interop / build-linux", "interop / build-apple")


def load(path):
    with open(path) as f:
        return json.load(f)


def cell(text):
    return text.replace("|", "\\|").replace("\n", " ")


def timing(legs):
    """`(rows of red tests, rows of legs)`."""
    red, all_legs = [], []
    for leg in sorted(legs, key=lambda x: x["leg"]):
        runs, fails = {}, {}
        for i in leg["iterations"]:
            runs[i["condition"]] = runs.get(i["condition"], 0) + 1
            for t in i["failed"]:
                fails.setdefault(t, {})
                fails[t][i["condition"]] = fails[t].get(i["condition"], 0) + 1
        total = len(leg["iterations"])
        for test, by in sorted(fails.items()):
            rate = f"{sum(by.values())}/{total}"
            where = ", ".join(f"{c} {by.get(c, 0)}/{n}" for c, n in runs.items())
            red.append(f"| `{cell(test)}` | {cell(leg['leg'])} | `{leg['commit'][:10]}` | {rate} | {where} |")
        bad = {c: sum(1 for i in leg["iterations"] if i["condition"] == c and i["failed"]) for c in runs}
        most = max((i["tests"] for i in leg["iterations"]), default=0)
        all_legs.append(f"| {cell(leg['leg'])} | {', '.join(f'{c} {bad[c]}/{n}' for c, n in runs.items())} | {most} |")
    return red, all_legs


def main():
    p = argparse.ArgumentParser()
    for name in ("jobs", "artifacts", "results", "run-url", "commit", "branch"):
        p.add_argument(f"--{name}", required=True)
    p.add_argument("--self", dest="own", default="Report")
    a = p.parse_args()
    legs = [load(f) for f in sorted(glob.glob(os.path.join(a.results, "**", "result.json"), recursive=True))]
    red, all_legs = timing(legs)
    jobs, not_run = [], []
    for j in sorted(load(a.jobs), key=lambda x: x["name"]):
        name, end = j["name"], j.get("conclusion")
        if name == a.own or end == "success" or name.startswith(BUILDS) and end == "skipped":
            continue
        if end == "skipped":
            not_run.append(name)
        else:
            jobs.append(f"| {cell(name)} | {end or 'unfinished'} | [log]({j['html_url']}) |")

    print(f"`{a.branch}` at `{a.commit[:10]}`: **{len(red)} red tests, {len(jobs)} jobs not green** ([run]({a.run_url})).\n")
    if red:
        print("| Test | Platform | Commit | Red iterations | By condition |\n|---|---|---|---|---|")
        print("\n".join(red) + "\n")
    if jobs:
        print("| Job | Ended | |\n|---|---|---|")
        print("\n".join(jobs) + "\n")
    if red or jobs:
        kept = [f"[{x['name']}]({a.run_url}/artifacts/{x['id']})" for x in load(a.artifacts) if not x["name"].startswith("timing-result")
                and any(k in x["name"] for k in ("evidence", "deep-", "failure", "crash", "hang", "capture", "slow-machine", "bogo-", "safari-interop", "jfr-ring", "interop-logs"))]
        print(("Evidence, kept 14 days: " + ", ".join(kept) if kept else "No evidence artifact was uploaded; read the logs.") + "\n")
    if all_legs:
        print("<details><summary>Every timing leg: red of all iterations, by condition</summary>\n")
        print("| Leg | Red iterations | Tests per iteration |\n|---|---|---|")
        print("\n".join(all_legs) + "\n\n</details>\n")
    if not_run:
        print(f"NOT RUN: {', '.join(cell(n) for n in not_run)}.\n")
    print(f"red={len(red) + len(jobs)}", file=sys.stderr)


if __name__ == "__main__":
    main()
