#!/usr/bin/env python3
"""CI red: one command from a failed GitHub Actions run to its failed tests, their evidence and the commands that rerun them.

Usage: python3 -I .github/scripts/ci-red.py <run-id> [--repo OWNER/NAME] [--cache DIR] [--no-download] [--job SUBSTRING]
       python3 -I .github/scripts/ci-red.py --offline DIR [<run-id>]      (fixtures: no network, no downloads)
       python3 -I .github/scripts/ci-red.py --coverage                    (which lanes upload flight bundles and replay files)
       scripts/ci-red <run-id>                                            (the same, from the repo root)

For every failed job of the run it prints:
  1. the job, the step that failed, its failed Gradle tasks and each failed test (class, method, platform such as [jvm],
     [js, node], [linuxX64], K/N gtest "[  FAILED  ]" lines), deduplicated, with the first assertion line;
  2. for each failed test, the flight bundle and replay file found in the lane's artifacts. Only the lane's own report
     artifact is downloaded, into <cache>/artifacts/<name>/ (default build/ci-red/<run>/, gitignored). Other artifacts
     of the lane (JFR, leak kit, perf) are listed with the command that fetches them;
  3. the command that reruns the test on the matching lane: Gradle task and --tests filter, the lane's flags
     (read from the workflow's matrix, so the JDK 17 / JNI job gets -PjvmTestLauncher=17 -PquicheJvmBackend=jni), the
     K/N gtest filter for a native binary, and the rig (Mac, Linux rig, Windows lane);
  4. for the interop gate job: the REGRESSION / NEW / MISSING / STALE cells of its verdict table and the cell's
     sqlog / pcap / keylog files from the interop-logs artifact;
  5. a failed job with no failed test labelled as infrastructure (apt lock, runner lost, timeout, disk, network) or as a
     build failure, never as a test failure.

Logs come from `gh api --allow-escape-sequences repos/<repo>/actions/jobs/<id>/logs`, are stripped of ANSI escapes and
cached per job id, so a second run of the same run id spends no REST calls on them. Standard library only.
"""
import argparse
import base64
import json
import os
import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
WORKFLOWS = ROOT / ".github" / "workflows"
DEFAULT_REPO = "DitchOoM/socket"
ANSI = re.compile(r"\x1b\[[0-9;?]*[A-Za-z]")
STAMP = re.compile(r"^\d{4}-\d\d-\d\dT[\d:.]+Z ?")
FAILED_CONCLUSIONS = ("failure", "timed_out", "startup_failure")
GATING = ("REGRESSION", "NEW", "MISSING", "STALE")
MARKER = "::core-flight-file::"


# ---------------------------------------------------------------- logs

def clean(text):
    return "\n".join(STAMP.sub("", ANSI.sub("", ln)).rstrip("\r") for ln in text.splitlines())


class Source:
    """Where a run comes from: GitHub through gh, or a fixture directory."""

    def __init__(self, repo, run, cache, offline):
        self.repo, self.run, self.cache, self.offline = repo, run, Path(cache), offline
        self.cache.mkdir(parents=True, exist_ok=True)

    def gh(self, *args):
        p = subprocess.run(["gh", *args], stdin=subprocess.DEVNULL, capture_output=True, text=True)
        if p.returncode != 0:
            sys.exit(f"ci-red: gh {' '.join(args[:3])} failed: {p.stderr.strip()[:300]}")
        return p.stdout

    def run_json(self):
        if self.offline:
            return json.loads((self.offline / "run.json").read_text())
        f = self.cache / "run.json"
        if not f.exists():
            f.write_text(self.gh("run", "view", self.run, "--repo", self.repo, "--json",
                                 "jobs,name,workflowName,headSha,conclusion,url,attempt"))
        return json.loads(f.read_text())

    def artifacts(self):
        """{name: size in bytes} of the run's artifacts."""
        if self.offline:
            f = self.offline / "artifacts.txt"
            text = f.read_text() if f.exists() else ""
        else:
            f = self.cache / "artifacts.txt"
            if not f.exists():
                f.write_text(self.gh("api", "--paginate", f"repos/{self.repo}/actions/runs/{self.run}/artifacts",
                                     "-q", '.artifacts[] | select(.expired|not) | "\\(.name) \\(.size_in_bytes)"'))
            text = f.read_text()
        out = {}
        for ln in text.splitlines():
            parts = ln.split()
            if parts:
                out[parts[0]] = int(parts[1]) if len(parts) > 1 and parts[1].isdigit() else 0
        return out

    def log(self, job_id):
        if self.offline:
            f = self.offline / "logs" / f"{job_id}.log"
            return clean(f.read_text(errors="replace")) if f.exists() else ""
        f = self.cache / "logs" / f"{job_id}.log"
        if not f.exists():
            f.parent.mkdir(parents=True, exist_ok=True)
            f.write_text(clean(self.gh("api", "--allow-escape-sequences",
                                       f"repos/{self.repo}/actions/jobs/{job_id}/logs")))
        return clean(f.read_text(errors="replace"))

    def artifact_dir(self, name, download):
        """The local directory holding artifact `name`, downloaded on first use; None when it is not there."""
        if self.offline:
            d = self.offline / "artifacts" / name
            return d if d.is_dir() else None
        d = self.cache / "artifacts" / name
        if d.is_dir() and any(d.iterdir()):
            return d
        if not download:
            return None
        d.mkdir(parents=True, exist_ok=True)
        p = subprocess.run(["gh", "run", "download", self.run, "--repo", self.repo, "-n", name, "-D", str(d)],
                           stdin=subprocess.DEVNULL, capture_output=True, text=True)
        if p.returncode != 0:
            print(f"ci-red: could not download {name}: {p.stderr.strip()[:200]}", file=sys.stderr)
            return None
        return d


