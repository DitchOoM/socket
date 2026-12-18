#!/usr/bin/env python3
"""Which CI lanes a change can affect, derived from the Gradle project graph.

    affected-modules.py --root . --files a/b.kt c/d.kts [--full-ref integrate/x]   (a list of changed paths)
    affected-modules.py --root . --diff BASE HEAD [--ref BRANCH]                    (git diff BASE HEAD: what HEAD changed against BASE)

Prints key=value lines (the workflow appends them to $GITHUB_OUTPUT):
    full=true|false            run the whole matrix
    reason=...                 why (full) or the changed modules (affected)
    modules=:a,:b              the affected projects: changed ones plus everything that depends on them, transitively
    checks_shards=["core",...] the legs of build-linux.yaml's checks-tests job to run
    quic_lanes=true|false      the lanes that exercise :quic-quiche (JVM legs, Lincheck, fuzz, malloc check, interop)

The set is never a hand list. Projects come from settings.gradle.kts (include() and projectDir), dependencies from Gradle
itself (.github/ci/project-graph.init.gradle.kts: every project dependency of every configuration) plus the source
directories a build file takes from another project ("../quic-quiche/src/..."). Anything the graph cannot
place (build logic, Gradle files, workflows, scripts, shared test sources, the root module) runs the full matrix.
"""
import argparse, json, os, re, subprocess, sys

FULL_BRANCH = re.compile(r"^(integrate/.*|main|master|release.*|v?\d+\.\d+.*)$")
# Paths that cannot change a build result: documentation only.
INERT = re.compile(r"\.md$")
QUIC_ROOTS = (":quic-quiche", ":http3", ":webtransport")


def parse_settings(root):
    text = open(os.path.join(root, "settings.gradle.kts")).read()
    projects = {}  # path -> dir
    hosts = {}
    for m in re.finditer(r"for \(host in listOf\(([^)]*)\)\) \{\s*include\(\"([^\"]+)\$host\"\)", text):
        hosts[m.group(2)] = re.findall(r'"([^"]+)"', m.group(1))
    for m in re.finditer(r'^include\("([^"]+)"\)', text, re.M):
        projects[m.group(1)] = m.group(1).strip(":").replace(":", "/")
    for prefix, hs in hosts.items():
        for h in hs:
            path = prefix + h
            projects[path] = path.strip(":").replace(":", "/")
    for m in re.finditer(r'project\("([^"]+)"\)\.projectDir = file\("([^"]+)"\)', text):
        projects[m.group(1)] = m.group(2)
    projects[":"] = "."
    return projects


def build_file(root, d):
    for n in ("build.gradle.kts", "build.gradle"):
        p = os.path.join(root, d, n)
        if os.path.exists(p):
            return p
    return None


def gradle_edges(root):
    """(from, to, kind) for every project dependency Gradle declares; kind is api, main or test."""
    out = subprocess.check_output(
        [os.path.join(root, "gradlew"), "-q", "--init-script", os.path.join(root, ".github/ci/project-graph.init.gradle.kts"),
         "help", "--no-configuration-cache"] + ([] if os.environ.get("ORG_GRADLE_PROJECT_version") else ["-Pversion=0.0.0-plan"]), cwd=root, text=True, stderr=subprocess.DEVNULL)
    return parse_edges(out)


def parse_edges(text):
    edges = set()
    for line in text.splitlines():
        m = re.match(r"EDGE (\S+) (\S+) (api|main|test)$", line.strip())
        if m:
            edges.add(m.groups())
    return edges


def source_edges(root, projects):
    """Edges Gradle cannot see: a build file that compiles another project's source directory ("../quic-quiche/src/...")."""
    edges = set()
    dirs = {d: p for p, d in projects.items() if p != ":"}
    for p, d in projects.items():
        bf = build_file(root, d)
        if not bf or p == ":":
            continue
        for lit in re.findall(r'"([^"\n]*)"', open(bf).read()):
            m = re.match(r"(?:\.\./)+(.+)", lit)
            if not m:
                continue
            rel = m.group(1)
            for dd, q in dirs.items():
                if q != p and (rel == dd or rel.startswith(dd + "/")):
                    edges.add((p, q, "main"))
            if rel.startswith("src/"):
                edges.add((p, ":", "main"))
    return edges


