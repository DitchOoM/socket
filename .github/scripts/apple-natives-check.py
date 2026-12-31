#!/usr/bin/env python3
"""Which quiche natives each Kotlin/Native shard of build-apple.yaml reads, against what the shard declares.

A shard that waits for the `natives` job pays 7 to 14 minutes before its first compile; one that reads nothing from it must not wait,
and one that does must wait for exactly the libraries it reads, after the compile that needs none. This pins both to the task graph:

  --plan              one line per shard, `<slug> <TAB> <gradle tasks>`: what scripts/apple-natives-graphs.sh asks Gradle about.
  --graphs <dir>      read <dir>/<slug>.txt (the `needs` lines scripts/ci-before-natives.init.gradle writes: every scheduled task that
                      reads a prebuilt library, directly or through a dependency) and check each shard's matrix entry:
                        natives: none   the graph has no such task
                        natives: later  `libs` is exactly the set of quiche static libraries the graph builds, and a compile that
                                        needs none runs first (beforeNatives, else linkFirst)
Exit 0 when every shard agrees, 1 with one line per disagreement.
"""
import argparse
import os
import re
import sys

LIB_OF = {
    "buildQuicheStaticIosArm64": "ios-arm64",
    "buildQuicheStaticIosSimulatorArm64": "ios-simulator-arm64",
    "buildQuicheSharedMacosArm64": "macos-arm64",
}


# Jobs outside the kn-tests matrix that read the macOS library only: the tasks their graph is taken from, and the slug of the graph file.
JOBS = {
    "link": ("job-link", "linkDebugTestMacosArm64 :quic-quiche:verifyGeneratedTestCerts"),
    "measure-macos-arm64": (
        "job-measure",
        ":quic-quiche:macosArm64MeasureTest :quic-quiche:macosArm64AllocationGateTest",
    ),
    "gates-macos-arm64": ("job-gates", ":tcp:macosArm64AllocationGateTest :http3:macosArm64AllocationGateTest"),
}


def job_libs(workflow, job):
    text = open(workflow).read()
    m = re.search(r"\n  " + re.escape(job) + r":\n(.*?)(?=\n  [a-z][a-z0-9-]*:\n)", text, re.S)
    if not m:
        sys.exit("no job %s in %s" % (job, workflow))
    l = re.search(r'\n\s+libs: "([^"]*)"', m.group(1))
    return {x for x in (l.group(1) if l else "").split(",") if x}


def job_order(workflow, job, tasks, needs):
    """What of [tasks] stands on the wrong side of the job's wait: a task that reads no prebuilt library after it, or one that does before it
    outside the pre-compile (whose init script switches it off). Only for a job that names its tasks one by one."""
    text = open(workflow).read()
    m = re.search(r"\n  " + re.escape(job) + r":\n(.*?)(?=\n  [a-z][a-z0-9-]*:\n)", text, re.S)
    body = "\n".join(l for l in m.group(1).split("\n") if not l.lstrip().startswith("#"))
    if "uses: ./.github/actions/apple-quiche-natives\n" not in body:
        return ["waits for the natives before its first Gradle call (natives: later, then ./.github/actions/apple-quiche-natives)"]
    before, after = body.split("uses: ./.github/actions/apple-quiche-natives\n", 1)
    named = lambda t, where: re.search(re.escape(t) + r"(?![A-Za-z0-9])", where)
    bad = []
    for t in tasks.split():
        if t in needs:
            if any(named(t, s) and "ci-before-natives.init.gradle" not in s for s in before.split("\n      - ")):
                bad.append(t + " reads a prebuilt library and runs before the wait")
        elif named(t, after) or not named(t, before):
            bad.append(t + " reads no prebuilt library and does not run before the wait")
    if "--init-script scripts/ci-before-natives.init.gradle" not in before:
        bad.append("nothing is compiled while the natives build")
    return bad


