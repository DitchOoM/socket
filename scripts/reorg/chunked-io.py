#!/usr/bin/env python3
"""F3b of the files-on-the-loop design: the generic byte-in/byte-out engines (ChunkedReads, ChunkedSends, ThrownFailures, WriteRoute)
leave the root `transport` module for `io`, so the file readers and writers run the one implementation the sockets run.
Scripted and re-runnable on a newer base.

  chunked-io.py move      move-packages.py step io.4 over chunked-io.tsv, then the files cross from src/ to io/src/
  chunked-io.py migrate   hop8.tsv (the moved public names, from `move-packages.py --public io.4` on the tree before `move`) into
                          docs/migration/5.0-reorg.tsv: rows that end at an old name end at the new one, and names the map did
                          not have are added. Not idempotent: run it once, or cherry-pick the docs commit.

Re-run recipe (a clean checkout of the new base, after io-layer.py and io-testkit.py have run):

  hand commit: ChunkedReads/ChunkedSends name no socket type (failureOf / counted hooks, ThrownFailures), SocketReads/SocketSends
               hold the socket's part, WriteRoute is a file of its own (see the commit "ChunkedReads/ChunkedSends name no socket type")
  python3 scripts/reorg/chunked-io.py move     # commit
  python3 scripts/reorg/chunked-io.py migrate  # once; commit
  ./gradlew ktlintFormat --no-build-cache --rerun-tasks   # import order; commit
"""
import os, subprocess, sys

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = subprocess.check_output(["git", "rev-parse", "--show-toplevel"], cwd=HERE, text=True).strip()
MOVED = ("src/commonMain/kotlin/com/ditchoom/io/ChunkedReads.kt", "src/commonMain/kotlin/com/ditchoom/io/ChunkedSends.kt",
         "src/commonMain/kotlin/com/ditchoom/io/ThrownFailures.kt", "src/commonMain/kotlin/com/ditchoom/io/chunk/WriteRoute.kt")


def sh(*args, **kw):
    return subprocess.check_call(list(args), cwd=ROOT, **kw)


def move():
    sh(sys.executable, os.path.join(HERE, "move-packages.py"), "io.4", env=dict(os.environ, PACKAGES_TSV=os.path.join(HERE, "chunked-io.tsv")))
    # The mover relocated the files inside the root module (package directories follow the package); now they cross to :io.
    for p in MOVED:
        new = "io/" + p
        os.makedirs(os.path.dirname(os.path.join(ROOT, new)), exist_ok=True)
        sh("git", "mv", p, new)


def migrate():
    path = os.path.join(ROOT, "docs/migration/5.0-reorg.tsv")
    hop = {}
    for line in open(os.path.join(HERE, "hop8.tsv")):
        if line.strip() and not line.startswith("#"):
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
