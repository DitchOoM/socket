#!/usr/bin/env python3
"""Every workflow run on the commit that is about to be published: green, or named with a reason.

    release-commit-runs.py --repo OWNER/NAME --sha SHA [--self RUN_ID] [--accept 'RUN_ID: reason'] [--runs FILE] [--attempts FILE]

A release publishes what one dry run built and tested, and that run says nothing of the others on the same commit: the
Android emulator's was red on a commit whose publish run was already going, and nobody had looked. This lists all of them and
refuses (exit 1) when one is not green, is still running, or a workflow of EXPECTED never ran there.

--accept takes one entry a line (or several, separated by `;`): the run's id, or for a workflow that never ran its file name,
then a colon and why the release goes out all the same. The reason is printed with the run, in the log and the job summary.
--self is the asking run, which is still running. --runs and --attempts read the API's answers from files (the tests).

review.yaml ("Build and Test") is expected too, in its FULL form: the script tests, the Windows lane, the consumer smokes, the
minSdk ClassLinkCheck and the interop only run there. integrate/* branches do not start it by themselves, so dispatch it on the
exact commit (`gh workflow run review.yaml --ref <branch>`; mode defaults to full). The run says its mode in its title (run-name:
"Build and Test [full]"); a run that is missing, quick, running, cancelled or skipped refuses the release.

A run that went green on a rerun is judged by its latest attempt, and the earlier attempts that were red are printed with the names
of their failed jobs (a note, no refusal): a rerun is seen, not hidden.

A night (nightly-alpha.yaml) takes hours and a release does not wait for it: one that still runs, or was cancelled to make room, is a
note. A RED night refuses like any other red run, because it found something on this very commit.

By hand, before a publish run is started:
    python3 .github/scripts/release-commit-runs.py --repo DitchOoM/socket --sha "$(git rev-parse HEAD)"
"""
import argparse
import json
import os
import re
import subprocess
import sys

# Workflows that must have run on every release commit, beside the publish workflow's own dry run.
EXPECTED = ("android_integration.yaml", "review.yaml")
# Of these, only a run whose title carries the marker counts (review.yaml's run-name states the mode it chose).
FULL_ONLY = {"review.yaml": "[full]"}
# Not waited for: unfinished or cancelled is a note, red still refuses.
NOT_WAITED_FOR = ("nightly-alpha.yaml",)
GREEN = "success"
RED = ("failure", "cancelled", "timed_out", "startup_failure", "action_required")


def fetch(repo, sha):
    """Every run on [sha], over all pages; a lookup that fails is an answer nobody has, so it ends the check."""
    out = subprocess.run(
        ["gh", "api", "--paginate", f"repos/{repo}/actions/runs?head_sha={sha}&per_page=100", "--jq", ".workflow_runs[]"],
        capture_output=True, text=True,
    )
    if out.returncode != 0:
        sys.exit(f"::error title=RUNS_UNKNOWN::the runs on {sha} could not be read: {out.stderr.strip()[:300]}")
    return [json.loads(line) for line in out.stdout.splitlines() if line.strip()]


def fetch_attempt_jobs(repo, run_id, attempt):
    """The jobs of one earlier attempt, or None when they cannot be read (that is a note, not a refusal)."""
    out = subprocess.run(
        ["gh", "api", "--paginate", f"repos/{repo}/actions/runs/{run_id}/attempts/{attempt}/jobs?per_page=100", "--jq", ".jobs[]"],
        capture_output=True, text=True,
    )
    if out.returncode != 0:
        return None
    return [json.loads(line) for line in out.stdout.splitlines() if line.strip()]


def accepted(text):
    """`{name: reason}`; an entry without a reason is refused, because the reason is the point."""
    entries = {}
    for entry in re.split(r"[;\n]", text):
        if not entry.strip():
            continue
        name, colon, reason = entry.partition(":")
        if not colon or not name.strip() or not reason.strip():
            sys.exit(f"::error title=ACCEPT_WITHOUT_REASON::'{entry.strip()}' must be '<run id>: <reason>'")
        entries[name.strip()] = reason.strip()
    return entries


