#!/usr/bin/env python3
"""QUIC step S2 (the test safety net): moves the virtual-time and pure-unit QUIC tests, and the helpers they stand on, from
quic-quiche's jvmTest to coreTest, which the JVM, Android (staged), macOS, iOS simulator and Linux test compilations all
compile. Rows: scripts/reorg/quic-shared-tests.tsv (kind, path under quic-quiche/src/jvmTest/kotlin, @Test methods).

  python3 scripts/reorg/quic-shared-tests.py          # git mv every row not yet moved; drop moved rows from the Android staging list
  python3 scripts/reorg/quic-shared-tests.py --check  # list rows whose source or target is missing

Re-runnable: a row whose target exists and source does not is skipped. The hand fixes (what does not compile off the JVM) are
separate commits, so re-applying this on a newer base is the move alone, then the same fixes.
"""
import os, re, subprocess, sys

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
SRC = os.path.join(ROOT, "quic-quiche", "src")
GRADLE = os.path.join(ROOT, "quic-quiche", "build.gradle.kts")
CORE_PREFIX = "com/ditchoom/quic/quiche/core/"


def rows():
    out = []
    for line in open(os.path.join(os.path.dirname(os.path.abspath(__file__)), "quic-shared-tests.tsv")):
        if line.startswith("#") or not line.strip():
            continue
        kind, path, n = line.rstrip("\n").split("\t")
        out.append((kind, path, int(n)))
    return out


def main():
    check = "--check" in sys.argv
    moved = []
    for kind, path, _ in rows():
        src = os.path.join(SRC, "jvmTest", "kotlin", path)
        dst = os.path.join(SRC, "coreTest", "kotlin", path)
        if not os.path.exists(src):
            if not os.path.exists(dst):
                print("MISSING", path)
            continue
        if check:
            print("pending", path)
            continue
        os.makedirs(os.path.dirname(dst), exist_ok=True)
        subprocess.check_call(["git", "mv", src, dst], cwd=ROOT)
        moved.append(path)
    if check:
        return
    # The Android staging task lists, file by file, the jvmTest core sources it copies; coreTest is copied whole, so a moved
    # file must leave the list (a file named twice is a duplicate).
    text = open(GRADLE).read()
    names = {p[len(CORE_PREFIX):] for _, p, _ in rows() if p.startswith(CORE_PREFIX)}
    out, dropped = [], 0
    for line in text.split("\n"):
        m = re.match(r'^\s*"([\w/.]+\.kt)",\s*$', line)
        if m and m.group(1) in names:
            dropped += 1
            continue
        out.append(line)
    open(GRADLE, "w").write("\n".join(out))
    print(f"moved {len(moved)} files; dropped {dropped} names from stageCoreAndroidTests")


if __name__ == "__main__":
    main()
