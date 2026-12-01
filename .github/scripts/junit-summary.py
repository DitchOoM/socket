#!/usr/bin/env python3
"""Renders the JUnit XML a job's Gradle tasks wrote as GitHub job-summary Markdown on stdout.

Usage: junit-summary.py [--root DIR] [--title T] [--lane L] [--artifact NAME] [--status S]
                        [--max-failures N] [--json-out FILE]

  root          where to look (default "."): every build/test-results/**.xml (JVM, JS, K/N, iOS simulator)
                and build/outputs/androidTest-results/**.xml (AGP connected tests) beneath it
  title         the job's name, in the heading
  lane          the platform the job ran on, named in each failure
  artifact      the artifact holding the job's reports, named in each failure
  status        the job's own status (success, failure, cancelled); a failed job with no failed test is
                reported as a build or setup failure, never as a pass
  max-failures  failures listed in full (default 50); the rest are only counted
  json-out      also write the machine-readable record to FILE

Layout, always in this order, an empty section omitted:
  "## <emoji> <title> — <verdict>", a counts sentence, Failures, Flaky, Skips, Totals, Artifacts, legend,
  then a collapsed machine-readable block.

Machine-readable record (schema 1), the same JSON in the summary block and in json-out:
  {"schema": 1, "job": str, "lane": str,
   "verdict": "passed" | "failed" | "build-failed" | "no-results" | "cancelled",
   "totals": {"passed": int, "failed": int, "skipped": int, "flaky": int, "seconds": float},
   "failures": [{"id": "<fully.qualified.Class.method>", "module": str, "task": str, "lane": str,
                 "message_head": str, "artifact": str, "rerun": str}],
   "failures_omitted": int}
A failure's id is what `./gradlew <task> --tests "<id>"` takes; `rerun` is that command.

A task is the directory under build/test-results (or the path under androidTest-results) and its module
is whatever precedes /build/. Counts come from the <testcase> elements, so nested or repeated <testsuite>
totals cannot be double counted. A test the retry plugin passed after a failed attempt is flaky, and passed.
"""
import argparse
import collections
import html
import json
import os
import re
import sys
import xml.etree.ElementTree as ET

ANSI = re.compile(r"\x1b\[[0-9;]*[A-Za-z]")
SKIP_MARKER = re.compile(r"\[TEST-SKIPPED\] site=\S+ reason=(\S+)")
MESSAGE_LINES = 15
MESSAGE_CHARS = 2000
JSON_HEAD_LINES = 5
BUDGET_BYTES = 900_000  # GitHub caps one step's summary at 1 MiB
LEGEND = "✅ passed · ❌ failed · ⏭️ skipped · ⚠️ needs a look"


def task_of(path):
    """(module, task, android) for a results file, or None when it is not under a results root."""
    parts = path.replace("\\", "/").split("/")
    for i in range(1, len(parts) - 1):
        if parts[i - 1] == "build" and parts[i] == "test-results":
            start, android = i - 1, False
        elif parts[i - 2:i + 1] == ["build", "outputs", "androidTest-results"]:
            start, android = i - 2, True
        else:
            continue
        return "/".join(parts[:start]) or ".", "/".join(parts[i + 1:-1]) or parts[i], android
    return None


def gradle_task(module, task, android):
    """The Gradle path that reruns a results directory: <module>:<task>, AGP's connected<Variant>AndroidTest for Android."""
    m = re.fullmatch(r"connected/(\w+)", task) if android else None
    name = f"connected{m.group(1)[:1].upper()}{m.group(1)[1:]}AndroidTest" if m else task.split("/")[0]
    return (":" + module.replace("/", ":") + ":" if module != "." else "") + name


def results_files(root):
    for dirpath, _, names in os.walk(root):
        for name in sorted(names):
            if name.endswith(".xml"):
                path = os.path.join(dirpath, name)
                found = task_of(os.path.relpath(path, root))
                if found:
                    yield path, found


def clip(text, lines=MESSAGE_LINES, chars=MESSAGE_CHARS):
    rows = ANSI.sub("", text or "").strip().replace("```", "'''").splitlines()
    out = "\n".join(r.rstrip() for r in rows[:lines])[:chars]
    return out + ("\n..." if len(rows) > lines or len(out) == chars else "")