def earlier_attempts(run, jobs_of):
    """Note lines for the attempts before the latest one that had a red job: a rerun that went green is still a rerun."""
    notes = []
    for attempt in range(1, run["run_attempt"]):
        jobs = jobs_of(run["id"], attempt)
        if jobs is None:
            notes.append(f"note      {run['id']} attempt {attempt}: its jobs could not be read")
            continue
        red = sorted({j["name"] for j in jobs if j.get("conclusion") in RED})
        if red:
            notes.append(f"note      {run['id']} {run['name']} attempt {attempt} was red, a rerun followed: {', '.join(red)}")
    return notes


def title(run):
    return run.get("display_title") or run["name"]


def judge(runs, own, accept, jobs_of=lambda run_id, attempt: None):
    """`(lines, refusals)`: one line for each run, and the names of what keeps the release from going out."""
    lines, refusals, used = [], [], set()

    def refuse(name, what):
        if name in accept:
            used.add(name)
            lines.append(f"ACCEPTED  {what}: {accept[name]}")
        else:
            refusals.append(name)
            lines.append(f"REFUSED   {what}")

    others = sorted((r for r in runs if str(r["id"]) != own), key=lambda r: (r["created_at"], r["id"]))
    for run in others:
        name = str(run["id"])
        state = run["conclusion"] if run["status"] == "completed" else run["status"]
        what = f"{name} {title(run)} ({run['event']}, attempt {run['run_attempt']}): {state}"
        if state == GREEN:
            lines.append(f"green     {what}")
        elif os.path.basename(run["path"].partition("@")[0]) in NOT_WAITED_FOR and (run["status"] != "completed" or state == "cancelled"):
            lines.append(f"note      {what}: a release does not wait for a night")
        else:
            refuse(name, what)
        lines.extend(earlier_attempts(run, jobs_of))
    ran = {os.path.basename(r["path"].partition("@")[0]) for r in others}
    for workflow in EXPECTED:
        if workflow not in ran:
            refuse(workflow, f"{workflow}: never ran on this commit")
            continue
        marker = FULL_ONLY.get(workflow)
        if marker and not any(os.path.basename(r["path"].partition("@")[0]) == workflow and marker in title(r) for r in others):
            refuse(workflow, f"{workflow}: ran on this commit, but not in full mode ({marker} in its title); "
                             f"dispatch it: gh workflow run {workflow} --ref <branch>")
    for name in accept:
        if name in used:
            continue
        if any(str(r["id"]) == name for r in others) or name in ran:
            lines.append(f"note      {name} was named, and is green")
        else:
            refusals.append(name)
            lines.append(f"REFUSED   {name} was named, and is no run on this commit")
    return lines, refusals


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--repo", default=os.environ.get("GITHUB_REPOSITORY", ""))
    parser.add_argument("--sha", required=True)
    parser.add_argument("--self", dest="own", default="")
    parser.add_argument("--accept", default="")
    parser.add_argument("--runs")
    parser.add_argument("--attempts", help="a file: {\"<run id>/<attempt>\": [jobs]} in place of the API (the tests)")
    args = parser.parse_args()
    if not re.fullmatch(r"[0-9a-f]{40}", args.sha):
        sys.exit(f"::error title=NOT_A_COMMIT::'{args.sha}' is not a full commit id; the API answers a short one with no runs")
    accept = accepted(args.accept)
    if args.runs:
        with open(args.runs) as f:
            runs = json.load(f)["workflow_runs"]
    else:
        runs = fetch(args.repo, args.sha)
    if args.attempts:
        with open(args.attempts) as f:
            known = json.load(f)
        jobs_of = lambda run_id, attempt: known.get(f"{run_id}/{attempt}")  # noqa: E731
    elif args.runs:
        jobs_of = lambda run_id, attempt: None  # noqa: E731
    else:
        jobs_of = lambda run_id, attempt: fetch_attempt_jobs(args.repo, run_id, attempt)  # noqa: E731
    lines, refusals = judge(runs, args.own, accept, jobs_of)
    print("\n".join(lines))
    summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary:
        with open(summary, "a") as f:
            f.write(f"### Every run on `{args.sha[:10]}`\n\n```\n" + "\n".join(lines) + "\n```\n")
    if refusals:
        print(f"::error title=COMMIT_NOT_GREEN::not green on {args.sha[:10]}: {', '.join(refusals)}. "
              "Read each; to publish all the same, name it with a reason (the input accept_runs, '<run id>: <reason>').")
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
