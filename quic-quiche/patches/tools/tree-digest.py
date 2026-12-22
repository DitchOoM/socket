#!/usr/bin/env python3
"""Digest of a patched quiche tree: one SHA-256 over every file's path, executable bit and bytes.

Skips .git, target/ and the build's own stamp (.socket-patch-digest), which names the patch set and so
differs by design. Two trees with the same digest are byte for byte the same source, so the same libraries.

  tree-digest.py <dir>            prints the digest
  tree-digest.py <dir> --list     prints one line per file (mode, sha256, path), then the digest
"""
import hashlib
import os
import sys

SKIP_DIRS = {".git", "target"}
SKIP_FILES = {".socket-patch-digest"}


def main() -> None:
    root = sys.argv[1]
    listing = "--list" in sys.argv[2:]
    total = hashlib.sha256()
    for dirpath, dirnames, filenames in os.walk(root):
        dirnames[:] = sorted(d for d in dirnames if d not in SKIP_DIRS)
        for name in sorted(filenames):
            if name in SKIP_FILES:
                continue
            path = os.path.join(dirpath, name)
            rel = os.path.relpath(path, root)
            if os.path.islink(path):
                data = b"link:" + os.readlink(path).encode()
                mode = "l"
            else:
                with open(path, "rb") as f:
                    data = f.read()
                mode = "x" if os.stat(path).st_mode & 0o111 else "-"
            h = hashlib.sha256(data).hexdigest()
            total.update(f"{mode} {h} {rel}\n".encode())
            if listing:
                print(mode, h, rel)
    print(total.hexdigest())


main()
