#!/usr/bin/env python3
"""Runs the same test tasks (or test binaries) over and over, under changing conditions, until a time budget is spent, and counts.

    timing-loop.py --leg NAME --minutes N --out DIR [--conditions plain,busy,two-cores] [--log FILE] [--limit-minutes N] [--quiet-minutes N]
                   -- <what to run>

What to run is one of:
    gradle <task> [<task>...] [-- <argument>...]     each task gets --rerun; results are read from build/test-results
    kexe <seconds per binary> <binary>...            Kotlin/Native test binaries, one after the other (a host with no Kotlin/Native compiler)

Our bugs are timing bugs: one showed in one of two runs of a commit and in none of 2,200 repeats of the single test, so what is
repeated here is the whole suite, and the machine under it changes from one iteration to the next:
    plain      the runner as it is
    busy       one busy process per core beside the tests: every thread waits for its turn
    two-cores  the tests' processes on two cores at a lower priority (Linux only)

A red iteration is counted, its evidence is moved to <out>/evidence/iter-<n>-<condition>/, and the loop goes on: nothing is run again
to see whether it goes away. <out>/result.json says for every iteration what ended it and which tests failed (nightly-report.py puts
the legs together). An iteration that fails and names no test counts as `(no test named)`: a crash, a hang, a build error. One that
passes and ran no test counts as `(no test ran)`, because that is no pass.

An iteration starts only when the longest one so far still fits into the budget, and is ended after --limit-minutes, or
after --quiet-minutes without a line of output (a hang), with the stacks of its processes taken first. Exit: 0 when every iteration passed, 1 when one did not, 2 on a usage error.
"""
import argparse
import glob
import json
import os
import re
import shutil
import signal
import subprocess
import sys
import threading
import time
import xml.etree.ElementTree as ET

HERE = os.path.dirname(os.path.abspath(__file__))
CONDITIONS = ("plain", "busy", "two-cores")
RESULTS = "build/test-results"
# What an iteration leaves beside its results, below a module's build directory: taken with a red one, removed after a green one, so
# that the next iteration's evidence is its own.
LEFT_BEHIND = ("core-flight", "jvm-logs")
GTEST_RUN = re.compile(r"^\[ RUN      \] (\S+)", re.M)
GTEST_FAILED = re.compile(r"^\[  FAILED  \] (\S+?)(?: \(\d+ ms\))?$", re.M)
WINDOWS = os.name == "nt"


def module_dirs(name):
    """Every <module>/build/<name> of the checkout, the root module's included."""
    return [d for pattern in (f"build/{name}", f"*/build/{name}", f"*/*/build/{name}") for d in glob.glob(pattern) if os.path.isdir(d)]


def junit(tasks):
    """`(tests run, failed test ids)` of the tasks' result files."""
    ran, failed = 0, []
    names = {t.rpartition(":")[2] for t in tasks}
    for root in module_dirs("test-results"):
        for name in names:
            for path in glob.glob(os.path.join(root, name, "TEST-*.xml")):
                try:
                    cases = list(ET.parse(path).getroot().iter("testcase"))
                except ET.ParseError:
                    failed.append(f"(unreadable result) {os.path.basename(path)}")
                    continue
                for case in cases:
                    if case.find("skipped") is not None:
                        continue
                    ran += 1
                    if case.find("failure") is not None or case.find("error") is not None:
                        failed.append(f"{case.get('classname')}.{case.get('name')}")
    return ran, sorted(set(failed))


def descendants(pid):
    """The processes below [pid], by their parent links (POSIX)."""
    listing = subprocess.run(["ps", "-Ao", "pid=,ppid=,args="], capture_output=True, text=True).stdout
    children, args = {}, {}
    for line in listing.splitlines():
        p, parent, *rest = line.split(None, 2)
        children.setdefault(int(parent), []).append(int(p))
        args[int(p)] = rest[0] if rest else ""
    found, todo = [], [pid]
    while todo:
        for child in children.get(todo.pop(), []):
            found.append((child, args[child]))
            todo.append(child)
    return found


