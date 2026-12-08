#!/usr/bin/env python3
"""Moves a consumer of com.ditchoom:socket* to the 5.0 names, from docs/migration/5.0-reorg.tsv.

  migrate-consumer.py [--dry-run] DIR

Rewrites imports and qualified names in DIR's Kotlin and Java, package names in its ProGuard rules and manifests, and
coordinates in its Gradle files. What the map cannot decide is printed as file:line and left alone, and the exit status
is then 1: a name with no replacement, one that became something else (a type that is now a result's case, an artifact
that is now several), and a wildcard import of a package something left. Run ktlintFormat (or the IDE's) after it:
import order changes.
"""
import os, re, sys
from collections import defaultdict

MAP = os.path.join(os.path.dirname(os.path.abspath(__file__)), "../../docs/migration/5.0-reorg.tsv")
SKIP = {".git", ".gradle", ".kotlin", ".idea", "build", "node_modules"}


def load():
    names, artifacts = {}, {}
    for line in open(MAP, encoding="utf-8"):
        if line.startswith(("#", "kind\t")) or not line.strip():
            continue
        kind, old, new = line.rstrip("\n").split("\t")
        if kind == "artifact":
            artifacts[old] = new
        elif "<" not in old:
            names[old] = new
    return names, artifacts


def moved(old, new):
    """Only the package changed: the one thing a rename of text gets right."""
    return old.rpartition(".")[2] == new.rpartition(".")[2]


def alternatives(names):
    return "|".join(sorted(map(re.escape, names), key=len, reverse=True))


def main(root, dry):
    names, artifacts = load()
    name = re.compile(rf"(?<![\w.])({alternatives(names)})(?![\w$])")
    coordinate = re.compile(rf"({alternatives(a for a in artifacts if ' ' not in a)})(?![\w-])")
    left = defaultdict(int)
    for old in names:
        left[old.rpartition(".")[0]] += 1
    star = re.compile(rf"^import\s+({alternatives(left)})\.\*\s*;?\s*$")
    edits, manual = 0, []
    for folder, dirs, files in os.walk(root):
        dirs[:] = [d for d in dirs if d not in SKIP]
        for file in files:
            kotlin = file.endswith((".kt", ".java"))
            if not (kotlin or file.endswith((".kts", ".gradle", ".toml", ".pro", ".xml"))):
                continue
            path = os.path.join(folder, file)
            try:
                text = open(path, encoding="utf-8").read()
            except UnicodeDecodeError:
                continue
            out = []
            for number, line in enumerate(text.split("\n"), 1):
                def rename(m):
                    old = m.group(1)
                    new = names[old]
                    if moved(old, new):
                        return new
                    manual.append((path, number, f"{old}: " + ("no longer public" if new == "internal" else f"use {new}")))
                    return old

                if kotlin and (m := star.match(line)):
                    manual.append((path, number, f"{m.group(1)}.*: {left[m.group(1)]} names left this package; import what you use"))
                line = name.sub(rename, line)
                if not kotlin:
                    line = coordinate.sub(lambda m: artifacts[m.group(1)], line)
                out.append(line)
            result = "\n".join(out)
            if result != text:
                changed = sum(a != b for a, b in zip(out, text.split("\n")))
                edits += changed
                print(f"{path}: {changed} lines")
                if not dry:
                    open(path, "w", encoding="utf-8").write(result)
    for path, number, why in manual:
        print(f"{path}:{number}: by hand: {why}")
    print(f"{edits} lines {'would change' if dry else 'changed'}, {len(manual)} to do by hand")
    return 1 if manual else 0


if __name__ == "__main__":
    args = [a for a in sys.argv[1:] if a != "--dry-run"]
    if len(args) != 1 or not os.path.isdir(args[0]):
        sys.exit(__doc__)
    sys.exit(main(args[0], "--dry-run" in sys.argv))