# ---------------------------------------------------------------- parsing a job log

STYLE_A = re.compile(r"^([A-Za-z_][\w$]*)\[([^\]]+)\] > (.+?)\[([^\]]+)\] FAILED$")
STYLE_B = re.compile(r"^((?:[a-z_]\w*\.)+[A-Z][\w$]*)\.([^\[\s]+)\[(.+)\] FAILED$")
STYLE_C = re.compile(r"^([A-Z][\w$]*) > (.+) FAILED$")
TASK_HEADER = re.compile(r"^> Task (:\S+?)( FAILED)?$")
EXEC_FAILED = re.compile(r"^Execution failed for task '(:[^']+)'")
GTEST_RUN = re.compile(r"^\[ RUN\s+\] (\S+)")
GTEST_FAILED = re.compile(r"^\[\s+FAILED\s+\] ([\w.$]+)( \(\d+ ms\))?$")
KEXE_PATH = re.compile(r"^=+ (?:\./)?(?:(.+?)/)?build/bin/(\w+)/\w+/test\.kexe =+$")
GAP_LINE = re.compile(r"^##\[error\]([\w.$]+)\.([^.\[]+)\[([^\]]+)\] \(([^)]+)\) failed with no evidence")
REPRO = re.compile(r"\[REPRO\] (\S+)")
GATE_HEADER = re.compile(r"^\| Verdict \| Direction \| Peer \| Test \|")
INFRA = [
    (r"Could not get lock|Unable to acquire the dpkg frontend lock|dpkg frontend lock", "apt/dpkg lock held by another process"),
    (r"runner has received a shutdown signal|lost communication with the server|The hosted runner lost", "runner lost or shut down"),
    (r"exceeded the maximum execution time|The operation was canceled|##\[error\]The job was canceled", "job timed out or was cancelled"),
    (r"No space left on device", "runner disk full"),
    (r"Temporary failure in name resolution|Could not resolve host|Connection reset by peer|Read timed out|"
     r"Unable to download|HTTP (?:5\d\d|429)|rate limit exceeded|Failed to connect to", "network or download failure"),
]


def platform_of(raw):
    """'js, browser, ChromeHeadless158.0.0.0, Linuxx86_64' -> 'js, browser'; 'jvm' -> 'jvm'."""
    parts = [p.strip() for p in raw.split(",")]
    if parts[0] in ("js", "wasmJs", "wasmWasi") and len(parts) > 1:
        return ", ".join(parts[:2])
    return parts[0]


def first_line(lines, start, limit=240):
    """The first assertion line after a FAILED line: skips blanks and stack frames, joins a trailing colon."""
    found = None
    for i in range(start, min(start + 25, len(lines))):
        s = lines[i].strip()
        if not s or s.startswith("at ") or s.startswith("TEST STDERR"):
            continue
        if re.match(r"^(> Task|\[|[A-Za-z_][\w$]*(\[[^\]]+\])? > .+ FAILED$|(?:[a-z_]\w*\.)+[A-Z][\w$]*\.\S+ FAILED$)", s) and found is None:
            return ""
        found = s
        if s.endswith(":") and i + 1 < len(lines) and lines[i + 1].strip():
            nxt = next((x.strip() for x in lines[i + 1:i + 6] if x.strip()), "")
            found = f"{s} {nxt}"
        break
    return (found or "")[:limit]


def repro_tokens(lines, start):
    out = []
    for i in range(start, min(start + 80, len(lines))):
        if STYLE_A.match(lines[i]) or STYLE_B.match(lines[i]) or TASK_HEADER.match(lines[i]):
            break
        out += REPRO.findall(lines[i])
    return list(dict.fromkeys(out))


