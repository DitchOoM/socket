#!/usr/bin/env python3
"""F1 of the files-on-the-loop design (= QUIC S0): the byte layer leaves the root `transport` module for a new public
`io` module, and `transport-loop` becomes the internal `io-loop`. Scripted and re-runnable on a newer base.

  io-layer.py prep      text edits that must come first (renames, the one declaration split, the InternalIoApi marker)
  io-layer.py move      move-packages.py step io.1 over io-packages.tsv, then the files cross from src/ to io/src/
  io-layer.py loop      move-packages.py step io.2 over io-loop-packages.tsv, then transport-loop -> io-loop everywhere
  io-layer.py all       prep, move, loop (run ktlintFormat after; see scripts/reorg/README.md for the whole recipe)

The decided names (owner, 2026-12-11): ByteLink (was PumpLink), drive (was pumpSession), Driver/DriverLane/DriveBounds (was
Pump/PumpLane/PumpBounds), ChunkedReads/ChunkedSends (was LinkReads/LinkSends, the byte-in/byte-out engines of a socket
stream), InternalIoApi (was InternalSocketApi on the moved files, and InternalSocketLoopApi in io-loop). The class renames
come before the move so the sansio interfaces LinkReads/LinkWrites, which ByteLink names, can stand in the same package.

What does NOT move, and why: the files that name SocketException, TransportConfig or the observer (ChunkedReads,
ChunkedSends, MemoryLink, ByteStreamSugar, ReadBufferSource, io/WriteRoute, LinkFailures' asFailure). io may not name
transport, and cutting those couplings is design work, not a move; they are listed in docs/migration notes of this step.
"""
import os, re, subprocess, sys

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = subprocess.check_output(["git", "rev-parse", "--show-toplevel"], cwd=HERE, text=True).strip()
T = "src/commonMain/kotlin/com/ditchoom/transport"
FROZEN = re.compile(r"^docs/(reorg|migration|rfc)/|^docs/perf-log|^scripts/reorg/|\.api$|/resources/|/fixtures/|\.trace$|package-lock|^\.github/scripts/tests/migrate-consumer")


def sh(*args, **kw):
    return subprocess.check_call(list(args), cwd=ROOT, **kw)


def tracked():
    return [p for p in subprocess.check_output(["git", "ls-files", "-z"], cwd=ROOT).decode().split("\0") if p and os.path.isfile(os.path.join(ROOT, p))]


def read(p):
    return open(os.path.join(ROOT, p), encoding="utf-8").read()


def write(p, text):
    os.makedirs(os.path.dirname(os.path.join(ROOT, p)), exist_ok=True)
    open(os.path.join(ROOT, p), "w", encoding="utf-8").write(text)


def pkg_of(text):
    m = re.search(r"^package\s+([\w.]+)", text, re.M)
    return m.group(1) if m else ""


def rows(tsv):
    return [l.rstrip("\n").split("\t") for l in open(os.path.join(HERE, tsv)) if l.strip() and not l.startswith("#")]


def moved_files(tsv="io-packages.tsv"):
    """Tracked paths of the `file` rows of the root module (module "."), found by basename and package line."""
    kt = [p for p in tracked() if p.endswith(".kt") and p.startswith("src/")]
    out = []
    for _, kind, module, old, what, new, *_ in rows(tsv):
        if module != ".":
            continue
        hit = [p for p in kt if os.path.basename(p) == what and pkg_of(read(p)) == old]
        if not hit:
            sys.exit(f"{tsv}: no file matches {old} {what}")
        out += hit
    return out


def ensure_import(text, name):
    if re.search(r"^import " + re.escape(name) + r"$", text, re.M):
        return text
    imports = list(re.finditer(r"^import .*\n", text, re.M))
    line = f"import {name}\n"
    if imports:
        at = imports[-1].end()
        return text[:at] + line + text[at:]
    return re.sub(r"^(package .*\n)", lambda m: m.group(1) + "\n" + line, text, count=1, flags=re.M)


