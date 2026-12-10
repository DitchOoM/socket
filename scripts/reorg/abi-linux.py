#!/usr/bin/env python3
"""Linux ABI dumps after a rename, from the macOS ones (a Mac cannot build the Linux klibs).

  abi-linux.py OLD

For every api/macos dump that changed against commit OLD (a new name counts: its old file is the one of that
directory OLD had and the tree no longer names), the diff of the macOS dump is applied as a patch to the Linux dump of
the same module, which keeps the lines only Linux has. Rejected hunks fail the run. The stale old-named files go.
"""
import os, re, subprocess, sys, tempfile
from collections import Counter, defaultdict

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import rename5  # noqa: E402

ROOT = subprocess.check_output(["git", "rev-parse", "--show-toplevel"], text=True).strip()
os.chdir(ROOT)
old = sys.argv[1]


def git(*a):
    return subprocess.run(["git", *a], capture_output=True, text=True).stdout


def old_text(path):
    r = subprocess.run(["git", "show", f"{old}:{path}"], capture_output=True, text=True)
    return r.stdout if r.returncode == 0 else None


# scripts/reorg/hop2.tsv: the name rows of the 5.0 rename (old public name, new one), written by the rename script. The
# Linux dump of a module has declarations a Mac cannot dump (linuxMain), so it is renamed by these rows, not patched.
NAMES, PKGS = {}, defaultdict(Counter)
for line in open(os.path.join(ROOT, "scripts/reorg/hop2.tsv")):
    kind, o, n = line.rstrip("\n").split("\t")
    op, _, on = o.rpartition("."); np_, _, nn = n.rpartition(".")
    NAMES[(op, on)] = (np_, nn)
    PKGS[op][np_] += 1
TOKEN = re.compile(r"com\.ditchoom(?:\.[a-z][A-Za-z0-9_]*)*([./])([A-Za-z_]\w*)")
ARTIFACTS = [("socket-quic-natives", "quic-quiche-natives"), ("socket-quic-sim", "quic-quiche-sim"), ("socket-quic-trace-tools", "quic-trace-tools"),
             ("socket-quic", "quic"), ("socket-tcp", "tcp"), ("socket-udp", "udp"), ("socket-loop", "transport-loop"), ("socket-network", "transport"),
             ("socket-http3", "http3"), ("socket-trace", "trace"), ("socket-testkit", "testkit"), ("socket-testsuite", "testsuite"),
             ("socket-webtransport", "webtransport")]


HEADER = re.compile(r"^(\s*(?:[a-z]+ )*(?:class|interface|object) [^ ]+ : )(.*?)( \{ // .*)$", re.M)


def sort_supertypes(m):
    parts, depth, cur = [], 0, ""
    for ch in m.group(2):
        depth += ch == "<"
        depth -= ch == ">"
        if ch == "," and depth == 0:
            parts.append(cur.strip()); cur = ""
        else:
            cur += ch
    parts.append(cur.strip())
    return m.group(1) + ", ".join(sorted(parts)) + m.group(3)


def rename(text):
    def one(m):
        sep, name = m.group(1), m.group(2)
        pkg = m.group(0)[: m.start(1) - m.start(0)]
        hit = NAMES.get((pkg, name))
        if hit:
            return hit[0] + sep + hit[1]
        for o, n in rename5.TEXT_PACKAGES:
            if pkg == o or pkg.startswith(o + "."):
                return n + pkg[len(o):] + sep + name
        top = PKGS[pkg].most_common(1)
        if top and name[:1].isupper() and top[0][1] * 5 >= sum(PKGS[pkg].values()) * 4 and top[0][0] != pkg:
            return top[0][0] + sep + name  # a name the rows lack (an internal-looking one): its package's dominant move
        return m.group(0)
    text = TOKEN.sub(one, text)
    text = HEADER.sub(sort_supertypes, text)
    for a, b in ARTIFACTS:
        text = re.sub(r"(<com\.ditchoom:)" + re.escape(a) + r">", r"\g<1>" + b + ">", text)
    return text