def parse_log(text, job_name):
    lines = text.splitlines()
    tasks = {}      # task -> line of its last header
    failed_tasks = []
    for i, ln in enumerate(lines):
        m = TASK_HEADER.match(ln)
        if m:
            tasks.setdefault(m.group(1), []).append(i)
            if m.group(2) and m.group(1) not in failed_tasks:
                failed_tasks.append(m.group(1))
        m = EXEC_FAILED.match(ln)
        if m and m.group(1) not in failed_tasks:
            failed_tasks.append(m.group(1))
    gaps = {}
    for ln in lines:
        m = GAP_LINE.match(ln)
        if m:
            gaps[(m.group(1).rsplit(".", 1)[-1], m.group(2))] = (m.group(1), m.group(4))
    failures = {}

    def add(cls, method, plat, msg, line, fq=None, module=None, gtest=None, repro=()):
        key = (cls, method, plat)
        f = failures.setdefault(key, dict(cls=cls, method=method, platform=plat, message=msg, line=line, fq=fq,
                                          module=module, gtest=gtest, repro=list(repro)))
        f["message"] = f["message"] or msg
        f["fq"] = f["fq"] or fq
        f["module"] = f["module"] or module
        f["gtest"] = f["gtest"] or gtest
        for t in repro:
            if t not in f["repro"]:
                f["repro"].append(t)

    kexe_module = kexe_target = None
    run_name, run_start = None, 0
    for i, ln in enumerate(lines):
        km = KEXE_PATH.match(ln)
        if km:
            kexe_module, kexe_target = km.group(1) or None, km.group(2)
            continue
        m = GTEST_RUN.match(ln)
        if m:
            run_name, run_start = m.group(1), i + 1
            continue
        m = GTEST_FAILED.match(ln)
        if m:
            name = m.group(1)
            if m.group(2) is None:
                continue  # the summary list repeats the names; the line with the duration is the one that carries the run
            cls_fq, _, method = name.rpartition(".")
            msg = ""
            if run_name == name:
                for j in range(run_start, i):
                    s = lines[j].strip()
                    if s and not s.startswith(("at ", "[")) and not s.startswith("TEST "):
                        msg = s[:240]
                        break
            add(cls_fq.rsplit(".", 1)[-1], method, kexe_target or native_target(job_name), msg, i, fq=cls_fq,
                module=(kexe_module or "").replace("/", ":") or None,
                gtest=f"{cls_fq}.{method}")
            continue
        for rx, style in ((STYLE_A, "A"), (STYLE_B, "B"), (STYLE_C, "C")):
            m = rx.match(ln)
            if not m:
                continue
            if style == "A":
                cls, plat, method = m.group(1), m.group(2), m.group(3)
                fq = None
            elif style == "B":
                fq, method, plat = m.group(1), m.group(2), m.group(3)
                cls = fq.rsplit(".", 1)[-1]
            else:
                cls, method, plat, fq = m.group(1), m.group(2), "", None
            add(cls, method, platform_of(plat) if plat else "", first_line(lines, i + 1), i, fq=fq,
                repro=repro_tokens(lines, i + 1))
            break
    for f in failures.values():
        if not f["fq"] or not f["module"]:
            g = gaps.get((f["cls"], f["method"]))
            if g:
                f["fq"] = f["fq"] or g[0]
                f["module"] = f["module"] or g[1]
    gate = parse_gate(lines)
    return dict(tasks=tasks, failed_tasks=failed_tasks, failures=list(failures.values()), gate=gate,
                gap=[ln for ln in lines if ln.startswith("evidence gap check:")],
                infra=infra_of(lines), wrong=what_went_wrong(lines))


def native_target(job_name):
    n = job_name.lower()
    for key, target in (("macos", "macosArm64"), ("linux arm64", "linuxArm64"), ("linux x64", "linuxX64"), ("ios", "iosSimulatorArm64")):
        if key in n:
            return target
    return "native"


def parse_gate(lines):
    rows, on = [], False
    for ln in lines:
        if GATE_HEADER.match(ln):
            on = True
            continue
        if on:
            if not ln.startswith("|"):
                on = False
                continue
            cells = [c.strip() for c in ln.strip().strip("|").split("|")]
            if len(cells) >= 6 and cells[0].split(" ")[0] in GATING:
                rows.append(dict(verdict=cells[0], direction=cells[1], peer=cells[2], test=cells[3],
                                 result=cells[4], expected=cells[5], note=cells[6] if len(cells) > 6 else ""))
    return rows


def infra_of(lines):
    for rx, label in INFRA:
        for ln in lines:
            if re.search(rx, ln):
                return label, ln.strip()[:200]
    return None


def what_went_wrong(lines):
    for i, ln in enumerate(lines):
        if ln.startswith("* What went wrong:"):
            return [x.strip() for x in lines[i + 1:i + 5] if x.strip()][:3]
    return []


# ---------------------------------------------------------------- lanes, read from the workflows

def job_block(workflow, key):
    path = WORKFLOWS / workflow
    if not path.exists():
        return []
    lines, out, on = path.read_text().splitlines(), [], False
    for ln in lines:
        if re.match(rf"^  {re.escape(key)}:\s*$", ln):
            on = True
            continue
        if on and re.match(r"^  \S", ln):
            break
        if on:
            out.append(ln)
    return out


def matrix_entries(workflow, key):
    """The matrix entries of a job in file order: [{name, slug, args, ...}], so an entry's position is its strategy.job-index."""
    entries, cur, in_matrix = [], None, False
    for ln in job_block(workflow, key):
        if re.match(r"^\s+(steps|exclude):", ln):  # what `exclude` names is no entry of its own
            break
        if re.match(r"^\s+matrix:", ln):
            in_matrix = True
            continue
        if not in_matrix:
            continue
        m = re.match(r"^\s+- (\w[\w-]*): (.*)$", ln)
        if m and (cur is None or m.group(1) == next(iter(cur))):
            cur = {m.group(1): unquote(m.group(2))}
            entries.append(cur)
            continue
        m = re.match(r"^\s+(\w[\w-]*): (.*)$", ln)
        if m and cur is not None and not ln.lstrip().startswith("#"):
            cur[m.group(1)] = unquote(m.group(2))
    return entries