def collect(root):
    tasks = {}  # (module, task, android) -> [passed, failed, skipped, flaky, seconds]
    failures, flaky, unreadable = [], [], []
    skip_reasons = collections.Counter()
    for path, key in sorted(results_files(root)):
        try:
            tree = ET.parse(path)
        except (ET.ParseError, OSError):
            unreadable.append(os.path.relpath(path, root).replace("\\", "/"))
            continue
        row = tasks.setdefault(key, [0, 0, 0, 0, 0.0])
        for out in tree.iter("system-out"):
            skip_reasons.update(SKIP_MARKER.findall(out.text or ""))
        for case in tree.iter("testcase"):
            row[4] += float(case.get("time") or 0)
            ident = ((case.get("classname") or "") + "." + (case.get("name") or "?")).lstrip(".")
            bad = case.find("failure")
            if bad is None:
                bad = case.find("error")
            if bad is not None:
                row[1] += 1
                failures.append((key, ident, clip((bad.text or "").strip() or bad.get("message"))))
                continue
            skipped = case.find("skipped")
            if skipped is not None:
                row[2] += 1
                if skipped.get("message"):
                    skip_reasons[clip(skipped.get("message"), 1, 80)] += 1
                continue
            row[0] += 1
            if case.find("flakyFailure") is not None or case.find("flakyError") is not None:
                row[3] += 1
                flaky.append((key, ident))
    return tasks, failures, flaky, skip_reasons, unreadable


def duration(seconds):
    s = int(round(seconds))
    if s >= 3600:
        return f"{s // 3600}h {s % 3600 // 60:02d}m"
    return f"{s // 60}m {s % 60:02d}s" if s >= 60 else f"{s}s"


def table(header, rows, numeric):
    """A Markdown table with padded columns; `numeric` is the set of right-aligned column indexes."""
    width = [max(3, *(len(str(r[i])) for r in [header] + rows)) for i in range(len(header))]
    cell = lambda r, i: str(r[i]).rjust(width[i]) if i in numeric else str(r[i]).ljust(width[i])
    line = lambda r: "| " + " | ".join(cell(r, i) for i in range(len(header))) + " |"
    rule = "|" + "|".join((" " + "-" * (width[i] - 1) + ": " if i in numeric else " " + "-" * width[i] + " ") for i in range(len(header))) + "|"
    return [line(header), rule] + [line(r) for r in rows]


def count(n, word):
    return f"{n} {word}"


