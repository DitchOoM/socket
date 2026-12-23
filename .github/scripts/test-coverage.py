#!/usr/bin/env python3
"""Every test task the build declares is run by some workflow job or named, with a reason, as run elsewhere.

    test-coverage.py --tasks jvmTest,jvmAllocationTest,... --listing FILE [--listing FILE ...] --workflows DIR --elsewhere FILE [--report] [--alias LISTED=NAME]

--listing is what a host of that kind declares, in either format:
  * `task <project path> <task name>` (scripts/gate-graph.init.gradle, run with `help`), the Mac and the Linux listing alike;
  * `:module:task SKIPPED` lines from `./gradlew <task> -m` (what the Linux job prints; a Mac does not declare Linux targets).
--tasks names the test task names this run answers for (one job per host kind answers for its own).
--every-name (with a `task` listing) also fails on a test task NAME the listing declares that this run does not answer for (--tasks) and that no `*:name`
line of --elsewhere accounts for: a new kind of test task would otherwise be checked by nobody (`test` and `testC1` were, until 2026-12-23).
--elsewhere has one `:module:task  # reason` per line; a reason is required, and one that says RED names its `owner:`. `*:task` covers every module for that task.

A task counts as RUN when a workflow names it: qualified (`:tcp:jvmTest`, root `:jvmTest`) or bare (`jvmTest` = every module that
declares it), less any `-x :module:task`. Comment lines and `name:` lines do not count. Fails on a declared task that is neither run
nor listed, on a stale listed entry (for a task name this run answers for), on an entry that is also run, and on an empty listing.
--report prints the unrun ones and exits 0.
"""
import argparse
import glob
import os
import re
import sys


def declared(paths, names, alias=None):
    alias = alias or {}
    out = set()
    for path in paths:
        for line in open(path, errors="replace"):
            m = re.match(r"^task (\S+) (\S+)\s*$", line)
            if m:
                mod, name = m.groups()
                name = alias.get(name, name)
                if name in names:
                    out.add((":" + name) if mod == ":" else mod + ":" + name)
                continue
            m = re.match(r"^(:(?:[A-Za-z0-9_-]+:)*)([A-Za-z0-9_]+)(?=\s|$)", line)
            if m and alias.get(m.group(2), m.group(2)) in names:
                out.add(m.group(1) + alias.get(m.group(2), m.group(2)))
    return out


NOT_TESTS = {"ktlintCheck", "checkKotlinAbi"}  # the listing also names these two (scripts/gate-graph.init.gradle); they are not test tasks


def listed_names(paths):
    """The task names of the `task <project> <name>` lines of the listings, less the two that are not test tasks."""
    out = set()
    for path in paths:
        for line in open(path, errors="replace"):
            m = re.match(r"^task (\S+) (\S+)\s*$", line)
            if m and m.group(2) not in NOT_TESTS:
                out.add(m.group(2))
    return out


def split(task):
    mod, _, name = task.rpartition(":")
    return mod, name


# Lifecycle tasks that run others: naming one runs all of them in each module that has it.
ALIASES = {"jsTest": ("jsNodeTest", "jsBrowserTest"), "wasmJsTest": ("wasmJsNodeTest", "wasmJsBrowserTest"), "allTests": None, "check": None}


# A task that Gradle runs because another one ran: `finalizedBy` / `dependsOn` in the build. Naming the left side in a command without
# `-x` on the right side runs the right side too. Keep in step with the build (the file and line are the source).
IMPLIES = {
    # build.gradle.kts: tasks.named<Test>("jvmTest") { finalizedBy("coreAllocationTest", "jvmAllocationC1Test", "timingSensitiveTest", "jvmSimTest", "jvmDiagTest") }
    ":quic-quiche:jvmTest": (":quic-quiche:coreAllocationTest", ":quic-quiche:jvmAllocationC1Test", ":quic-quiche:timingSensitiveTest",
                             ":quic-quiche:jvmSimTest", ":quic-quiche:jvmDiagTest"),
}


# Plain words that a command line holds for other reasons (`cargo test`, `go test`, "test" in a path): only the qualified form
# (`:module:test`, root `:test`) counts as a run of these. `-x :module:test` is qualified too.
QUALIFIED_ONLY = {"test"}


def logical_lines(path):
    """YAML lines with a trailing backslash joined to the next: one shell command per element."""
    acc = ""
    for line in open(path, errors="replace"):
        s = line.strip()
        if s.startswith("#") or re.match(r"^-?\s*name:", s):
            if not acc:
                continue
            continue
        s = re.sub(r"\s#\s.*$", "", s)
        if s.endswith("\\"):
            acc += s[:-1] + " "
            continue
        yield acc + s
        acc = ""
    if acc:
        yield acc


