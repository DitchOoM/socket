#!/usr/bin/env python3
"""F3 of the files-on-the-loop design: `io-testkit` is split from `testkit`. The fixtures that name no network type move
(packages com.ditchoom.testkit[.echo] -> com.ditchoom.io.testkit[.echo]); the new fixtures (MemoryByteLink, MemoryByteIn/Out,
FakeFileSystem, ByteLinkContract, FileContract) were written there. Scripted and re-runnable on a newer base.

  io-testkit.py move      move-packages.py step io.3 over io-testkit.tsv, then the files cross from testkit/src to io-testkit/src
  io-testkit.py migrate   hop7.tsv (the moved public names, from `move-packages.py --public io.3` on the tree before `move`) into
                          docs/migration/5.0-reorg.tsv: rows that end at an old name end at the new one, and names the map did
                          not have are added. Not idempotent: run it once, or cherry-pick the docs commit.

Re-run recipe (a clean checkout of the new base, after io-layer.py has run, then the hand edits: `include(":io-testkit")`,
io-testkit/build.gradle.kts, `api(project(":io-testkit"))` in testkit):

  python3 scripts/reorg/io-testkit.py move     # commit
  ./gradlew ktlintFormat --no-build-cache --rerun-tasks   # import order; commit
"""
import os, subprocess, sys

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = subprocess.check_output(["git", "rev-parse", "--show-toplevel"], cwd=HERE, text=True).strip()


def sh(*args, **kw):
    return subprocess.check_call(list(args), cwd=ROOT, **kw)


def tracked():
    return [p for p in subprocess.check_output(["git", "ls-files", "-z"], cwd=ROOT).decode().split("\0") if p]


def move():
    sh(sys.executable, os.path.join(HERE, "move-packages.py"), "io.3", env=dict(os.environ, PACKAGES_TSV=os.path.join(HERE, "io-testkit.tsv")))
    # The mover relocated the files inside :testkit (package directories follow the package); now they cross to :io-testkit.
    for p in tracked():
        if p.startswith("testkit/src/") and "/com/ditchoom/io/testkit/" in p and p.endswith(".kt"):
            new = "io-testkit/" + p[len("testkit/"):]
            os.makedirs(os.path.dirname(os.path.join(ROOT, new)), exist_ok=True)
            sh("git", "mv", p, new)
    # ScriptedEchoStream is a test helper of the echo harness that testkit's own tests (the walk's) use too: it becomes a fixture.
    helper = "io-testkit/src/commonTest/kotlin/com/ditchoom/io/testkit/echo/ScriptedEchoStream.kt"
    fixture = "io-testkit/src/commonMain/kotlin/com/ditchoom/io/testkit/echo/ScriptedEchoStream.kt"
    os.makedirs(os.path.dirname(os.path.join(ROOT, fixture)), exist_ok=True)
    sh("git", "mv", helper, fixture)
    text = open(os.path.join(ROOT, fixture)).read().replace("internal class ScriptedEchoStream", "class ScriptedEchoStream")
    open(os.path.join(ROOT, fixture), "w").write(text)


def migrate():
    path = os.path.join(ROOT, "docs/migration/5.0-reorg.tsv")
    hop = {}
    for line in open(os.path.join(HERE, "hop7.tsv")):
        if line.strip():
            kind, old, new = line.rstrip("\n").split("\t")
            hop[old] = (kind, new)
    lines = open(path).read().rstrip("\n").split("\n")
    known = set()
    out = []
    for line in lines:
        f = line.split("\t")
        if len(f) == 3 and f[0] in ("type", "member", "facade"):
            known.add(f[1])
            if f[2] in hop:
                f[2] = hop[f[2]][1]
                line = "\t".join(f)
        out.append(line)
    out += [f"{kind}\t{old}\t{new}" for old, (kind, new) in hop.items() if old not in known]
    open(path, "w").write("\n".join(out) + "\n")


if __name__ == "__main__":
    if sys.argv[1:] == ["move"]:
        move()
    elif sys.argv[1:] == ["migrate"]:
        migrate()
    else:
        sys.exit(__doc__)