def render(a):
    tasks, failures, flaky, skip_reasons, unreadable = collect(a.root)
    tot = [sum(r[i] for r in tasks.values()) for i in range(5)]
    passed, failed, skipped, flaky_n, seconds = tot
    if not tasks:
        verdict_id, emoji, verdict = ("build-failed", "❌", "failed, no test results") if a.status == "failure" else ("no-results", "⚠️", "no test results")
    elif failed:
        verdict_id, emoji, verdict = "failed", "❌", f"{failed} failed"
    elif a.status == "failure":
        verdict_id, emoji, verdict = "build-failed", "❌", "failed outside the tests"
    elif a.status == "cancelled":
        verdict_id, emoji, verdict = "cancelled", "⚠️", "cancelled"
    else:
        verdict_id, emoji, verdict = "passed", "✅", "all passed"

    title = a.title or "Tests"
    out = [f"## {emoji} {title} — {verdict}", ""]
    if tasks:
        parts = [f"✅ {passed} passed", f"❌ {failed} failed", f"⏭️ {skipped} skipped"] + ([f"⚠️ {flaky_n} flaky"] if flaky_n else [])
        out += [", ".join(parts) + f" in {duration(seconds)} across {len(tasks)} Gradle task(s).", ""]
    elif verdict_id == "build-failed":
        out += ["The job failed and wrote no JUnit XML, so the failure is in the build or setup, not a test. See the job log.", ""]
    else:
        out += ["No `build/test-results` or `androidTest-results` XML was found, so nothing here proves the tests ran.", ""]
    if verdict_id == "build-failed" and tasks:
        out += ["Every test that ran passed; the job failed in the build or setup. See the job log.", ""]

    records = []
    shown = 0
    if failures:
        out += [f"### ❌ Failures ({len(failures)})", ""]
        used = len("\n".join(out))
        for (module, task, android), ident, message in failures[:a.max_failures]:
            gtask = gradle_task(module, task, android)
            rerun = f'./gradlew {gtask} --tests "{ident}"'
            lane = a.lane or "-"
            block = [f"<details><summary>❌ <code>{html.escape(ident)}</code> · {html.escape(module)} · {html.escape(task)}</summary>", "",
                     f"Lane: {lane} · Artifact: {'`' + a.artifact + '`' if a.artifact else '-'}", "",
                     "```text", message or "(no failure message)", "```", "", "Rerun:", "", "```sh", rerun, "```", "", "</details>", ""]
            size = len("\n".join(block))
            if used + size > BUDGET_BYTES:
                break
            out += block
            used += size
            shown += 1
            records.append({"id": ident, "module": module, "task": task, "lane": a.lane, "artifact": a.artifact,
                            "message_head": clip(message, JSON_HEAD_LINES, 500), "rerun": rerun})
        if shown < len(failures):
            out += [f"⚠️ {len(failures) - shown} more failure(s) are not listed (cap {a.max_failures}, 1 MiB summary limit).", ""]
    if flaky:
        out += [f"### ⚠️ Flaky ({len(flaky)})", "", "Passed on a retry after a failed attempt; each needs a root cause.", ""]
        out += [f"- `{ident}` · {key[0]} · {key[1]}" for key, ident in flaky[:20]]
        if len(flaky) > 20:
            out += [f"- and {len(flaky) - 20} more"]
        out += [""]
    if skipped:
        out += [f"### ⏭️ Skips ({skipped})", ""]
        if skip_reasons:
            out += table(["Reason", "Count"], [[f"`{r}`", n] for r, n in skip_reasons.most_common(5)], {1}) + [""]
        else:
            out += ["No typed skip reason in the XML (a runner-level assume or @Ignore).", ""]
    if tasks:
        rows = [[m, gradle_task(".", t, an).lstrip(":") if an else t, p, f"{f} ❌" if f else "0", s, duration(sec)]
                for (m, t, an), (p, f, s, _, sec) in sorted(tasks.items())]
        if len(rows) > 1:
            rows.append(["**Total**", "", passed, failed, skipped, duration(seconds)])
        out += ["### Totals", ""] + table(["Module", "Task", "✅", "❌", "⏭️", "Time"], rows, {2, 3, 4, 5}) + [""]
    if a.artifact or a.json_out:
        out += ["### Artifacts", ""]
        if a.artifact:
            out += [f"- `{a.artifact}`: test reports and recordings for this job."]
        if a.json_out:
            out += [f"- `{os.path.basename(a.json_out)}`: this summary as JSON; it ships with uploads that cover `build/test-results/`."]
        out += [""]
    if unreadable:
        out += ["⚠️ Could not parse: " + ", ".join(f"`{u}`" for u in unreadable[:5]), ""]
    out += [LEGEND, ""]

    record = {"schema": 1, "job": title, "lane": a.lane, "verdict": verdict_id,
              "totals": {"passed": passed, "failed": failed, "skipped": skipped, "flaky": flaky_n, "seconds": round(seconds, 1)},
              "failures": records, "failures_omitted": len(failures) - len(records)}
    blob = json.dumps(record, indent=2)
    out += ["<details><summary>machine-readable</summary>", "", "```json", blob.replace("```", "'''"), "```", "", "</details>"]
    if a.json_out:
        os.makedirs(os.path.dirname(os.path.abspath(a.json_out)), exist_ok=True)
        with open(a.json_out, "w") as f:
            f.write(blob + "\n")
    return "\n".join(out)


def main(argv):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--root", default=".")
    ap.add_argument("--title", default="")
    ap.add_argument("--lane", default="")
    ap.add_argument("--artifact", default="")
    ap.add_argument("--status", default="")
    ap.add_argument("--max-failures", type=int, default=50)
    ap.add_argument("--json-out", default="")
    sys.stdout.write(render(ap.parse_args(argv)) + "\n")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