def shards(workflow):
    text = open(workflow).read()
    m = re.search(r"\n  kn-tests:\n(.*?)\n    steps:\n", text, re.S)
    if not m:
        sys.exit("no kn-tests job in " + workflow)
    body = m.group(1)
    i = body.index("        shard:\n")
    out = []
    cur = None
    for line in body[i:].split("\n")[1:]:
        s = re.match(r'^          - name: "(.*)"\s*$', line)
        if s:
            cur = {"name": s.group(1)}
            out.append(cur)
            continue
        kv = re.match(r'^            ([A-Za-z]+): "(.*)"\s*$', line)
        if kv and cur is not None:
            cur[kv.group(1)] = kv.group(2)
    for sh in out:
        sh["slug"] = re.sub(r"[^a-z0-9]+", "-", sh["name"].lower()).strip("-")
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--workflow", default=os.path.join(os.path.dirname(__file__), "..", "workflows", "build-apple.yaml"))
    ap.add_argument("--plan", action="store_true")
    ap.add_argument("--graphs")
    a = ap.parse_args()
    sh = shards(a.workflow)
    if a.plan:
        for s in sh:
            print(s["slug"] + "\t" + (s.get("linkFirst") or s["tasks"]))
        for slug, tasks in JOBS.values():
            print(slug + "\t" + tasks)
        return 0
    if not a.graphs:
        ap.error("--plan or --graphs")
    bad = []
    for s in sh:
        slug, nat = s["slug"], s.get("natives", "")
        path = os.path.join(a.graphs, slug + ".txt")
        if not os.path.exists(path):
            bad.append(f"{slug}: no graph file {path}")
            continue
        needs = [l.split(" ", 1)[1].strip() for l in open(path) if l.startswith("needs ")]
        roots = {}
        unknown = []
        for t in needs:
            mm = re.match(r"^:quic-quiche:(buildQuicheStatic\w+|buildQuicheShared\w+)$", t)
            if mm:
                if mm.group(1) in LIB_OF:
                    roots[mm.group(1)] = LIB_OF[mm.group(1)]
                else:
                    unknown.append(t)
            elif re.match(r"^:(quic-quiche:(buildJvmJni|buildPublished)|udp-natives:build|tcp-natives:build)", t):
                unknown.append(t)
        libs = set(roots.values())
        if nat not in ("none", "later"):
            bad.append(f"{slug}: natives must be 'none' or 'later', got '{nat}'")
        elif nat == "none":
            if needs:
                bad.append(f"{slug}: declares natives: none but {len(needs)} scheduled task(s) read a prebuilt library, e.g. {needs[0]}")
        else:
            declared = {x for x in s.get("libs", "").split(",") if x}
            if declared != libs:
                bad.append(f"{slug}: libs is {sorted(declared)} but the graph builds {sorted(libs)}")
            if unknown:
                bad.append(f"{slug}: reads natives this check does not name: {unknown[0]}")
            if not (s.get("beforeNatives") or s.get("linkFirst")):
                bad.append(f"{slug}: natives: later but nothing to compile before the wait (beforeNatives or linkFirst)")
    for job, (slug, tasks) in JOBS.items():
        path = os.path.join(a.graphs, slug + ".txt")
        if not os.path.exists(path):
            bad.append(f"{job}: no graph file {path}")
            continue
        got = {LIB_OF[m.group(1)] for l in open(path) if l.startswith("needs ")
               for m in [re.match(r"^needs :quic-quiche:(buildQuicheStatic\w+|buildQuicheShared\w+)$", l.strip())] if m and m.group(1) in LIB_OF}
        want = job_libs(a.workflow, job)
        if got != want:
            bad.append(f"{job}: libs is {sorted(want)} but the graph builds {sorted(got)}")
        needs = {l.split(" ", 1)[1].strip() for l in open(path) if l.startswith("needs ")}
        # The link job names one task for every module: its order is the pre-compile's alone.
        named = [t for t in tasks.split() if t.startswith(":") and t != ":quic-quiche:verifyGeneratedTestCerts"]
        bad += [f"{job}: {b}" for b in job_order(a.workflow, job, " ".join(named), needs)]
    for b in bad:
        print("FAIL " + b)
    if not bad:
        print("ok: %d shards and %d jobs agree with the task graph" % (len(sh), len(JOBS)))
    return 1 if bad else 0


sys.exit(main())