def stacks(pid, out):
    """The stacks of what is stuck below [pid]: test JVMs by the lanes' own hang script, native test binaries by the soak's.

    That script also ENDS the workers it reads, and by itself it takes every Gradle worker of the machine. On a machine other builds
    share it is therefore given the workers below [pid] by number, or is not called; only a CI runner, which is this job's alone, may
    be searched as a whole (Windows has no parent links to follow).
    """
    os.makedirs(out, exist_ok=True)
    below = [] if WINDOWS else descendants(pid)
    env = {k: v for k, v in os.environ.items() if not k.startswith("EVIDENCE_")}
    mine = [str(p) for p, args in below if "GradleWorkerMain" in args]
    if mine:
        env["EVIDENCE_PATTERN"] = f"^({'|'.join(mine)}) "
    if mine or os.environ.get("GITHUB_ACTIONS") == "true":
        subprocess.run(["bash", f"{HERE}/test-hang-evidence.sh", "0", out], env=env, check=False)
    if not WINDOWS:
        for child, args in below:
            binary = args.split(" ")[0]
            if binary.endswith(".kexe"):
                subprocess.run(["bash", f"{HERE}/soak-evidence.sh", "hang", str(child), binary, out], check=False)


def end(process):
    """Ends the process and everything below it, and nothing else."""
    if WINDOWS:
        subprocess.run(["taskkill", "/PID", str(process.pid), "/T", "/F"], capture_output=True, check=False)
        return
    for pid in [p for p, _ in descendants(process.pid)] + [process.pid]:
        try:
            os.kill(pid, signal.SIGKILL)
        except ProcessLookupError:
            pass


class Busy:
    """One process per core (BUSY_PROCESSES, for the tests of this script) that only computes, ended by its own handle when the iteration is over."""

    def __enter__(self):
        spin = "import os,sys\nparent=os.getppid()\nwhile os.getppid()==parent:\n    for _ in range(1000000): pass"
        self.all = [subprocess.Popen([sys.executable, "-I", "-c", spin]) for _ in range(int(os.environ.get("BUSY_PROCESSES") or os.cpu_count() or 2))]

    def __exit__(self, *_):
        for p in self.all:
            p.kill()
        for p in self.all:
            p.wait()


class Plain:
    def __enter__(self):
        pass

    def __exit__(self, *_):
        pass


def run(command, log, limits, evidence):
    """Runs [command], its output to the console and appended to [log]; `(exit status, output, whether it was ended by us)`."""
    limit, quiet = limits
    process = subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    over, hung = threading.Event(), threading.Event()
    began = time.monotonic()
    spoke = [began]

    def watch():
        while not over.wait(1):
            now = time.monotonic()
            if now - began < limit and now - spoke[0] < quiet:
                continue
            why = f"still running after {limit:.0f} s" if now - began >= limit else f"no output for {quiet:.0f} s"
            hung.set()
            print(f"::error title=Iteration ended by the loop::{why}; stacks first, then its processes are ended", flush=True)
            stacks(process.pid, evidence)
            end(process)
            return

    watcher = threading.Thread(target=watch, daemon=True)
    watcher.start()
    kept = []
    try:
        with open(log, "ab") as f:
            for line in process.stdout:
                f.write(line)
                f.flush()
                sys.stdout.buffer.write(line)
                sys.stdout.buffer.flush()
                kept.append(line)
                spoke[0] = time.monotonic()
        code = process.wait()
    finally:
        over.set()
        watcher.join()
    return code, b"".join(kept).decode(errors="replace"), hung.is_set()


def wrapped(command, condition):
    return ["taskset", "-c", "0,1", "nice", "-n", "10", *command] if condition == "two-cores" else command


def gradle(tasks, arguments, condition, log, limits, evidence):
    for d in module_dirs("test-results"):
        shutil.rmtree(d, ignore_errors=True)
    # --rerun belongs to the task it follows, so it stands behind each. --no-daemon: a daemon of an earlier iteration would keep every
    # core, and what a new process tree is given (cores, priority) is inherited by the test JVMs.
    each = [a for t in tasks for a in (t, "--rerun")]
    wrapper = "gradlew.bat" if WINDOWS else "./gradlew"
    command = [os.path.abspath(wrapper) if WINDOWS else wrapper, *each, *arguments, "--continue", "--no-daemon", "--no-scan", "--no-configuration-cache", "--console=plain"]
    code, _, hung = run(wrapped(command, condition), log, limits, evidence)
    ran, failed = junit(tasks)
    return code, ran, failed, hung


def kexe(seconds, binaries, condition, log, limits, evidence):
    ran, failed, worst, hung = 0, [], 0, False
    ends = time.monotonic() + limits[0]
    for binary in binaries:
        module = binary.split("/build/")[0]
        command = [os.environ.get("NATIVE_CRASH", f"{HERE}/linux-native-crash.sh"), "run", os.environ.get("NATIVE_CRASH_DIR", evidence), str(seconds), binary]
        code, output, stopped = run(wrapped(command, condition), log, (max(1, ends - time.monotonic()), limits[1]), evidence)
        started = GTEST_RUN.findall(output)
        named = sorted(set(GTEST_FAILED.findall(output)) & set(started))
        ran += len(started)
        failed += [f"{module}: {t}" for t in named]
        if code != 0 and not named:
            failed.append(f"{module}: (no test named) exit {code}")
        elif not started:
            failed.append(f"{module}: (no test ran)")
        worst, hung = max(worst, abs(code)), hung or stopped
    return worst, ran, failed, hung


