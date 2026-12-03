#!/usr/bin/env python3
"""Renders the JUnit XML a job's Gradle tasks wrote as GitHub job-summary Markdown on stdout.

Usage: junit-summary.py [--root DIR] [--title T] [--lane L] [--artifact NAME] [--status S]
                        [--max-failures N] [--json-out FILE] [--artifacts-file F] [--run-url U] [--job-url U]

  root          where to look (default "."): every build/test-results/**.xml (JVM, JS, K/N, iOS simulator)
                and build/outputs/androidTest-results/**.xml (AGP connected tests) beneath it
  title         the job's name, in the heading
  lane          the platform the job ran on, named in each failure
  artifact      the artifact holding the job's reports, named in each failure
  status        the job's own status (success, failure, cancelled); a failed job with no failed test is
                reported as a build or setup failure, never as a pass
  max-failures  failures listed in full (default 50); the rest are only counted
  json-out      also write the machine-readable record to FILE
  artifacts-file  the run's artifacts as JSON lines {"name", "id"} (gh api .../actions/runs/<id>/artifacts);
                  an evidence file is linked to the artifact whose name fits its kind, and to the run's
                  #artifacts anchor with the artifact's name when the listing lacks it
  run-url       https://<server>/<repo>/actions/runs/<id>, the base of artifact links
  job-url       this job's own log page

Layout, always in this order, an empty section omitted:
  "## <emoji> <title> — <verdict>", a counts sentence, Failures, Flaky, Skips, Totals, Artifacts, Evidence,
  legend, then a collapsed machine-readable block.

Evidence: files under root that explain a failure (flight recordings, Perfetto/systrace, JFR, qlog, keylog,
hs_err/tombstones, logcat, simulator logs, test reports). A failure lists those whose file name contains its method name, the paths its message names, and the files a core-flight/manifest.jsonl lists for it: one object per line,
{"test": "Class.method", "lane": "<job>:<task>", "files": [repo-relative path, ...]}, written by a failed test under
<module>/build/core-flight/, on Android gathered into core-flight/ from the module's pulled
build/outputs/connected_android_test_additional_output/, and under $LOGS/core-flight/ on the interop client; absent
is fine. The rest go under Evidence.

Machine-readable record (schema 1), the same JSON in the summary block and in json-out:
  {"schema": 1, "job": str, "lane": str,
   "verdict": "passed" | "failed" | "build-failed" | "no-results" | "cancelled",
   "totals": {"passed": int, "failed": int, "skipped": int, "flaky": int, "seconds": float},
   "failures": [{"id": "<fully.qualified.Class.method>", "module": str, "task": str, "lane": str,
                 "message_head": str, "artifact": str, "rerun": str, "evidence": [Evidence]}],
   "failures_omitted": int, "evidence": [Evidence], "job_url": str, "run_url": str}
  Evidence = {"kind": "flight"|"coroutines"|"heap"|"perfetto"|"jfr"|"qlog"|"keylog"|"crash"|"logcat"|"simulator-log"|"report",
              "artifact": str, "artifact_url": str, "path": str}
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
LEGEND = "✅ passed · ❌ failed · ⏭️ skipped · ⚠️ needs a look · 🔗 evidence file, linked to the artifact that holds it"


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


# kind -> (path pattern, artifact-name keywords); the first that fits wins, so a qlog or crash log under a core-flight
# directory keeps its own kind, a coroutine dump (DebugProbes' dump, the job tree, the resume trail, or the suspended
# coroutines read from a heap dump) and a heap dump are each their own kind, and flight (a `.trace` or `.loop` file, or any other file under a flight directory) comes last
EVIDENCE = [
    ("perfetto", re.compile(r"perfetto|\.pftrace$|systrace", re.I), ("perfetto", "systrace", "trace")),
    ("jfr", re.compile(r"\.jfr$", re.I), ("jfr",)),
    ("qlog", re.compile(r"\.(qlog|sqlog)(\.\w+)?$", re.I), ("qlog",)),
    ("keylog", re.compile(r"keylog", re.I), ("keylog", "qlog")),
    ("crash", re.compile(r"hs_err_pid|replay_pid|tombstone|\.ips$|crash.*\.(log|txt)$", re.I), ("crash", "tombstone", "reports")),
    ("logcat", re.compile(r"logcat", re.I), ("logcat", "android-test-reports", "reports")),
    ("simulator-log", re.compile(r"(simulator|simctl|syslog)[^/]*\.(log|txt)$", re.I), ("simulator", "reports")),
    ("coroutines", re.compile(r"\.(coroutines|jobs|resumes|suspended)\.txt$", re.I), ("core-flight", "flight")),
    ("heap", re.compile(r"\.hprof(\.gz)?$", re.I), ("core-flight", "flight")),
    ("flight", re.compile(r"\.(trace|loop)$|flight", re.I), ("core-flight", "flight")),
]
MESSAGE_PATH = re.compile(r"[\w./\\-]+\.(?:trace|loop|jfr|qlog|sqlog|pftrace|keylog|log|txt|hprof)\b")
SKIP_DIRS = {".git", "node_modules", ".gradle", ".kotlin", ".idea"}
MAX_EVIDENCE_FILES = 400


def kind_of(path):
    p = path.replace("\\", "/")
    for kind, pattern, _ in EVIDENCE:
        if pattern.search(p):
            return kind
    if re.search(r"build/reports/(androidTests|tests)/.*\.html$", p):
        return "report"
    return None


def evidence_files(root):
    """([(kind, path relative to root)], manifest paths): the files under root that explain a failure."""
    found, manifests = [], []
    for dirpath, dirs, names in os.walk(root):
        dirs[:] = [d for d in dirs if d not in SKIP_DIRS]
        for name in sorted(names):
            rel = os.path.relpath(os.path.join(dirpath, name), root).replace("\\", "/")
            if re.search(r"(^|/)core-flight/manifest\.jsonl$", rel):
                manifests.append(os.path.join(dirpath, name))
                continue
            if rel.endswith("junit-summary.json") or (rel.endswith(".xml") and "/test-results/" in rel):
                continue
            kind = kind_of(rel)
            if kind:
                found.append((kind, rel))
                if len(found) >= MAX_EVIDENCE_FILES:
                    return found, manifests
    return found, manifests


def read_artifacts(path):
    out = {}
    for line in open(path, encoding="utf-8", errors="replace") if path and os.path.exists(path) else []:
        try:
            item = json.loads(line)
            out[item["name"]] = item["id"]
        except (ValueError, KeyError, TypeError):
            continue
    return out


def tokens(name):
    return set(re.split(r"[-_./ ]+", name.lower()))


def artifact_for(kind, artifacts, primary, lane):
    """The run artifact most likely to hold a `kind` file: the first keyword that fits, then the most name tokens in common
    with the job's own artifact and lane; the job's own artifact when nothing fits."""
    keywords = next((k for kind_, _, k in EVIDENCE if kind_ == kind), ())
    fits = next(([n for n in artifacts if k in n.lower()] for k in keywords if any(k in n.lower() for n in artifacts)), [])
    if kind == "report" or not fits:
        return primary
    want = tokens(primary) | tokens(lane)
    return max(fits, key=lambda n: (len(tokens(n) & want), -len(n)))


def link(name, artifacts, run_url):
    """(artifact name, URL): the artifact's own page when the listing has it, else the run's artifacts anchor."""
    if name in artifacts and run_url:
        return f"{run_url}/artifacts/{artifacts[name]}"
    return f"{run_url}#artifacts" if run_url else ""


def make_evidence(kind, path, a, artifacts):
    name = artifact_for(kind, artifacts, a.artifact, a.lane)
    return {"kind": kind, "artifact": name, "artifact_url": link(name, artifacts, a.run_url), "path": path}


def show_evidence(e):
    where = f"[`{e['artifact']}`]({e['artifact_url']})" if e["artifact"] and e["artifact_url"] else (f"`{e['artifact']}`" if e["artifact"] else "no artifact")
    return f"- 🔗 {e['kind']}: {where} · `{e['path']}`"


def manifest_entries(root, paths):
    """Entries of every core-flight/manifest.jsonl (one object per line); a line that does not parse is left out."""
    entries = []
    for path in paths:
        try:
            lines = open(path, encoding="utf-8", errors="replace").read().splitlines()
        except OSError:
            continue
        for line in lines:
            try:
                e = json.loads(line) if line.strip() else None
            except ValueError:
                continue
            if isinstance(e, dict) and isinstance(e.get("files"), list):
                entries.append(e)
    return entries


def evidence_for(ident, message, files, manifest, a, artifacts):
    """Evidence tied to one failure, and the paths it used so the job-level list can leave them out."""
    cls, _, method = ident.rpartition(".")
    simple = cls.split(".")[-1]
    paths = {}
    for kind, rel in files:
        base = os.path.basename(rel)
        if len(method) > 3 and method in base:
            paths[rel] = kind
    for e in manifest:
        if e.get("test") in (ident, f"{simple}.{method}"):
            for f in e["files"]:
                paths[str(f).replace("\\", "/")] = kind_of(str(f)) or "flight"
    for m in MESSAGE_PATH.findall(message or ""):
        rel = m.replace("\\", "/")
        kind = kind_of(rel)
        if kind:
            paths.setdefault(rel, kind)
    return [make_evidence(kind, rel, a, artifacts) for rel, kind in sorted(paths.items())], set(paths)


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
    artifacts = read_artifacts(a.artifacts_file)
    files, manifest_files = evidence_files(a.root)
    manifest = manifest_entries(a.root, manifest_files)
    claimed = set()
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

    if a.job_url:
        out += [f"[Job log]({a.job_url})", ""]
    records = []
    shown = 0
    if failures:
        out += [f"### ❌ Failures ({len(failures)})", ""]
        used = len("\n".join(out))
        for (module, task, android), ident, message in failures[:a.max_failures]:
            gtask = gradle_task(module, task, android)
            rerun = f'./gradlew {gtask} --tests "{ident}"'
            lane = a.lane or "-"
            ev, paths = evidence_for(ident, message, files, manifest, a, artifacts)
            claimed |= paths
            block = [f"<details><summary>❌ <code>{html.escape(ident)}</code> · {html.escape(module)} · {html.escape(task)}</summary>", "",
                     f"Lane: {lane} · Artifact: {'`' + a.artifact + '`' if a.artifact else '-'}", "",
                     "```text", message or "(no failure message)", "```", "", "Rerun:", "", "```sh", rerun, "```", ""]
            if ev:
                block += ["Evidence:", ""] + [show_evidence(e) for e in ev] + [""]
            block += ["</details>", ""]
            size = len("\n".join(block))
            if used + size > BUDGET_BYTES:
                break
            out += block
            used += size
            shown += 1
            records.append({"id": ident, "module": module, "task": task, "lane": a.lane, "artifact": a.artifact,
                            "message_head": clip(message, JSON_HEAD_LINES, 500), "rerun": rerun, "evidence": ev})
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
            name = f"[`{a.artifact}`]({link(a.artifact, artifacts, a.run_url)})" if a.artifact in artifacts else f"`{a.artifact}`"
            out += [f"- {name}: test reports and recordings for this job" + ("" if a.artifact in artifacts else " (uploaded on failure only)") + "."]
        if a.json_out:
            out += [f"- `{os.path.basename(a.json_out)}`: this summary as JSON; it ships with uploads that cover `build/test-results/`."]
        out += [""]
    job_evidence = [make_evidence(k, p, a, artifacts) for k, p in files if p not in claimed and k != "report"]
    if job_evidence:
        out += [f"### Evidence ({len(job_evidence)})", ""]
        out += [show_evidence(e) for e in job_evidence[:30]]
        if len(job_evidence) > 30:
            out += [f"- and {len(job_evidence) - 30} more in the artifacts above"]
        out += [""]
    if unreadable:
        out += ["⚠️ Could not parse: " + ", ".join(f"`{u}`" for u in unreadable[:5]), ""]
    out += [LEGEND, ""]

    record = {"schema": 1, "job": title, "lane": a.lane, "verdict": verdict_id,
              "totals": {"passed": passed, "failed": failed, "skipped": skipped, "flaky": flaky_n, "seconds": round(seconds, 1)},
              "failures": records, "failures_omitted": len(failures) - len(records), "evidence": job_evidence[:30],
              "job_url": a.job_url, "run_url": a.run_url}
    blob = json.dumps(record, indent=2)
    out += ["<details><summary>machine-readable</summary>", "", "```json", blob.replace("```", "'''"), "```", "", "</details>"]
    if a.json_out:
        os.makedirs(os.path.dirname(os.path.abspath(a.json_out)), exist_ok=True)
        with open(a.json_out, "w", encoding="utf-8") as f:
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
    ap.add_argument("--artifacts-file", default="")
    ap.add_argument("--run-url", default="")
    ap.add_argument("--job-url", default="")
    # Bytes, not text: the job summary is UTF-8, and a Windows console's code page (cp1252) cannot encode it.
    sys.stdout.buffer.write((render(ap.parse_args(argv)) + "\n").encode("utf-8"))
    sys.stdout.buffer.flush()
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
