#!/usr/bin/env python3
"""Sorts the import block of the given Kotlin files the way ktlint's import-ordering wants it: lexicographic, `java`,
`javax`, `kotlin` last, aliases after those. For the source sets a Mac's ktlint does not lint (Linux), where the movers'
added imports land at the end of the block.

  sort-imports.py FILE...      (or `--changed BASE`: every .kt that differs from BASE)
"""
import re, subprocess, sys

args = sys.argv[1:]
if args[:1] == ["--changed"]:
    args = [p for p in subprocess.check_output(["git", "diff", "--name-only", "--diff-filter=AMR", args[1], "HEAD"], text=True).split() if p.endswith(".kt")]


def key(line):
    m = re.match(r"import ([\w.`]+(?:\.\*)?)(?: as (\w+))?$", line)
    path, alias = m.group(1), m.group(2)
    root = path.split(".")[0]
    return (bool(alias), {"java": 1, "javax": 2, "kotlin": 3}.get(root, 0), path)


for f in args:
    text = open(f, encoding="utf-8").read()
    lines = text.split("\n")
    idx = [i for i, l in enumerate(lines) if l.startswith("import ")]
    if not idx or idx[-1] - idx[0] + 1 != len(idx):
        continue
    block = lines[idx[0]:idx[-1] + 1]
    new = sorted(dict.fromkeys(block), key=key)
    if new != block:
        lines[idx[0]:idx[-1] + 1] = new
        open(f, "w", encoding="utf-8").write("\n".join(lines))
        print("sorted", f)