def run_set(workflow_dir, names, known):
    implied = {k: v for k, v in IMPLIES.items() if split(k)[1] != "" and any(split(x)[1] in names for x in v)}
    names = set(names) | {split(k)[1] for k in implied}
    words = sorted(set(names) | set(ALIASES), key=len, reverse=True)
    pat = re.compile(r"(?<![\w:./=${%-])((?::[\w-]+)*:)?(" + "|".join(map(re.escape, words)) + r")(?![\w-])")
    run = set()
    files = glob.glob(os.path.join(workflow_dir, "*.yaml")) + glob.glob(os.path.join(workflow_dir, "*.yml"))
    for f in files:
        for line in logical_lines(f):
            if re.search(r"\s(-m|--dry-run)(\s|$)", line):
                continue  # a listing, not a run
            if "test-coverage.py" in line or re.search(r"\s-p\s+\.ci/", line):
                continue  # this check's own call, and the consumer projects (a different build)
            # What a step prints runs nothing: `echo "::error::a jvmTest task logged ..."` made every module's jvmTest look covered.
            line = re.sub(r"\becho\s+(\"(?:[^\"\\]|\\.)*\"|'[^']*')", "echo", line)
            hit, excluded = set(), set()
            for m in pat.finditer(line):
                prefix, name = m.group(1), m.group(2)
                is_x = re.search(r"(-x|--exclude-task)\s+$", line[: m.start()]) is not None
                targets = {name} if name in names else set()
                if name in ALIASES and (ALIASES[name] is not None or re.search(r"gradle|gw\b", line)):
                    targets |= set(names) if ALIASES[name] is None else {n for n in ALIASES[name] if n in names}
                for n in targets:
                    if prefix is None and n in QUALIFIED_ONLY:
                        continue
                    if prefix is None:
                        t = {k for k in known if split(k)[1] == n}
                    elif prefix == ":":
                        t = {":" + n}
                    else:
                        t = {prefix + n}
                    (excluded if is_x else hit).update(t)
            hit -= excluded
            for k, v in implied.items():
                if k in hit:
                    hit |= {x for x in v if x not in excluded}
            run |= hit
    return run


def elsewhere(path, known):
    out, bad, explicit = {}, [], set()
    for line in open(path):
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        task, _, why = line.partition("#")
        task, why = task.strip(), why.strip()
        if task.startswith("*:"):
            for k in known:
                if split(k)[1] == task[2:]:
                    out.setdefault(k, why)
            out.setdefault(task, why)
        else:
            out[task] = why
            explicit.add(task)
        if not why:
            bad.append(task)
    return out, bad, explicit


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--tasks", required=True)
    ap.add_argument("--listing", action="append", required=True)
    ap.add_argument("--workflows", required=True)
    ap.add_argument("--elsewhere", required=True)
    ap.add_argument("--report", action="store_true")
    ap.add_argument("--every-name", action="store_true", help="also fail on a declared test task name nobody answers for (see above)")
    ap.add_argument("--alias", action="append", default=[],
                    help="LISTED=NAME: a listing line for task LISTED declares task NAME (a host that cannot declare NAME lists "
                         "what links it: linkDebugTestLinuxArm64=linuxArm64Test on an x64 host)")
    a = ap.parse_args()
    names = set(a.tasks.split(","))
    kn = declared(a.listing, names, dict(x.split("=", 1) for x in a.alias))
    ran = run_set(a.workflows, names, kn)
    els, noreason, explicit = elsewhere(a.elsewhere, kn)
    wild = {t for t in els if t.startswith("*:")}
    problems = []
    if not kn:
        problems.append("the listing declares none of %s: it was not produced on a host of that kind" % a.tasks)
    if a.every_name:
        accounted = names | {t[2:] for t in wild}
        for n in sorted(listed_names(a.listing) - accounted):
            problems.append("the build declares test tasks named %s, which no check answers for: add the name to --tasks, or `*:%s  # why` to the elsewhere list" % (n, n))
    unrun = sorted(t for t in kn if t not in ran and t not in els)
    if a.report:
        for t in unrun:
            print(t)
        print("test-coverage: %d declared, %d run by a workflow, %d listed elsewhere, %d unrun" % (len(kn), len(kn & ran), len(kn & set(els)), len(unrun)))
        return 0
    for t in unrun:
        problems.append("%s exists but no workflow runs it and it is not listed as run elsewhere" % t)
    for t in sorted(set(els) - kn - wild):
        if split(t)[1] in names:
            problems.append("%s is listed as run elsewhere but the build no longer declares it" % t)
    for t in sorted(explicit & ran):
        problems.append("%s is both run by a workflow and listed as run elsewhere" % t)
    for t, w in sorted(els.items()):
        if t in explicit and w.startswith("UNRUN") and not re.search(r"\b20\d\d-\d\d-\d\d\b", w):
            problems.append("%s is UNRUN without a date: say when it was found" % t)
    for t, w in sorted(els.items()):
        if t in explicit and w.startswith("RED") and not re.search(r"\bowner: *\S", w):
            problems.append("%s is RED and nobody has it: write `owner: <branch or agent>` in its reason" % t)
    for t in sorted(noreason):
        problems.append("%s is listed without a reason" % t)
    for p in problems:
        print("test-coverage: " + p)
    mine = {t: w for t, w in els.items() if t in kn}
    print("test-coverage: %d declared, %d run by a workflow, %d listed elsewhere (%d UNRUN, %d RED), %d problems"
          % (len(kn), len(kn & ran), len(mine), sum(w.startswith("UNRUN") for w in mine.values()), sum(w.startswith("RED") for w in mine.values()), len(problems)))
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())
