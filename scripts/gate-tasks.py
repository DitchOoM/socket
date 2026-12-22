#!/usr/bin/env python3
"""Names the Gradle test tasks a diff can affect: the changed modules plus every module above them in the layer graph.

    scripts/gate-tasks.py [--ios] [--lincheck] [--no-lint] [--linux] <base> [<head>]
    scripts/gate-snapshot.sh <commit> -- $(scripts/gate-tasks.py origin/a11/assemble)

stdout: one line of qualified task names (empty when no Gradle task is affected). stderr: why each module is in.
For an agent's INTERMEDIATE gates. A final gate stays complete and unfiltered.

How it decides
  * The module graph is Gradle's own: scripts/gate-graph.init.gradle prints every project, its dir, every project
    dependency of every configuration (test-only edges and the ones wired from the root build.gradle.kts included) and
    every test task. It is read once per state of the build files and cached under ~/.cache/socket-gate-graph
    (GATE_GRAPH_CACHE overrides), keyed by the git blob ids of every build script, the version catalog and
    gradle.properties at <head>.
  * A changed file belongs to the module with the longest matching directory; the root module owns only the root src/.
  * A file that can change what every module builds (buildSrc, build-logic, gradle/, settings, the root build script,
    gradle.properties, rust-toolchain.toml, kotlin-js-store, gradlew) or that no module owns and nothing below lists as
    harmless puts EVERY module in. Documentation, .github, scripts and the other known-harmless paths add none.
  * Affected modules = changed modules + everything that depends on them, transitively.
  * Tasks per affected module: every test task the module has, except the ones that need a device, a browser, Docker or
    another OS: connected/instrumented Android, *Browser*, harness/interop, linux*/mingw* native, iosArm64 and (unless
    --ios) the iOS/tvOS/watchOS simulators; lincheckTest only with --lincheck or when a changed file mentions Lincheck.
    Plus ktlintCheck and checkKotlinAbi of the module (--no-lint drops them).
  * --linux prints only the linuxX64 test tasks of the same affected modules: the list for a second gate (gate-snapshot picks
    alien for it).
"""
import argparse
import hashlib
import os
import re
import subprocess
import sys
import tempfile

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.abspath(os.path.join(HERE, ".."))

GLOBAL_PREFIXES = (
    "buildSrc/", "build-logic/", "gradle/", "kotlin-js-store/", "gradlew",
)
GLOBAL_FILES = {
    "settings.gradle.kts", "build.gradle.kts", "gradle.properties", "rust-toolchain.toml", "gradle-daemon-jvm.properties",
    "gradle/libs.versions.toml",
}
HARMLESS_PREFIXES = (
    "docs/", ".github/", "scripts/", "THIRD_PARTY_NOTICES", "ios-probe/", "karma.config.d/", "webpack.config.d/", "api/",
    ".claude/", "tools/docs-samples/",
)
HARMLESS_SUFFIXES = (".md", ".txt", ".mdx")
EXCLUDED_TASK = re.compile(
    r"(Browser|connected|Instrumented|[Hh]arness|[Ii]nterop|Docker|^replayKeptRecording$|^linux|^mingw|^iosArm64|^watchosArm|^tvosArm|^androidNative|X64Test$|^testReleaseUnitTest$)")
NOT_GATED = (":benchmark-", ":docs-samples", ":ios-probe", ":hprof-suspended")
# No test gate compiles C for bionic, and a change that builds on glibc and Apple libc can still break there (qn_strerror did). A C source, a
# header or the module's build script that changes adds the Android build of that module's glue, which takes seconds. quic-quiche's own
# Android task runs cargo for quiche (minutes), so it stays with the final gate.
ANDROID_NATIVE = (
    (":udp-natives", re.compile(r"\.(c|h|cc|cpp|hpp)$|(^|/)build\.gradle\.kts$|(^|/)gradle\.properties$"), "buildAndroidQnetArm64v8a"),
)
SIMULATOR_TASK = re.compile(r"(^ios|^tvos|^watchos).*Simulator")


def git(*args, cwd=REPO):
    return subprocess.run(["git", *args], cwd=cwd, check=True, capture_output=True, text=True).stdout


def graph_key(head):
    names = git("ls-tree", "-r", head).splitlines()
    keep = []
    for line in names:
        meta, path = line.split("\t", 1)
        if path.endswith(".gradle.kts") or path.startswith(("buildSrc/", "build-logic/")) or path in (
                "gradle/libs.versions.toml", "gradle.properties", "settings.gradle.kts", "rust-toolchain.toml"):
            keep.append(meta.split()[2] + " " + path)
    init = hashlib.sha256(open(os.path.join(HERE, "gate-graph.init.gradle"), "rb").read()).hexdigest()
    return hashlib.sha256(("\n".join(keep) + "\n" + init).encode()).hexdigest()[:32]


