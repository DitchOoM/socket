#!/usr/bin/env python3
"""The run's one summary: every job's junit-summary.json (the test-summary action uploads each as junit-summary-<lane>)
gathered into a table per job and one list of every failed test, each with its lane, its cause, the artifact holding its
bundle and the command that reruns it alone. Jobs that ended badly without a test summary are listed from `needs`.

Usage: run-summary.py --dir DIR [--needs JSON] [--run-url U]

  dir    where the junit-summary-* artifacts were downloaded (each a junit-summary.json, at any depth)
  needs  the calling job's `toJSON(needs)`: {"<job id>": {"result": "success" | "failure" | "cancelled" | "skipped"}}
  Exit 1 when a time limit or a watchdog ended a job (GitHub may call that "cancelled"); 0 otherwise, whatever failed.

  jobs   this run's jobs from the API, a file holding a list of {"name", "conclusion", "notes": [failure annotations]} (gh api .../jobs --paginate --jq '[.jobs[]|{name,conclusion}]').
         `needs` cannot see a job that has `continue-on-error: true` (its result there is "success" although the job failed: run
         51030633430, build-windows), so a job that failed, timed out or was cancelled and left no test summary is named from here.

  not-blocking  LABEL=PREFIX (repeatable): the jobs whose names start with PREFIX have `continue-on-error`, so GitHub calls the run a success
         although they failed (run 51166914391). When nothing else is red, the first line says "green, except LABEL: <the failed tests>".
"""
import argparse
import json
import os
import re
import sys

ICON = {"passed": "✅", "failed": "❌", "build-failed": "❌", "no-results": "⚠️", "cancelled": "⚠️"}


def summaries(root):
    out = []
    for dirpath, _, names in os.walk(root):
        for name in sorted(names):
            if name == "junit-summary.json":
                try:
                    d = json.load(open(os.path.join(dirpath, name), encoding="utf-8"))
                except (OSError, ValueError):
                    continue
                if isinstance(d, dict) and d.get("schema") == 1:
                    out.append(d)
    return sorted(out, key=lambda d: (d.get("verdict") == "passed", d.get("job", "")))


# What ended a job from outside its own work, as GitHub's annotations and our watchdogs word it.
# Only words that say something was STOPPED: a watchdog that merely looked (the Mac JVM lanes') said "a test process was still running at the
# budget" of a job that ran to its end, and the job was reported as cut (run 51134408944).
ENDED = re.compile(r"has timed out after \d+|exceeded the maximum execution time|stopped by our hang watchdog|HANG WATCHDOG killed|Test task hung .*ended its own", re.I)


def ended_by_limit(api):
    """[(job, reason)] of the jobs a time limit or a watchdog ended. GitHub reports a job cut by its own limit as "cancelled", which reads as if
    somebody had stopped it; the annotation says what it was."""
    out = []
    for x in api:
        if not isinstance(x, dict) or x.get("conclusion") not in ("failure", "timed_out", "cancelled"):
            continue
        note = next((n for n in x.get("notes") or [] if ENDED.search(n)), None)
        if note or x.get("conclusion") == "timed_out":
            out.append((x.get("name"), " ".join((note or "its own time limit").split())[:300]))
    return sorted(out)


def excused(rules, name):
    """The label of the not-blocking rule a job falls under, or None."""
    return next((label for label, prefix in rules if (name or "").startswith(prefix)), None)


def exceptions(rules, jobs, dead):
    """{label: [what is red]} of the not-blocking jobs: their failed tests, or the job itself when no test is named."""
    out = {}
    for j in jobs:
        label = excused(rules, j.get("job"))
        if not label or j.get("verdict") == "passed":
            continue
        names = [f"`{f.get('id')}`" for f in j.get("failures", [])] or [f"{j.get('job')} ({j.get('verdict')}, no failed test named)"]
        seen = out.setdefault(label, [])
        seen += [n for n in names if n not in seen]
    for name in dead:
        label = excused(rules, name)
        if label:
            out.setdefault(label, []).append(f"{name} (failed without a test summary)")
    return out


def headline(rules, jobs, dead, failures, others_red, red):
    """The first line, and the words after "green, except " when only not-blocking jobs are red."""
    odd = exceptions(rules, jobs, dead)
    if odd and not others_red:
        words = "; ".join(f"{label}: {', '.join(v[:3])}" + (f" and {len(v) - 3} more" if len(v) > 3 else "") for label, v in sorted(odd.items()))
        return f"# ⚠️ Run summary — green, except {words}", words
    return f"# {'❌' if red else '✅'} Run summary — {len(failures)} failed test(s) across {len(jobs)} test job(s)", ""


