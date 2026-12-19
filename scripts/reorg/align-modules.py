#!/usr/bin/env python3
"""Puts a package's files in the module the rename list says owns it: no package is shipped by two jars.

  align-modules.py            move the files of MOVES (git mv, source-set-relative path kept)

The "no package in two modules" check that lived here is the layering plugin's `checkSplitPackages` task now
(build-logic/conventions; `./gradlew checkSplitPackages`, also part of `check`).

Rename list 2026-12-09, Open 13 and 14 (owner decisions at its end): the SocketAddress family lives in `transport`
(the root module) though it was written in udp; ClientSocket, ServerSocket, TLS, TcpOption and KernelBuffer live in
`tcp`. Only a package line decides, never a file name, so the same command re-applies onto a newer base. The package
lines are already final (rename5.py), so no Kotlin line changes here; what the new module cannot compile is hand work.

"""
import os, re, subprocess

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = subprocess.check_output(["git", "rev-parse", "--show-toplevel"], cwd=HERE, text=True).strip()
# (module that has the files today, exact package) -> module that owns the package
MOVES = {("udp", "com.ditchoom.transport"): "."}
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


if __name__ == "__main__":
    move()