def main():
    if "--" not in sys.argv:
        sys.exit(__doc__)
    cut = sys.argv.index("--")
    p = argparse.ArgumentParser()
    p.add_argument("--leg", required=True)
    p.add_argument("--minutes", type=float, required=True)
    p.add_argument("--out", required=True)
    p.add_argument("--conditions", default="plain")
    p.add_argument("--log")
    p.add_argument("--limit-minutes", type=float, default=60)
    p.add_argument("--quiet-minutes", type=float, default=15)
    a = p.parse_args(sys.argv[1:cut])
    conditions = a.conditions.split(",")
    if [c for c in conditions if c not in CONDITIONS]:
        p.error(f"conditions are {', '.join(CONDITIONS)}; got '{a.conditions}'")
    if "two-cores" in conditions and not sys.platform.startswith("linux"):
        p.error("two-cores needs taskset, which only Linux has")
    kind, *what = sys.argv[cut + 1:] or [""]
    if kind == "gradle":
        split = what.index("--") if "--" in what else len(what)
        tasks, arguments = what[:split], what[split + 1:]
        if not tasks:
            p.error("no task to run")

        def once(*around):
            return gradle(tasks, arguments, *around)
    elif kind == "kexe" and len(what) > 1:

        def once(*around):
            return kexe(int(what[0]), what[1:], *around)
    else:
        p.error("what to run is `gradle <task>...` or `kexe <seconds> <binary>...`")

    out = os.path.abspath(a.out)
    os.makedirs(out, exist_ok=True)
    log = os.path.abspath(a.log) if a.log else os.path.join(out, "loop.log")
    commit = subprocess.run(["git", "rev-parse", "HEAD"], capture_output=True, text=True).stdout.strip()
    iterations, began, longest = [], time.monotonic(), 0.0
    while not iterations or time.monotonic() - began + longest <= a.minutes * 60:
        n, condition = len(iterations) + 1, conditions[len(iterations) % len(conditions)]
        evidence = os.path.join(out, "evidence", f"iter-{n}-{condition}")
        print(f"::group::iteration {n} ({condition})", flush=True)
        started = time.monotonic()
        with Busy() if condition == "busy" else Plain():
            code, ran, failed, hung = once(condition, log, (a.limit_minutes * 60, a.quiet_minutes * 60), evidence)
        seconds = time.monotonic() - started
        longest = max(longest, seconds)
        if code != 0 and not failed:
            failed = ["(no test named)" + (" ended by the loop: hung or too slow" if hung else f" exit {code}")]
        elif ran == 0 and not failed:
            failed = ["(no test ran)"]
        print("::endgroup::", flush=True)
        if failed:
            os.makedirs(evidence, exist_ok=True)
            # Recordings and heaps are large: the first three red iterations keep everything, later ones what names the failure.
            whole = sum(1 for i in iterations if i["failed"]) < 3
            for name in (*LEFT_BEHIND, "test-results") if whole else ("core-flight", "test-results"):
                for d in module_dirs(name):
                    shutil.copytree(d, os.path.join(evidence, d), dirs_exist_ok=True, symlinks=True)
            for crash in glob.glob("hs_err_pid*.log") + glob.glob("*/hs_err_pid*.log"):
                shutil.move(crash, os.path.join(evidence, crash.replace(os.sep, "_")))
            print(f"::warning title={a.leg}, iteration {n} ({condition}) is red::{', '.join(failed[:5])}" + (f" and {len(failed) - 5} more" if len(failed) > 5 else ""), flush=True)
        for name in LEFT_BEHIND:
            for d in module_dirs(name):
                shutil.rmtree(d, ignore_errors=True)
        iterations.append({"n": n, "condition": condition, "seconds": round(seconds), "tests": ran, "failed": failed})
        # Written after every iteration, so a job that is ended from outside still leaves what it had counted.
        with open(os.path.join(out, "result.json"), "w") as f:
            json.dump({"leg": a.leg, "commit": commit, "iterations": iterations}, f, indent=1)
        print(f"iteration {n} ({condition}): {'red' if failed else 'green'}, {ran} tests, {seconds:.0f} s", flush=True)
    red = sum(1 for i in iterations if i["failed"])
    print(f"{a.leg}: {red} of {len(iterations)} iterations red")
    return 1 if red else 0


if __name__ == "__main__":
    sys.exit(main())