def resolve(text):
    out, mode, ours, theirs = [], 0, [], []
    for line in text.split("\n"):
        if line.startswith("<<<<<<< "):
            mode, ours, theirs = 1, [], []
        elif line.startswith("=======") and mode == 1:
            mode = 2
        elif line.startswith(">>>>>>> ") and mode == 2:
            keep = [l for l in ours if not l.startswith("// Targets:")]
            if len(keep) != len([l for l in theirs if not l.startswith("// Targets:")]):
                return None
            linux = next((l for l in ours if l.startswith("// Targets:")), None)
            out += [linux if linux and l.startswith("// Targets:") else l for l in theirs]
            mode = 0
        elif mode == 1:
            ours.append(line)
        elif mode == 2:
            theirs.append(line)
        else:
            out.append(line)
    return "\n".join(out)


tracked = set(git("ls-tree", "-r", "--name-only", old).split("\n"))
new_files = [os.path.join(d, f) for d, _, fs in os.walk(".") for f in fs
             if "/api/macos/" in os.path.join(d, f) and f.endswith(".api") and "/build/" not in d and "docs/" not in d]
new_files = [p[2:] for p in new_files]
failures = 0
for p in sorted(new_files):
    if not os.path.exists(p):
        continue
    d, name = os.path.split(p)
    base = old_text(p)
    if base is not None and base == open(p).read():
        continue  # unchanged (or a stale old-named dump, which its replacement deletes)
    stale = None
    if base is None:
        cands = [t for t in tracked if os.path.dirname(t) == d and t.endswith(".klib.api") == name.endswith(".klib.api") and not os.path.exists(t)]
        # the dump this one replaced: the same directory's file that the tree no longer has (or still has, stale)
        cands = [t for t in tracked if os.path.dirname(t) == d and t.endswith(".klib.api") == name.endswith(".klib.api") and t != p]
        stale = cands[0] if len(cands) == 1 else None
        base = old_text(stale) if stale else None
    lin_new = ("/" + p).replace("/api/macos/", "/api/linux/")[1:]
    lin_old = ("/" + (stale or p)).replace("/api/macos/", "/api/linux/")[1:]
    lin_text = old_text(lin_old)
    if base is None:
        # a dump with no predecessor: only a mac host could have made it; copy for jvm/android
        if not name.endswith(".klib.api"):
            os.makedirs(os.path.dirname(lin_new), exist_ok=True)
            open(lin_new, "w").write(open(p).read())
        else:
            print("no old dump for", p, file=sys.stderr); failures += 1
        continue
    new = open(p).read()
    if lin_text is None:
        print("no old Linux dump for", p, file=sys.stderr); failures += 1; continue
    with tempfile.TemporaryDirectory() as t:
        a, b, c = (os.path.join(t, n) for n in "abc")
        open(a, "w").write(rename(base)); open(b, "w").write(new); open(c, "w").write(rename(lin_text))
        # three-way merge: base = the old macOS dump, ours = the old Linux dump, theirs = the new macOS dump. The only
        # conflicts are a `// Targets:` line (apple vs linux) beside a changed declaration: take the macOS side, keep Linux's target.
        merged = subprocess.run(["git", "merge-file", "-p", c, a, b], capture_output=True, text=True).stdout
        merged = resolve(merged)
        if merged is None:
            print("conflict that is not a target line in", lin_new, file=sys.stderr); failures += 1; continue
        open(c, "w").write(merged)
        text = open(c).read()
    os.makedirs(os.path.dirname(lin_new), exist_ok=True)
    open(lin_new, "w").write(text)
    if stale:
        for s in (stale, ("/" + stale).replace("/api/macos/", "/api/linux/")[1:]):
            if os.path.exists(s) and s != p and s != lin_new:
                os.remove(s)
sys.exit(1 if failures else 0)