def unquote(v):
    v = v.strip()
    if len(v) >= 2 and v[0] == v[-1] and v[0] in "\"'":
        v = v[1:-1]
    return v


def local_args(args, leg_name=""):
    """The leg's Gradle flags as a developer types them: the CI-only JDK discovery property goes, the backend the leg's
    name implies stays explicit (the JDK 17 leg runs JNI because a launcher below 21 defaults to it)."""
    keep = [a for a in re.findall(r'"[^"]*"|\S+', args or "") if "installations.fromEnv" not in a]
    flat = " ".join(a.strip('"') for a in keep)
    if "quicheJvmBackend" not in flat:
        if "JNI" in leg_name:
            flat = (flat + " -PquicheJvmBackend=jni").strip()
        elif "FFM" in leg_name and "-PquicheJvmBackend" not in flat:
            flat = (flat + " -PquicheJvmBackend=ffm").strip()
    return flat


class Lane:
    def __init__(self, pattern, rig, workflow=None, job=None, artifacts=(), extras=(), pick=None, flags=None):
        self.rx = re.compile(pattern)
        self.rig, self.workflow, self.job = rig, workflow, job
        self.artifacts, self.extras, self.pick, self.flags = list(artifacts), list(extras), pick, flags

    def resolve(self, job_name):
        m = self.rx.search(job_name)
        if not m:
            return None
        info = dict(rig=self.rig, flags="", artifacts=[], extras=[], leg=m.groupdict().get("leg", ""), entry={})
        entry, idx = {}, 0
        if self.workflow and self.job:
            entries = matrix_entries(self.workflow, self.job)
            leg = m.groupdict().get("leg")
            if self.pick:
                entry, idx = self.pick(entries, m)
            elif leg is not None:
                for i, e in enumerate(entries):
                    if e.get("name") == leg:
                        entry, idx = e, i
        subs = dict(i=idx, slug=entry.get("slug", ""), **{k: v for k, v in m.groupdict().items() if v is not None})
        info["entry"] = entry
        info["artifacts"] = [a.format(**subs) for a in self.artifacts]
        info["extras"] = [a.format(**subs) for a in self.extras]
        raw = entry.get("args", "")
        info["flags"] = self.flags(entry, m) if self.flags else local_args(raw, info["leg"])
        return info


def windows_pick(entries, m):
    suffix = m.group("suffix") or ""
    jfr = "true" if "JFR" in suffix or "JDK 21" in suffix else "false"
    launcher = "21" if "JDK 21" in suffix else ""
    part = next((p for p in ("quic", "tcp", "gates") if p in suffix), "rest")
    for i, e in enumerate(entries):
        if e.get("jfr") == jfr and e.get("launcher", "") == launcher and e.get("part", "rest") == part:
            return e, i
    return {}, 0


def windows_artifact(entry):
    return "windows-jvm-test-results" + ("-jfr" if entry.get("jfr") == "true" else "") + (
        "-jdk21" if entry.get("launcher") == "21" else "") + ("" if entry.get("part", "rest") == "rest" else "-" + entry["part"])


