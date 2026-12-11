#!/usr/bin/env python3
"""Counts test classes and @Test methods per module and test source set, and lists the platform-only classes
that look movable to commonTest (owner rule: common unless leaf transport / platform optimisation / measured perf win).

  python3 scripts/count-test-homes.py [--candidates] [module ...]

A class counts when its file holds an @Test; methods are @Test annotations. Candidates exclude sets and files that are
legitimately platform: lincheck, alloc*, sim, sharedJvm*, androidInstrumented, interop, and files naming JVM/native-only APIs.
"""
import os, re, sys, glob, collections

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
TEST = re.compile(r"^\s*@(?:kotlin\.test\.)?Test\b", re.M)
CLASS = re.compile(r"^\s*(?:abstract |open |internal |private |final )*class\s+\w+", re.M)
PLATFORM_SET = re.compile(r"lincheck|alloc|sim|sharedJvm|androidInstrumented|interop|timing|bench|stress|soak", re.I)
PLATFORM_API = re.compile(
    r"java\.|javax\.|android\.|kotlinx\.cinterop|platform\.(posix|darwin|Foundation)|kotlin\.native\.|org\.junit|org\.openjdk|"
    r"jdk\.|sun\.|@JvmStatic|@JvmField|MethodHandle|VarHandle|System\.getProperty|ProcessBuilder|externalVariable|"
    r"org\.w3c|kotlinx\.browser|js\(\"|Lincheck|JFR|Unsafe|ByteArray\.usePinned|memScoped|ProcessHandle|Runtime\.getRuntime", re.I)


def modules():
    out = ["."]
    for d in sorted(os.listdir(ROOT)):
        if os.path.isdir(os.path.join(ROOT, d, "src")) and d not in ("buildSrc",):
            out.append(d)
    return out


def sets(mod):
    base = os.path.join(ROOT, mod, "src") if mod != "." else os.path.join(ROOT, "src")
    if not os.path.isdir(base):
        return {}
    return {s: os.path.join(base, s) for s in sorted(os.listdir(base)) if re.search(r"[tT]est|Test$", s) and os.path.isdir(os.path.join(base, s))}


def scan(path):
    res = []
    for f in glob.glob(path + "/**/*.kt", recursive=True):
        s = open(f, encoding="utf-8", errors="replace").read()
        n = len(TEST.findall(s))
        if n:
            res.append((f, n, s))
    return res


def main():
    args = [a for a in sys.argv[1:] if not a.startswith("--")]
    cand = "--candidates" in sys.argv
    want = [m for m in modules() if not args or m in args or any(m.startswith(a.rstrip("*")) and a.endswith("*") for a in args)]
    cands = []
    for mod in want:
        rows = []
        for name, p in sets(mod).items():
            r = scan(p)
            if not r:
                continue
            rows.append((name, len(r), sum(n for _, n, _ in r)))
            if name != "commonTest" and not PLATFORM_SET.search(name):
                for f, n, s in r:
                    if not PLATFORM_API.search(s):
                        cands.append((mod, name, os.path.relpath(f, ROOT), n))
        if rows:
            print(f"== {mod if mod != '.' else 'root (transport)'}")
            for name, c, m in rows:
                print(f"   {name:34s} classes {c:4d}  methods {m:5d}")
    if cand:
        print("\nPlatform-only test files with no platform API in sight (candidates for commonTest):")
        by = collections.Counter((m, s) for m, s, _, _ in cands)
        for (m, s), c in sorted(by.items()):
            print(f"  {m} {s}: {c}")
        for m, s, f, n in cands:
            print(f"    {f} ({n})")


main()