def load_graph(head, explicit):
    if explicit:
        return open(explicit).read()
    cache = os.environ.get("GATE_GRAPH_CACHE", os.path.expanduser("~/.cache/socket-gate-graph"))
    os.makedirs(cache, exist_ok=True)
    path = os.path.join(cache, graph_key(head) + ".txt")
    if os.path.exists(path):
        return open(path).read()
    sys.stderr.write("gate-tasks: reading the module graph from Gradle (once per state of the build files, about 1-2 min)\n")
    wt = tempfile.mkdtemp(prefix="gate-graph-")
    try:
        git("worktree", "add", "--detach", wt, head)
        env = dict(os.environ)
        env.setdefault("ANDROID_HOME", os.path.expanduser("~/Library/Android/sdk"))
        tmp_out = path + ".tmp.%d" % os.getpid()
        subprocess.run(
            [os.path.join(wt, "gradlew"), "-q", "--no-scan", "--no-watch-fs", "--no-build-cache", "--max-workers=2",
             "-Dgate.graph.out=" + tmp_out, "--init-script", os.path.join(HERE, "gate-graph.init.gradle"), "help"],
            cwd=wt, env=env, check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        os.replace(tmp_out, path)
    finally:
        subprocess.run(["git", "worktree", "remove", "--force", wt], cwd=REPO, capture_output=True)
        subprocess.run(["git", "worktree", "prune"], cwd=REPO, capture_output=True)
    return open(path).read()


def parse(text):
    dirs, edges, tasks = {}, set(), {}
    for line in text.splitlines():
        p = line.split()
        if not p:
            continue
        if p[0] == "dir":
            dirs[p[1]] = p[2]
        elif p[0] == "edge" and p[1] != p[2]:
            edges.add((p[1], p[2], p[3] if len(p) > 3 else "main"))
        elif p[0] == "task":
            tasks.setdefault(p[1], set()).add(p[2])
    return dirs, edges, tasks


def owner(path, dirs):
    best, best_len = None, -1
    for mod, d in dirs.items():
        if d == ".":
            continue
        if (path == d or path.startswith(d + "/")) and len(d) > best_len:
            best, best_len = mod, len(d)
    if best is not None:
        return best
    if path.startswith("src/") and ":" in dirs:
        return ":"
    return None


def main():
    ap = argparse.ArgumentParser(add_help=True, description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("base")
    ap.add_argument("head", nargs="?", default="HEAD")
    ap.add_argument("--ios", action="store_true", help="add the iOS/tvOS/watchOS simulator test tasks")
    ap.add_argument("--lincheck", action="store_true", help="add lincheckTest of every affected module")
    ap.add_argument("--linux", action="store_true",
                    help="print ONLY the linuxX64 test tasks of the affected modules, for a second gate on alien (the default list leaves them out)")
    ap.add_argument("--modules", action="store_true",
                    help="print the affected modules, one per line, instead of tasks (CI reuse: scripts/ci-reuse.py)")
    ap.add_argument("--universe", action="store_true", help="with --modules: print every module of the graph instead")
    ap.add_argument("--strict", action="store_true",
                    help="for CI reuse: test kits are NOT a barrier and only docs and Markdown/text files are harmless "
                         "(.github, scripts, api and every unknown path put every module in)")
    ap.add_argument("--no-lint", action="store_true", help="leave out ktlintCheck and checkKotlinAbi")
    ap.add_argument("--graph", help="read this graph file instead of asking Gradle (tests)")
    ap.add_argument("--files", help="read the changed files from this file, one per line (tests)")
    a = ap.parse_args()

    head = git("rev-parse", a.head).strip()
    if a.files:
        changed = [l.strip() for l in open(a.files) if l.strip()]
        lincheck_mentioned = set()
    else:
        base = git("merge-base", a.base, head).strip()
        changed = [l for l in git("diff", "--name-only", "--no-renames", base, head).splitlines() if l]
        lincheck_mentioned = set()
    if not changed:
        sys.stderr.write("gate-tasks: empty diff between %s and %s: wrong base, or nothing committed? Naming no task would prove nothing.\n"
                         % (a.base, a.head))
        return 3
    dirs, edges, tasks = parse(load_graph(head, a.graph))
    if not dirs:
        sys.stderr.write("gate-tasks: the module graph is empty; run the full gate\n")
        return 2

    changed_modules, reasons, everything = set(), {}, None
    native_tasks = []
    for f in changed:
        for mod, pattern, task in ANDROID_NATIVE:
            if mod in dirs and owner(f, dirs) == mod and pattern.search(f):
                t = mod + ":" + task
                if t not in native_tasks:
                    native_tasks.append(t)
                    sys.stderr.write("gate-tasks: %s changed: %s compiles it for Android (bionic)\n" % (f, t))
    for f in changed:
        if f in GLOBAL_FILES or f.startswith(GLOBAL_PREFIXES):
            everything = everything or f
            continue
        m = owner(f, dirs)
        if m is not None:
            changed_modules.add(m)
            reasons.setdefault(m, []).append(f)
            if "lincheck" in f.lower():
                lincheck_mentioned.add(m)
            continue
        if a.strict:
            if f.startswith(("docs/", "THIRD_PARTY_NOTICES")) or f.endswith(HARMLESS_SUFFIXES):
                continue
        elif f.startswith(HARMLESS_PREFIXES) or f.endswith(HARMLESS_SUFFIXES) or f == "LICENSE.md":
            continue
        everything = everything or f

    if everything:
        sys.stderr.write("gate-tasks: %s can change what every module builds: all modules are affected\n" % everything)
        affected = set(dirs) | {m for m in tasks}
    else:
        # A main-configuration edge A -> B means A's code uses B's: a change in B reaches A and then everything using A.
        # A test-configuration edge means only A's TESTS use B: A's tests are affected, A's own users are not.
        rdeps = {}
        for a_, b_, kind in edges:
            if kind == "main":
                rdeps.setdefault(b_, set()).add(a_)
        # Test kits (:testkit, :*-testkit) are used by the tests of almost every module, and :testkit itself builds on :tcp,
        # :udp and :quic-quiche. Following that chain would put every module's tests in for any change below the kit.
        # So a kit is affected (its own tests and compile run) but is a barrier: what merely USES a kit is selected only
        # when the kit's own files changed. A final gate runs everything.
        def kit(m):
            return m.endswith("testkit") and not a.strict
        affected, todo = set(changed_modules), list(changed_modules)
        while todo:
            m = todo.pop()
            if kit(m) and m not in changed_modules:
                continue
            for up in rdeps.get(m, ()):
                if up not in affected:
                    affected.add(up)
                    todo.append(up)
        tests_only = {a_ for a_, b_, kind in edges
                      if kind == "test" and b_ in affected and a_ not in affected and not (kit(b_) and b_ not in changed_modules)}
        affected |= tests_only
        for m in sorted(changed_modules):
            fs = reasons[m]
            sys.stderr.write("gate-tasks: %s changed (%d file%s, e.g. %s)\n" % (m, len(fs), "" if len(fs) == 1 else "s", fs[0]))
        above = sorted(affected - changed_modules)
        if tests_only:
            sys.stderr.write("gate-tasks: only their tests use a changed module: %s\n" % " ".join(sorted(tests_only)))
        if above:
            sys.stderr.write("gate-tasks: above them: %s\n" % " ".join(above))

    if a.modules:
        print("\n".join(sorted(dirs if a.universe else affected)))
        return 0
    out = []
    skipped = sorted(m for m in affected if m.startswith(NOT_GATED))
    if skipped:
        sys.stderr.write("gate-tasks: not selected (benchmarks, samples, probes; the final gate covers them): %s\n" % " ".join(skipped))
    for m in sorted(affected):
        if m.startswith(NOT_GATED):
            continue
        for t in sorted(tasks.get(m, ())):
            if a.linux:
                if re.match(r"^linuxX64.*Test$", t):
                    out.append((m if m != ":" else "") + ":" + t)
                continue
            lint = t in ("ktlintCheck", "checkKotlinAbi")
            if lint:
                if a.no_lint:
                    continue
            else:
                if EXCLUDED_TASK.search(t):
                    continue
                if SIMULATOR_TASK.search(t) and not a.ios:
                    continue
                if t == "lincheckTest" and not (a.lincheck or m in lincheck_mentioned):
                    continue
            out.append((m if m != ":" else "") + ":" + t)
    if not a.linux:
        out.extend(t for t in native_tasks if t not in out)
    if not out:
        if not changed_modules and not everything:
            sys.stderr.write("gate-tasks: no Gradle task is affected by this diff (documentation, scripts or workflows only)\n")
        elif skipped and not (affected - set(skipped)):
            pass  # the benchmarks and samples line above says why; the final gate covers them
        else:
            sys.stderr.write("gate-tasks: this diff selects no task although it changes code or build files (%s); the module graph "
                             "or the base is wrong. Run the full gate.\n" % (everything or ", ".join(sorted(changed_modules))))
            return 3
    print(" ".join(out))
    return 0


if __name__ == "__main__":
    sys.exit(main())