LANES = [
    Lane(r"Linux / (?P<leg>JVM|JVM / HTTP and conformance|JS / Wasm|Android / static checks)$", "Linux rig (x64)", "build-linux.yaml", "checks-tests",
         ["test-reports-linux-{slug}"],
         ["leakkit-linux-checks-tests-{slug}", "jfr-ring-linux-checks-tests-{slug}", "jfr-evidence-linux-{slug}", "perf-evidence-linux-{slug}"]),
    # One job until 2026-12-22; kept for the runs from before.
    Lane(r"Linux / JVM / JS / Android$", "Linux rig (x64)", artifacts=["test-reports-linux"],
         extras=["leakkit-linux-checks-tests", "jfr-ring-linux-checks-tests", "jfr-evidence-linux", "perf-evidence-linux"]),
    Lane(r"Linux / JVM / slow modules \((?P<leg>.+)\)$", "Linux rig (x64)", "build-linux.yaml", "slow-jvm-modules",
         ["test-reports-linux-slow-{slug}"],
         ["leakkit-linux-slow-{slug}", "jfr-ring-linux-slow-{slug}", "jfr-evidence-linux-slow-{slug}"], flags=lambda e, m: ""),
    Lane(r"QUIC quiche JVM \((?P<leg>.+)\)$", "Linux rig (x64)", "build-linux.yaml", "quiche-jvm",
         ["test-reports-linux-quiche-jvm-{i}"],
         ["leakkit-linux-quiche-jvm-{i}", "jfr-evidence-linux-quiche-jvm-{i}", "jfr-ring-linux-quiche-jvm-{slug}",
          "perf-evidence-linux-quiche-jvm-{i}"]),
    Lane(r"Lincheck quiche \((?P<leg>.+)\)$", "Linux rig (x64)", "build-linux.yaml", "lincheck-quiche",
         ["test-reports-linux-lincheck-quiche-{i}"], flags=lambda e, m: ""),
    Lane(r"Autobahn conformance \(WebSocket, JVM\)$", "Linux rig (x64)", artifacts=["test-reports-linux-autobahn", "autobahn-report"]),
    Lane(r"Lincheck \((?P<leg>.+)\)$", "Linux rig (x64)", "build-linux.yaml", "lincheck",
         ["test-reports-linux-lincheck-{i}"], flags=lambda e, m: ""),
    Lane(r"JVM tests \(JDK 21\)$", "Linux rig (x64)", artifacts=["test-reports-linux-jvm-jdk21"],
         flags=lambda e, m: "-PjvmTestLauncher=21"),
    Lane(r"Integration Tests \(Linux x64\)$", "Linux rig (x64)", artifacts=["core-flight-linux-x64-native"]),
    Lane(r"Integration Tests \(Linux ARM64\)$", "Linux rig (arm64)", artifacts=["core-flight-linux-arm64-native"]),
    Lane(r"Integration Tests \(Linux ARM64, quic (?P<n>[12])\)$", "Linux rig (arm64)", artifacts=["core-flight-linux-arm64-native-quic-{n}"]),
    Lane(r"Integration Tests \(macOS ARM64, (?P<leg>.+)\)$", "Mac (Apple silicon)", "build-apple.yaml", "integration-macos-arm64",
         ["core-flight-macos-arm64-native-{slug}", "macos-arm64-test-log-{slug}"], flags=lambda e, m: ""),
    # One job until 2026-12-22.
    Lane(r"Integration Tests \(macOS ARM64\)$", "Mac (Apple silicon)",
         artifacts=["core-flight-macos-arm64-native", "macos-arm64-test-log"]),
    Lane(r"JVM quiche \((?P<leg>.+)\)$", "Mac (Apple silicon)", "build-apple.yaml", "jvm-tests",
         ["test-reports-apple-jvm-{slug}"], ["perf-gates-apple-{slug}"]),
    Lane(r"K/N (?P<leg>.+)$", "Mac (Apple silicon)", "build-apple.yaml", "kn-tests", ["test-reports-apple-kn-{i}"],
         flags=lambda e, m: ""),
    Lane(r"android-emulator \((?P<api>\d+), (?P<shard>[^)]+)\)", "Android emulator (Linux rig with KVM)",
         artifacts=["android-test-reports-{api}-{shard}", "core-flight-android-api{api}-{shard}"],
         extras=["perfetto-ring-api{api}-{shard}"], flags=lambda e, m: ""),
    Lane(r"Windows JVM Tests(?: \((?P<suffix>[^()]+(?:\) \([^()]+)?)\))?$", "Windows lane (Windows x64 host)", "review.yaml", "build-windows",
         [], pick=windows_pick, flags=lambda e, m: local_args(e.get("args", ""), "JNI")),
    Lane(r"QUIC malloc-check", "Linux rig (x64)", artifacts=["test-reports-malloc-check"],
         flags=lambda e, m: "-PquicMallocCheck -PquicheJvmBackend=jni"),
]


def lane_of(job_name):
    for lane in LANES:
        info = lane.resolve(job_name)
        if info:
            if lane.rx.pattern.startswith("Windows"):
                info["artifacts"] = [windows_artifact(info["entry"])]
            return info
    return dict(rig=rig_of(job_name), flags="", artifacts=[], extras=[], leg="", entry={})


def rig_of(name):
    n = name.lower()
    if "windows" in n:
        return "Windows lane (Windows x64 host)"
    if "macos" in n or "apple" in n or "ios" in n or "k/n" in n:
        return "Mac (Apple silicon)"
    if "arm64" in n:
        return "Linux rig (arm64)"
    return "Linux rig (x64)"


JS_TASKS = {"js, node": "jsNodeTest", "js, browser": "jsBrowserTest", "wasmJs, node": "wasmJsNodeTest",
            "wasmJs, browser": "wasmJsBrowserTest", "wasmWasi, node": "wasmWasiNodeTest"}


def task_name_for(platform):
    if platform in JS_TASKS:
        return JS_TASKS[platform]
    if platform == "jvm":
        return "jvmTest"
    if re.fullmatch(r"(linux|macos|ios|tvos|watchos|mingw)\w*", platform):
        return platform + "Test"
    return None


def choose_task(f, parsed):
    """The Gradle task that ran a test: the nearest header of the task its platform runs in, else the nearest failed task."""
    want = task_name_for(f["platform"])
    if f.get("module") and want:
        return f":{f['module']}:{want}" if not f["module"].startswith(":") else f"{f['module']}:{want}"
    cands = []
    for task, at in parsed["tasks"].items():
        if want and task.rsplit(":", 1)[-1] != want:
            continue
        if not want and task not in parsed["failed_tasks"]:
            continue
        cands += [(abs(i - f["line"]) - (0 if task in parsed["failed_tasks"] else 0.5), task) for i in at]
    if cands:
        return min(cands)[1]
    named = [t for t in parsed["failed_tasks"] if want and t.rsplit(":", 1)[-1] == want]
    if len(named) == 1:
        return named[0]
    if want and len(parsed["failed_tasks"]) == 1:
        return parsed["failed_tasks"][0]
    return None


