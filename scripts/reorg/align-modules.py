#!/usr/bin/env python3
"""Puts a package's files in the module the rename list says owns it: no package is shipped by two jars.

  align-modules.py            move the files of MOVES (git mv, source-set-relative path kept)
  align-modules.py --check    list every main package that more than one module declares (exit 1 if any)

Rename list 2026-12-09, Open 13 and 14 (owner decisions at its end): the SocketAddress family lives in `transport`
(the root module) though it was written in udp; ClientSocket, ServerSocket, TLS, TcpOption and KernelBuffer live in
`tcp`. Only a package line decides, never a file name, so the same command re-applies onto a newer base. The package
lines are already final (rename5.py), so no Kotlin line changes here; what the new module cannot compile is hand work.

A row of BLOCKED is a move the list asks for that cannot be made mechanically: the package says why.
"""
import os, re, subprocess, sys
from collections import defaultdict

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = subprocess.check_output(["git", "rev-parse", "--show-toplevel"], cwd=HERE, text=True).strip()
# (module that has the files today, exact package) -> module that owns the package
MOVES = {("udp", "com.ditchoom.transport"): "."}
# (module, package) -> why it stays: `transport` (root) names these types itself, so `tcp`, which depends on root, cannot own them yet.
BLOCKED = {(".", "com.ditchoom.tcp"): "TransportConfig, SocketNetwork, MemoryLink, PumpLink and the observer events name them"}
# Modules that deliberately share a package with the engine they simulate.
SHARED = {"quic-quiche-sim"}
SRC = re.compile(r"^(?P<module>.*?)/?src/(?P<set>[^/]+)/kotlin/(?P<rest>.*\.kt)$")


def files():
    for p in subprocess.check_output(["git", "ls-files", "*.kt"], cwd=ROOT, text=True).split("\n"):
        m = SRC.match(p)
        if m and os.path.exists(os.path.join(ROOT, p)):
            text = open(os.path.join(ROOT, p), encoding="utf-8").read()
            pk = re.search(r"^package\s+([\w.]+)", text, re.M)
            yield p, (m.group("module") or "."), m.group("set"), (pk.group(1) if pk else "")


def main_set(name):
    return "Test" not in name and name not in ("commonTestSupport", "loopbackShared", "seamFakes", "image")


def move():
    n = 0
    for p, module, sset, pkg in files():
        target = MOVES.get((module, pkg))
        if target is None:
            continue
        if not main_set(sset) and "com.ditchoom.udp" in open(os.path.join(ROOT, p), encoding="utf-8").read():
            continue  # a test of the module's own implementation stays with it (it names classes the new module has not)
        dest = (f"{target}/" if target != "." else "") + p[len(module) + 1 if module != "." else 0:]
        os.makedirs(os.path.dirname(os.path.join(ROOT, dest)), exist_ok=True)
        subprocess.check_call(["git", "mv", p, dest], cwd=ROOT)
        n += 1
    print(f"{n} files moved")


def check():
    owners = defaultdict(set)
    for p, module, sset, pkg in files():
        if main_set(sset) and module not in SHARED and not p.startswith(("scripts/", "benchmarks/", "tools/", "docs/", ".ci/")):
            owners[pkg].add(module)
    split = {pk: ms for pk, ms in owners.items() if len(ms) > 1}
    for pk, ms in sorted(split.items()):
        why = next((w for (m, k), w in BLOCKED.items() if k == pk), "")
        print(f"split: {pk} in {', '.join(sorted(ms))}" + (f"  (blocked: {why})" if why else ""))
    return 1 if split else 0


if __name__ == "__main__":
    if sys.argv[1:] == ["--check"]:
        sys.exit(check())
    move()