def render(a):
    jobs = summaries(a.dir)
    try:
        needs = json.loads(a.needs) if a.needs else {}
    except ValueError:
        needs = {}
    api = []
    if a.jobs:
        try:
            api = json.load(open(a.jobs, encoding="utf-8"))
        except (OSError, ValueError):
            api = []
    summarised = {j.get("job") for j in jobs}
    dead = sorted({x.get("name") for x in api if isinstance(x, dict) and x.get("conclusion") in ("failure", "timed_out", "cancelled")
                   and x.get("name") and x.get("name") not in summarised})
    failures = [(j, f) for j in jobs for f in j.get("failures", [])]
    bad_jobs = sorted(k for k, v in needs.items() if isinstance(v, dict) and v.get("result") in ("failure", "cancelled"))
    ended = ended_by_limit(api)
    red = bool(ended) or bool(failures) or any(j.get("verdict") not in ("passed",) for j in jobs) or bool(bad_jobs) or bool(dead)
    t = [sum(j.get("totals", {}).get(k, 0) for j in jobs) for k in ("passed", "failed", "skipped", "flaky")]
    rules = [tuple(r.split("=", 1)) for r in a.not_blocking]
    # An ended job is red whoever it is: the summary itself exits 1 for it.
    others_red = bool(ended) or bool(bad_jobs) or any(j.get("verdict") != "passed" and not excused(rules, j.get("job")) for j in jobs) \
        or any(not excused(rules, n) for n in dead)
    line, words = headline(rules, jobs, dead, failures, others_red, red)
    if words:  # on the run's page too, which shows a success
        print(f"::warning title=Green, except::{words}", file=sys.stderr)
    out = [line, ""]
    out += [f"✅ {t[0]} passed, ❌ {t[1]} failed, ⏭️ {t[2]} skipped" + (f", ⚠️ {t[3]} flaky" if t[3] else "") + ".", ""]
    if ended:
        out += [f"## ❌ Ended by a time limit or a watchdog ({len(ended)})", "",
                "What such a job had not reached yet did not run: it is neither passed nor skipped.", ""]
        out += [f"- {name}: {why}" for name, why in ended] + [""]
    if failures:
        out += [f"## ❌ Failed tests ({len(failures)})", ""]
        for j, f in failures:
            artifact = f.get("artifact") or "-"
            cause = "cause named" if f.get("cause") == "named" else "⚠️ no cause named: heavy capture next run"
            out += [f"- `{f.get('id')}` · {j.get('job')} · artifact `{artifact}` · {cause}" + (" · ran heavy" if f.get("heavy") else ""),
                    "", "  ```sh", f"  {f.get('rerun', '')}", "  ```"]
            head = (f.get("message_head") or "").splitlines()[:2]
            if head:
                out += [f"  > {h}" for h in head]
            out += [""]
        omitted = sum(j.get("failures_omitted", 0) for j in jobs)
        if omitted:
            out += [f"⚠️ {omitted} more failure(s) are only in their jobs' summaries.", ""]
    if bad_jobs:
        out += ["## Jobs that did not succeed", ""] + [f"- `{k}`: {needs[k]['result']}" for k in bad_jobs] + [""]
    if dead:
        out += ["## Jobs that failed without a test summary", ""] + [f"- {k}" for k in dead] + [""]
    if jobs:
        out += ["## Test jobs", "", "| Job | Verdict | ✅ | ❌ | ⏭️ |", "| --- | --- | ---: | ---: | ---: |"]
        for j in jobs:
            tot = j.get("totals", {})
            name = f"[{j.get('job')}]({j['job_url']})" if j.get("job_url") else j.get("job", "")
            out += [f"| {name} | {ICON.get(j.get('verdict'), '⚠️')} {j.get('verdict')} | {tot.get('passed', 0)} | {tot.get('failed', 0)} | {tot.get('skipped', 0)} |"]
        out += [""]
    else:
        out += ["No test job left a summary (junit-summary-* artifacts), so nothing here proves tests ran.", ""]
    if a.run_url:
        out += [f"[All artifacts]({a.run_url}#artifacts)", ""]
    return "\n".join(out), bool(ended)


def main(argv):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--dir", required=True)
    ap.add_argument("--needs", default="")
    ap.add_argument("--jobs", default="")
    ap.add_argument("--run-url", default="")
    ap.add_argument("--not-blocking", action="append", default=[], metavar="LABEL=PREFIX")
    text, ended = render(ap.parse_args(argv))
    sys.stdout.buffer.write((text + "\n").encode("utf-8"))
    return 1 if ended else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