def rerun(f, task, lane):
    env = [t for t in f["repro"] if re.fullmatch(r"[A-Z_][A-Z0-9_]*=\S*", t)]
    extra = [t for t in f["repro"] if t not in env]
    if f["gtest"]:
        pre = [f"{' '.join(env)} " if env else ""]
        gradle = f"./gradlew :{f['module']}:{f['platform']}Test --tests \"{f['gtest']}\"" if f["module"] else \
            f"./gradlew <module>:{f['platform']}Test --tests \"{f['gtest']}\""
        binary = (f"{f['module']}/" if f["module"] else "<module>/") + f"build/bin/{f['platform']}/debugTest/test.kexe"
        return [f"gradle: {pre[0]}{gradle}",
                f"binary: {pre[0]}./{binary} --ktest_filter={f['gtest']}   (cwd = repo root, after ./gradlew linkDebugTest"
                f"{f['platform'][:1].upper()}{f['platform'][1:]})"]
    target = f["fq"] or f"*{f['cls']}"
    if f["platform"] in ("jvm", ""):
        flt = f"{target}.{f['method']}*"
    else:
        flt = f"{target}.{f['method']}"
    parts = ([" ".join(env)] if env else []) + [f"./gradlew {task or '<task>'}", f'--tests "{flt}"']
    if lane["flags"]:
        parts.append(lane["flags"])
    parts += extra
    cmd = " ".join(p for p in parts if p)
    notes = []
    if f["platform"] == "js, browser":
        notes.append("needs a headless Chrome (CHROME_BIN); CI runs it on the Linux rig")
    if lane["rig"].startswith("Windows"):
        cmd = cmd.replace("./gradlew", ".\\gradlew.bat")
    return [cmd] + notes


# ---------------------------------------------------------------- evidence in downloaded artifacts

def find_files(root):
    for dirpath, _, names in os.walk(root):
        for n in sorted(names):
            yield Path(dirpath) / n


def evidence_for(f, roots):
    """{'flight': [...], 'replay': [...], 'report': [...]} for one failure under the downloaded artifact roots."""
    method = re.sub(r"\[.*$", "", f["method"])
    out = {"flight": [], "replay": [], "report": []}
    names = {f"{f['cls']}.{method}", f"{f['fq']}.{method}" if f["fq"] else None}
    for root in roots:
        for p in find_files(root):
            s = p.as_posix()
            base = p.name
            # the artifact root of a core-flight-* upload is itself the contents of build/core-flight
            in_flight = "/core-flight/" in s or "/core-flight-" in s
            if in_flight and base == "manifest.jsonl" and "core-flight" in s:
                for ln in p.read_text(errors="replace").splitlines():
                    try:
                        o = json.loads(ln)
                    except ValueError:
                        continue
                    if o.get("test") in names:
                        for fn in o.get("files", []):
                            hit = next((q for q in find_files(root) if q.as_posix().endswith(fn)), None)
                            kind = "replay" if "replay" in fn.lower() else "flight"
                            out[kind].append(str(hit or fn))
                continue
            if in_flight and (base.startswith(method + ".") or base.startswith(method + "-")
                              or (f"/{f['cls']}/" in s and (base.startswith(method) or f".{method}." in base))):
                out["replay" if "replay" in base and not base.startswith("replay_pid") else "flight"].append(str(p))
            elif re.search(r"/test-results/.+TEST-.*" + re.escape(f["cls"]) + r".*\.xml$", s):
                out["report"].append(str(p))
    return {k: list(dict.fromkeys(v)) for k, v in out.items()}


def marker_files(log, directory):
    """Files a browser test printed to the log as `::core-flight-file::<path>::<base64>::end::` (a browser cannot write files):
    decoded under `directory`, returned as [(path in the bundle, file written here)]. The line may be wrapped in a quote or a log prefix."""
    found = []
    for ln in log.splitlines():
        if MARKER not in ln:
            continue
        body = ln.split(MARKER, 1)[1].split("::end::", 1)[0]
        path, _, data = body.partition("::")
        if not path or not data:
            continue
        try:
            raw = base64.b64decode(data)
        except ValueError:
            continue
        target = Path(directory) / re.sub(r"[^A-Za-z0-9._/-]", "_", path).lstrip("/")
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(raw)
        found.append((path, str(target)))
    return found


# ---------------------------------------------------------------- interop cells

def shard_of(test):
    try:
        shards = json.loads((ROOT / "test-harness" / "quic-interop" / "shards.json").read_text())
    except (OSError, ValueError):
        return "rest"
    for name, tests in shards.items():
        if isinstance(tests, list) and test in tests:
            return name
    return "rest"


def interop_evidence(src, row, download):
    shard = shard_of(row["test"])
    found = []
    for kind in ("logs", "results"):
        name = f"interop-{kind}-{row['direction']}-{row['peer']}-{shard}"
        d = src.artifact_dir(name, download)
        found.append((name, d))
    files = {"sqlog": [], "pcap": [], "keylog": [], "jfr": [], "log": [], "tarball": []}
    for name, d in found:
        if d is None:
            continue
        for p in find_files(d):
            s = p.as_posix()
            if f"/{row['test']}/" not in s and "failed-logs" not in s:
                continue
            if p.suffix in (".sqlog", ".qlog"):
                files["sqlog"].append(str(p))
            elif p.suffix in (".pcap", ".pcapng"):
                files["pcap"].append(str(p))
            elif p.name == "keys.log":
                files["keylog"].append(str(p))
            elif p.suffix == ".jfr":
                files["jfr"].append(str(p))
            elif p.name.endswith(".tar.gz"):
                files["tarball"].append(str(p))
            elif p.name in ("output.txt", "log.txt", "container.log"):
                files["log"].append(str(p))
    named = re.findall(r"[\w-]+\.sqlog", row["note"])
    files["sqlog"].sort(key=lambda q: (not any(q.endswith(n) for n in named), q))
    return found, files