def closure(edges, changed):
    """(main, test): the projects whose production code / whose tests a change to `changed` can affect.

    A dependent's tests are affected by any dependency. Its production code is too, unless every path is a test dependency,
    and only then does the change go on to ITS dependents. The root project is an umbrella that depends on every module
    (and many modules on it): a change reaches the root's dependents only through the modules the root exposes as api, and
    the root's own tests (the core leg) run for every change. Whatever crosses the umbrella at run time is for the full
    matrix that integrate/* and main always run.
    """
    main, test = set(changed), set(changed)
    root_api = {t for f, t, k in edges if f == ":" and k == "api"}
    grew = True
    while grew:
        grew = False
        for f, t, k in edges:
            if f == t:
                continue
            hit = t in main
            if t == ":":
                hit = False  # changes of the root itself run the full matrix before this point
            if f != ":" and t == ":" and k != "test" and root_api & main:
                hit = True  # a module on the root sees the modules the root exposes
            if hit and f not in test:
                test.add(f); grew = True
            if hit and k != "test" and f not in main and f != ":":
                main.add(f); grew = True
    if main or test:
        test.add(":")  # the umbrella's own tests: every change
    return main, test


def owner(path, projects):
    """The project whose directory is the longest prefix of `path`, or None when no project owns it."""
    best = None
    for p, d in projects.items():
        if p == ":":
            continue
        if path == d or path.startswith(d + "/"):
            if best is None or len(projects[best]) < len(d):
                best = p
    return best


def shard_modules(root):
    script = os.path.join(root, ".github/scripts/linux-checks-shards.sh")
    return {s: set(subprocess.check_output([script, "modules", s], text=True).split())
            for s in subprocess.check_output([script, "shards"], text=True).split()}


def plan(root, files, ref=None, edges=None):
    projects = parse_settings(root)
    if ref and FULL_BRANCH.match(ref):
        return dict(full=True, reason=f"branch {ref} always runs the full matrix", modules=set(projects))
    changed, why = set(), []
    for f in files:
        if INERT.search(f):
            continue
        o = owner(f, projects)
        if f.startswith("src/") or o is None:
            return dict(full=True, reason=f"{f} is outside every module the graph can place (build logic, root module or shared)", modules=set(projects))
        changed.add(o)
    if edges is None:
        edges = gradle_edges(root)
    edges = set(edges) | source_edges(root, projects)
    main, test = closure(edges, changed)
    affected = main | test
    return dict(full=False, reason="changed: " + (",".join(sorted(changed)) or "(none)"), modules=affected)


def lanes(root, result):
    shards = shard_modules(root)
    if result["full"]:
        return list(shards), True
    mods = result["modules"]
    legs = [s for s, ms in shards.items() if ms & mods] or ["core"]  # never an empty matrix
    quic = bool(mods & set(QUIC_ROOTS)) or any(m.startswith(":quic-quiche-") or m.startswith(":udp-natives") for m in mods)
    return legs, quic


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--root", default=".")
    ap.add_argument("--files", nargs="*")
    ap.add_argument("--diff", nargs=2)
    ap.add_argument("--ref")
    ap.add_argument("--edges-file", help="read EDGE lines from this file instead of running Gradle")
    a = ap.parse_args()
    files = a.files or []
    if a.diff:
        files = subprocess.check_output(["git", "-C", a.root, "diff", "--name-only", a.diff[0], a.diff[1]], text=True).split("\n")
        files = [f for f in files if f]
    edges = parse_edges(open(a.edges_file).read()) if a.edges_file else None
    r = plan(a.root, files, a.ref, edges)
    legs, quic = lanes(a.root, r)
    print(f"full={'true' if r['full'] else 'false'}")
    print(f"reason={r['reason']}")
    print("modules=" + ",".join(sorted(r["modules"])))
    print("checks_shards=" + json.dumps(legs, separators=(",", ":")))
    print(f"quic_lanes={'true' if quic else 'false'}")


if __name__ == "__main__":
    main()
