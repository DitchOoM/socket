#!/usr/bin/env python3
"""Every module's runtime-graph.txt: what a macOS target pulls in, the Linux targets pull in too.

A Mac writes and checks the Apple lines only, and the Linux lines are checked by a job that ends late. A dependency of common code that was
added on a Mac without its Linux lines is told here, in a second and on any machine. The other direction has exceptions (epoll's loop, our
BoringSSL) and is not judged.

Usage: runtime-graph-targets.py [repo root]
"""
import collections
import pathlib
import subprocess
import sys

MAC, LINUX = "macosArm64", ("linuxX64", "linuxArm64")


def missing(text):
    held = collections.defaultdict(set)
    for line in text.splitlines():
        parts = line.split(maxsplit=1)
        if len(parts) == 2 and not line.startswith("#"):
            held[parts[0]].add(parts[1].strip())
    lines = []
    for name in sorted(held):
        if not name.startswith(MAC):
            continue
        for target in LINUX:
            other = target + name[len(MAC):]
            if any(held_name.startswith(target) for held_name in held):  # a module without Linux targets owes none
                lines += [f"{other} {what}" for what in sorted(held[name] - held[other])]
    return lines


def main(root):
    listed = subprocess.run(["git", "-C", str(root), "ls-files", "--", "*runtime-graph.txt"], capture_output=True, text=True, check=True).stdout.split()
    found = 0
    for path in listed:
        for line in missing((root / path).read_text()):
            found += 1
            print(f"::error file={path}::{path} lacks the line `{line}`, which its {MAC} target has")
    print(f"runtime-graph-targets: {len(listed)} graphs, {found} lines missing")
    return 1 if found or not listed else 0


if __name__ == "__main__":
    sys.exit(main(pathlib.Path(sys.argv[1] if len(sys.argv) > 1 else ".")))