# ---------------------------------------------------------------- output

def out(s=""):
    print(s)


def report_job(src, job, a):
    jid, name = job["databaseId"], job["name"]
    log = src.log(jid)
    parsed = parse_log(log, name)
    lane = lane_of(name)
    failed_steps = [s["name"] for s in job.get("steps", []) if s.get("conclusion") == "failure"]
    out(f"JOB {name}  [{job.get('conclusion')}]")
    if job.get("url"):
        out(f"  url: {job['url']}")
    if failed_steps:
        out(f"  failed step: {'; '.join(failed_steps)}")
    if parsed["failed_tasks"]:
        out(f"  failed Gradle tasks: {', '.join(parsed['failed_tasks'])}")
    out(f"  lane: {lane['rig']}" + (f"; flags: {lane['flags']}" if lane["flags"] else ""))
    fails, gate = parsed["failures"], parsed["gate"]
    if not fails and not gate:
        kind = parsed["infra"]
        if kind:
            out(f"  INFRA FAILURE (no test failed): {kind[0]}")
            out(f"    log: {kind[1]}")
        else:
            out("  BUILD/SETUP FAILURE (no test failed, no infra signature)")
            for w in parsed["wrong"]:
                out(f"    {w}")
        out()
        return [], []
    roots = []
    if fails:
        avail = src.artifacts()
        for art in lane["artifacts"]:
            if art in avail or src.offline:
                d = src.artifact_dir(art, a.download)
                if d:
                    roots.append(d)
                    out(f"  artifact: {art} -> {d}")
                elif not a.download:
                    out(f"  artifact: {art} (not downloaded: --no-download)")
            else:
                out(f"  artifact: {art} is not in this run's artifact list")
        avail_extras = [x for x in lane["extras"] if x in avail]
        if avail_extras:
            out("  more evidence, not downloaded: " + ", ".join(avail_extras))
            out(f"    gh run download {src.run} -n <name> -D {src.cache}/artifacts/<name>")
        out(f"  FAILED TESTS ({len(fails)}):")
    seen = []
    marked = marker_files(log, src.cache / "markers" / str(jid)) if fails else []
    if marked:
        out(f"  browser bundle files printed to the log: {len(marked)} (decoded under {src.cache / 'markers' / str(jid)})")
    gapless = 0
    for f in sorted(fails, key=lambda x: (x["cls"], x["method"], x["platform"])):
        task = choose_task(f, parsed)
        plat = f"[{f['platform']}]" if f["platform"] else ""
        out(f"  - {f['cls']}.{f['method']} {plat}".rstrip() + (f"   ({f['module']})" if f["module"] else ""))
        out(f"      assertion: {f['message'] or '(none printed)'}")
        ev = evidence_for(f, roots) if roots else {"flight": [], "replay": [], "report": []}
        method = re.sub(r"\[.*$", "", f["method"])
        for path, written in marked:
            if f"/{f['cls']}/" in path and os.path.basename(path).startswith(method + "."):
                ev["replay" if "replay" in path else "flight"].append(written)
        if ev["flight"] or ev["replay"]:
            gapless += 1
        for kind in ("flight", "replay", "report"):
            if ev[kind]:
                for p in ev[kind][:6]:
                    out(f"      {kind}: {p}")
                if len(ev[kind]) > 6:
                    out(f"      {kind}: ... and {len(ev[kind]) - 6} more")
            elif kind != "report":
                why = "no file in the downloaded artifact" if roots else "artifact not available"
                out(f"      {kind}: none ({why})")
        for i, c in enumerate(rerun(f, task, lane)):
            out(f"      {'rerun on ' + lane['rig'] + ': ' if i == 0 else '  '}{c}")
        seen.append(f)
    for r in gate:
        out(f"  GATING CELL {r['verdict']}: {r['direction']} / {r['peer']} / {r['test']}: {r['result']} (expected {r['expected']})")
        if r["note"]:
            out(f"      note: {r['note'][:300]}")
        found, files = interop_evidence(src, r, a.download)
        for n, d in found:
            out(f"      artifact: {n}" + (f" -> {d}" if d else " (not downloaded: --no-download)" if not a.download else " (not in this run)"))
        for kind, paths in files.items():
            for p in paths[:4]:
                out(f"      {kind}: {p}")
            if len(paths) > 4:
                out(f"      {kind}: ... and {len(paths) - 4} more in {os.path.dirname(paths[4])}")
        out(f"      cell: test-harness/quic-interop, direction={r['direction']} peer={r['peer']} test={r['test']} "
            f"(shard {shard_of(r['test'])})")
        out(f"      replay the cell's network locally: scripts/interop-to-sim {src.run} {r['direction']}/{r['peer']}/{r['test']} --install"
            "   (docs/docs/quic/interop-to-sim.md)")
    if fails:
        if roots:
            out(f"  evidence check here: {gapless} of {len(seen)} failed test(s) have a flight bundle or replay file in the downloaded artifacts")
        else:
            why = "--no-download" if not a.download else "no artifact of this lane to read"
            out(f"  evidence check here: not run ({why}: no bundle was looked at)")
    if parsed["gap"]:
        said = parsed["gap"][0].split(":", 1)[1].strip()
        out(f"  evidence gap check the job itself ran: {said}")
    out()
    return seen, gate