def prep():
    # 1. The marker the moved files carry from now on. Same text as InternalSocketApi: one opt-in for every internal seam of io.
    write(f"{T}/InternalIoApi.kt", '''package com.ditchoom.transport

/**
 * Marks a declaration as part of the I/O layer's own seams (ByteLink, drive, the chunk machinery, the owned loop): public
 * only so socket's other modules can reach it, never a supported consumer API. It changes without deprecation and
 * without a semver guarantee.
 */
@RequiresOptIn(
    level = RequiresOptIn.Level.ERROR,
    message =
        "This is a seam between socket's own modules, not a supported API: it changes without deprecation " +
            "and without a semver guarantee.",
)
@Retention(AnnotationRetention.BINARY)
@Target(
    AnnotationTarget.CLASS,
    AnnotationTarget.FUNCTION,
    AnnotationTarget.PROPERTY,
    AnnotationTarget.CONSTRUCTOR,
    AnnotationTarget.TYPEALIAS,
)
annotation class InternalIoApi
''')
    sh("git", "add", f"{T}/InternalIoApi.kt")
    # 2. LinkFailures.kt keeps the failures every link shares and OurSide (which io's ReadTurn names); the SocketException
    # bridge `asFailure` is a transport thing and joins FailureExceptions.kt.
    lf = read(f"{T}/LinkFailures.kt")
    cut = lf.index("/** What the socket threw")
    bridge = lf[cut:]
    head = lf[:cut].rstrip("\n") + "\n"
    head = head.replace("import com.ditchoom.outcome.Failure\n", "")
    head = head.replace("/** Whether this side closed the link. */\ninternal enum class OurSide", "/** Whether this side closed the link. */\n@InternalIoApi\nenum class OurSide")
    write(f"{T}/LinkFailures.kt", head)
    fe = read(f"{T}/FailureExceptions.kt")
    fe = ensure_import(fe, "com.ditchoom.outcome.EndCode")
    fe = ensure_import(fe, "com.ditchoom.outcome.LossKind")
    write(f"{T}/FailureExceptions.kt", fe.rstrip("\n") + "\n\n" + bridge)
    # 3. LinkReads/LinkSends (the classes) -> ChunkedReads/ChunkedSends, only where the class is meant.
    for p in tracked():
        if not p.endswith((".kt", ".kts", ".md", ".java")) or FROZEN.search(p):
            continue
        text = read(p)
        if not re.search(r"\bLink(Reads|Sends)\b", text):
            continue
        sans = re.search(r"^import com\.ditchoom\.transport\.sansio\.Link(Reads|Writes)\b", text, re.M)
        cls = re.search(r"^import com\.ditchoom\.transport\.Link(Reads|Sends)\b", text, re.M) or (pkg_of(text) == "com.ditchoom.transport" and p.endswith(".kt"))
        if not cls or (sans and not re.search(r"^import com\.ditchoom\.transport\.Link(Reads|Sends)\b", text, re.M)):
            continue
        new = re.sub(r"\bLinkReads\b", "ChunkedReads", re.sub(r"\bLinkSends\b", "ChunkedSends", text))
        if new != text:
            write(p, new)
    for old, new in (("LinkReads.kt", "ChunkedReads.kt"), ("LinkSends.kt", "ChunkedSends.kt")):
        sh("git", "mv", f"{T}/{old}", f"{T}/{new}")
    # 4. The Pump* family -> ByteLink / drive / Driver (rename-types.py rewrites every tracked file but recorded evidence).
    sh(sys.executable, os.path.join(HERE, "rename-types.py"), os.path.join(HERE, "io-renames.tsv"))
    for p in tracked():
        base = os.path.basename(p)
        new = re.sub(r"^PumpLink\.kt$", "ByteLink.kt", re.sub(r"^PumpLane", "DriverLane", re.sub(r"^Pump\.kt$", "Driver.kt", base)))
        if new != base and p.endswith(".kt"):
            sh("git", "mv", p, os.path.join(os.path.dirname(p), new))
    # 5. The moved files carry InternalIoApi, not InternalSocketApi.
    for p in moved_files():
        text = read(p)
        new = re.sub(r"\bInternalSocketApi\b", "InternalIoApi", text)
        if new != text:
            write(p, new)


def run_mover(step, tsv):
    env = dict(os.environ, PACKAGES_TSV=os.path.join(HERE, tsv))
    sh(sys.executable, os.path.join(HERE, "move-packages.py"), step, env=env)


def move():
    run_mover("io.1", "io-packages.tsv")
    # The mover relocated the files inside the root module (package directories follow the package); now they cross to io.
    for p in tracked():
        if p.startswith("src/") and "/com/ditchoom/io/" in p + "/" and p.endswith(".kt"):
            new = "io/" + p
            os.makedirs(os.path.dirname(os.path.join(ROOT, new)), exist_ok=True)
            sh("git", "mv", p, new)


def loop():
    run_mover("io.2", "io-loop-packages.tsv")
    # One opt-in marker for the I/O layer: InternalSocketLoopApi is InternalIoApi now.
    marker = next(p for p in tracked() if p.startswith("transport-loop/") and p.endswith("/InternalSocketLoopApi.kt"))
    sh("git", "rm", "-q", "-f", marker)
    for p in tracked():
        if not p.endswith((".kt", ".kts", ".md", ".java", ".yaml", ".yml", ".sh", ".py")) or FROZEN.search(p):
            continue
        text = read(p)
        if "InternalSocketLoopApi" not in text:
            continue
        new = text.replace("import com.ditchoom.io.loop.InternalSocketLoopApi\n", "import com.ditchoom.io.InternalIoApi\n")
        new = new.replace("com.ditchoom.io.loop.InternalSocketLoopApi", "com.ditchoom.io.InternalIoApi")
        new = re.sub(r"\bInternalSocketLoopApi\b", "InternalIoApi", new)
        if p.endswith(".kt") and pkg_of(new) not in ("com.ditchoom.io",) and re.search(r"\bInternalIoApi\b", new):
            new = ensure_import(new, "com.ditchoom.io.InternalIoApi")
        write(p, new)
    sh("git", "mv", "transport-loop", "io-loop")
    for p in tracked():
        if FROZEN.search(p) or p.endswith(".api") or not os.path.isfile(os.path.join(ROOT, p)):
            continue
        try:
            text = read(p)
        except UnicodeDecodeError:
            continue
        new = re.sub(r"(?<![\w-])transport-loop(?![\w])", "io-loop", text)
        if new != text:
            write(p, new)
    for p in tracked():
        if p.endswith("/transport-loop.api") or p.endswith("/transport-loop.klib.api"):
            sh("git", "mv", p, p.replace("transport-loop.", "io-loop."))


if __name__ == "__main__":
    steps = {"prep": [prep], "move": [move], "loop": [loop], "all": [prep, move, loop]}
    if sys.argv[1:2] and sys.argv[1] in steps:
        for s in steps[sys.argv[1]]:
            s()
    else:
        sys.exit(__doc__)
