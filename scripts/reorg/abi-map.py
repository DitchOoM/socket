#!/usr/bin/env python3
"""The ABI dumps against docs/migration/5.0-reorg.tsv: did packages move, and nothing else?

  abi-map.py check BASE    apply the map's package moves to the dumps of commit BASE; exit 1 unless the result is
                           what is checked in now, declaration for declaration, in every dump
  abi-map.py linux BASE    write BASE's Linux dumps with the map applied (a Mac cannot regenerate those)

A package move is a `type`, `member` or `facade` row whose old and new names end the same. Only the order may differ
in a check (dumps are sorted by name, so a moved declaration moves), and the hash the JVM adds to a function that takes
a value class (`index-4bI2_kA`), which Kotlin makes from the class's qualified name. `linux` re-sorts as the dump tool does.
"""
import os, re, subprocess, sys
from collections import defaultdict

ROOT = subprocess.check_output(["git", "rev-parse", "--show-toplevel"], cwd=os.path.dirname(os.path.abspath(__file__)), text=True).strip()


def git(*args):
    return subprocess.check_output(["git", *args], cwd=ROOT, text=True)


def moves():
    by = defaultdict(dict)
    for line in open(os.path.join(ROOT, "docs/migration/5.0-reorg.tsv")):
        kind, old, new = (line.rstrip("\n").split("\t") + ["", ""])[:3]
        if kind in ("type", "member", "facade") and old.rpartition(".")[2] == new.rpartition(".")[2] and old != new:
            pkg, _, name = old.rpartition(".")
            by[pkg][name] = new.rpartition(".")[0]
    return by


def apply(text, by):
    """Names are a/b/C in a JVM dump; a.b/C in a klib dump, and a.b.C inside its signatures."""
    for pkg, names in by.items():
        alt = "|".join(sorted(map(re.escape, names), key=len, reverse=True))
        slashed = pkg.replace(".", "/")
        text = re.sub(re.escape(slashed) + rf"/({alt})(?!\w)", lambda m: "\0" + names[m.group(1)].replace(".", "/") + "/" + m.group(1), text)
        text = re.sub(rf"(?<![\w\0])(?<!\w\.){re.escape(pkg)}([/.])({alt})(?![\w-])", lambda m: "\0" + names[m.group(2)] + m.group(1) + m.group(2), text)
    return text.replace("\0", "")


def blocks(lines):
    """Nested items: [comment lines, header, children, closing line]."""
    out, i, lead = [], 0, []
    while i < len(lines):
        line = lines[i]
        if not line.strip():
            i += 1
            continue
        if line.lstrip().startswith("//"):
            lead = [] if line.startswith("// Library unique name") else lead + [line]  # drops the dump's own header
            i += 1
            continue
        if line.rstrip().endswith("{") or re.search(r"\{ *//", line):
            indent = len(line) - len(line.lstrip())
            j = i + 1
            while not (lines[j].startswith(" " * indent + "}") or lines[j].startswith("\t" * indent + "}")) or len(lines[j]) - len(lines[j].lstrip()) != indent:
                j += 1
            out.append((tuple(lead), line, blocks(lines[i + 1:j]), lines[j]))
            i = j + 1
        else:
            out.append((tuple(lead), line, None, None))
            i += 1
        lead = []
    return out


HASH = re.compile(r"(?<=\w)-(?!impl)[\w-]{7}(?=(\$\w+)? \()")


def canonical(items):
    return sorted((lead, HASH.sub("-hash", head), canonical(kids) if kids is not None else (), end or "") for lead, head, kids, end in items)


def check(base):
    by, bad, seen = moves(), 0, 0
    for path in git("ls-tree", "-r", "--name-only", base).split("\n"):
        if not path.endswith(".api") or path.startswith("docs/"):
            continue
        seen += 1
        want = canonical(blocks(apply(git("show", f"{base}:{path}"), by).split("\n")))
        have = canonical(blocks(open(os.path.join(ROOT, path)).read().split("\n"))) if os.path.exists(os.path.join(ROOT, path)) else []
        if want != have:
            bad += 1
            print(f"{path}: {len([w for w in want if w not in have])} declarations of {base} + map are missing or changed, "
                  f"{len([h for h in have if h not in want])} are unexpected")
            for sign, a, b in (("-", want, have), ("+", have, want)):
                for item in [x for x in a if x not in b][:5]:
                    print(f"  {sign} {item[1].strip()[:180]}")
    new = [p for p in git("ls-files", "*.api").split("\n") if p and not p.startswith("docs/") and subprocess.run(["git", "cat-file", "-e", f"{base}:{p}"], cwd=ROOT, stderr=subprocess.DEVNULL).returncode]
    for p in new:
        bad += 1
        print(f"{p}: a dump {base} does not have")
    print(f"abi-map: {seen} dumps of {base}, {seen - bad} equal to it with the map applied" + ("" if not bad else f", {bad} not"))
    return 1 if bad or not seen else 0


NAME = re.compile(r"(?:<#A|\(?com\.ditchoom)")


def resorted(text):
    """Every run of items of one kind, in the order of its own text: the order a klib dump has."""
    lines = text.split("\n")
    at = next(i for i, l in enumerate(lines) if l.startswith("// Library unique name")) + 1 if lines[0].startswith("// Klib") else 0

    # Top-level items with the blank line after them kept as they were.
    items, i = [], at
    while i < len(lines):
        start = i
        while i < len(lines) and (not lines[i].strip() or lines[i].startswith("//")):
            i += 1
        if i >= len(lines):
            break
        head = lines[i]
        if head.rstrip().endswith("{") or re.search(r"\{ *//", head):
            while not lines[i].startswith("}"):
                i += 1
        else:
            while i + 1 < len(lines) and lines[i + 1].startswith(("    ", "\t")):
                i += 1
        i += 1
        items.append((lines[start:i], head))
    tail = lines[sum(len(x[0]) for x in items) + at:]
    out, run, key = lines[:at], [], None

    def flush():
        blanks = [next(i for i, l in enumerate(chunk) if l.strip()) for chunk, _ in run]
        bodies = sorted((chunk[n:] for n, (chunk, _) in zip(blanks, run)), key=lambda b: next(l for l in b if not l.startswith("//")))
        for n, body in zip(blanks, bodies):
            out.extend([""] * n + body)

    for chunk, head in items:
        targets = next((l for l in chunk if l.startswith("// Targets")), "")
        kind = (targets, NAME.split(head)[0] if NAME.search(head) else head.split(" com")[0])
        if kind != key and run:
            flush()
            run = []
        key = kind
        run.append((chunk, head))
    if run:
        flush()
    return "\n".join(out + tail)


def linux(base):
    by = moves()
    for path in git("ls-tree", "-r", "--name-only", base).split("\n"):
        if not (path.endswith(".api") and "/linux/" in "/" + path) or path.startswith("docs/"):
            continue
        # JVM and Android dumps do not depend on the host: the Mac's are theirs.
        twin = path.replace("linux/", "macos/")
        old, now = git("show", f"{base}:{path}"), None
        if not path.endswith(".klib.api") and os.path.exists(os.path.join(ROOT, twin)) and old == git("show", f"{base}:{twin}"):
            now = open(os.path.join(ROOT, twin)).read()
        else:
            applied = apply(old, by)
            now = resorted(applied) if applied != old else old
        open(os.path.join(ROOT, path), "w").write(now)


if __name__ == "__main__":
    if len(sys.argv) != 3 or sys.argv[1] not in ("check", "linux"):
        sys.exit(__doc__)
    sys.exit(check(sys.argv[2]) if sys.argv[1] == "check" else linux(sys.argv[2]))