def main(argv):
    ap = argparse.ArgumentParser(prog="ci-red", add_help=True)
    ap.add_argument("run", nargs="?")
    ap.add_argument("--repo", default=DEFAULT_REPO)
    ap.add_argument("--cache")
    ap.add_argument("--offline")
    ap.add_argument("--no-download", dest="download", action="store_false")
    ap.add_argument("--job", help="only jobs whose name contains this text")
    ap.add_argument("--coverage", action="store_true")
    a = ap.parse_args(argv)
    if a.coverage:
        return coverage()
    if not a.run and not a.offline:
        ap.error("a run id (or --offline DIR) is required")
    run = a.run or "offline"
    cache = a.cache or os.path.join(os.environ.get("CI_RED_CACHE", str(ROOT / "build" / "ci-red")), run)
    src = Source(a.repo, run, cache, Path(a.offline) if a.offline else None)
    data = src.run_json()
    jobs = [j for j in data["jobs"] if j.get("conclusion") in FAILED_CONCLUSIONS and (not a.job or a.job in j["name"])]
    out(f"RUN {run}: {data.get('workflowName', '')} -> {data.get('conclusion')}  {len(jobs)} failed job(s)")
    out()
    tests, cells = [], []
    for j in jobs:
        t, g = report_job(src, j, a)
        tests += [(j["name"], f) for f in t]
        cells += [(j["name"], r) for r in g]
    out("SUMMARY")
    grouped = {}
    for jn, f in tests:
        grouped.setdefault((jn, f["cls"], f["method"]), []).append(f["platform"] or "-")
    for (jn, cls, method), plats in grouped.items():
        shown = [p for p in plats if p != "-"]
        out(f"  test  {cls}.{method}" + (f" [{'; '.join(shown)}]" if shown else "") + f" <- {jn}")
    for jn, r in cells:
        out(f"  cell  {r['verdict']} {r['direction']}/{r['peer']}/{r['test']} <- {jn}")
    infra = [j["name"] for j in jobs if not any(jn == j["name"] for jn, _ in tests + cells)]
    for n in infra:
        out(f"  job   {n} <- no failed test (infrastructure or build failure, see above)")
    return 1 if jobs else 0


# ---------------------------------------------------------------- which lanes leave evidence

def uploads(body):
    """[(artifact name, path text)] of the upload-artifact steps in a job's lines."""
    found = []
    for i, ln in enumerate(body):
        if "upload-artifact@" not in ln:
            continue
        name, path, j = "", [], i + 1
        indent = len(ln) - len(ln.lstrip())
        while j < len(body) and (not body[j].strip() or len(body[j]) - len(body[j].lstrip()) > indent - 2
                                 and "uses:" not in body[j]):
            t = body[j].strip()
            if t.startswith("name:") and not name:
                name = t[5:].strip().strip("'\"")
            elif t.startswith("path:"):
                path.append(t[5:].strip())
                k = j + 1
                while t.rstrip().endswith("|") and k < len(body) and (
                        not body[k].strip() or len(body[k]) - len(body[k].lstrip()) > len(body[j]) - len(body[j].lstrip())):
                    path.append(body[k].strip())
                    k += 1
            j += 1
        found.append((name, " ".join(path)))
    return found


def coverage():
    """Per workflow job that runs tests: does a failure upload a flight bundle (build/core-flight) and so a replay file?"""
    out("Heuristic, read from the upload-artifact steps of .github/workflows/*.yaml.")
    out("Jobs that run tests; flight = build/core-flight reaches an uploaded artifact, replay = the same (replay files live there).")
    out(f"{'workflow : job':46} {'flight':6} {'replay':6}  artifact")
    for wf in sorted(WORKFLOWS.glob("*.y*ml")):
        text = wf.read_text()
        jobs, cur = {}, None
        in_jobs = False
        for ln in text.splitlines():
            if ln.startswith("jobs:"):
                in_jobs = True
                continue
            m = re.match(r"^  ([\w-]+):\s*$", ln)
            if in_jobs and m:
                cur = m.group(1)
                jobs[cur] = []
            elif cur:
                jobs[cur].append(ln)
        for key, body in jobs.items():
            blob = "\n".join(body)
            runs_tests = bool(re.search(
                r"(?:jvm|js|Node|Browser|linux\w*|macos\w*|wasm\w*|ios\w*)Test\b|lincheckTest|allTests|connected\w*AndroidTest|test\.kexe|android-emulator-tests\.sh", blob))
            if not runs_tests:
                continue
            ups = uploads(body)
            flights = [n for n, p in ups if "core-flight" in p]
            # <method>.replay.recording is written into the failing test's core-flight directory, so a lane that uploads
            # build/core-flight uploads its replay files too.
            out(f"{wf.stem + ' : ' + key:46} {'yes' if flights else 'NO':6} {'yes' if flights else 'NO':6}  "
                + (", ".join(flights) if flights else ("uploads only " + ", ".join(n for n, _ in ups) if ups else "uploads nothing")))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
