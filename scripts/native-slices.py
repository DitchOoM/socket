#!/usr/bin/env python3
"""The --ktest_filter of one slice of the :quic-quiche test binary, and the proof that the slices together are the whole binary.

    native-slices.py filter <1|2|3>      the filter to pass as --ktest_filter (measurement tests left out, as scripts/measure-test-filter.sh)
    native-slices.py verify <test.kexe>  lists the binary's tests (--ktest_list_tests) and fails unless each one is in exactly one slice,
                                         and each measurement test in none. Prints the count of each slice.
    native-slices.py check <names.txt>   the same on a file of `Class.test` names, one per line (for the unit test)

Slices 1 and 2 are the lists of quic-quiche/test-slices.txt; slice 3 is everything else, so a class added later lands in slice 3.
The match is --ktest_filter's own: `*` is any text, a test runs when it matches a positive pattern and no negative one.
"""
import os
import re
import subprocess
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))


def slices():
    out, cur = {1: [], 2: []}, None
    for line in open(os.path.join(ROOT, "quic-quiche", "test-slices.txt")):
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        m = re.fullmatch(r"slice ([12])", line)
        if m:
            cur = int(m[1])
        elif cur is None:
            sys.exit("test-slices.txt: a pattern before the first `slice`")
        else:
            out[cur].append(line)
    if not out[1] or not out[2]:
        sys.exit("test-slices.txt: slice 1 and slice 2 need patterns")
    return out


def measure():
    return [l.strip() + ".*" for l in open(os.path.join(ROOT, "quic-quiche", "measure-test-classes.txt")) if l.strip()]


def filt(n):
    s, m = slices(), measure()
    if n == 3:
        return "*-" + ":".join(s[1] + s[2] + m)
    return ":".join(s[n]) + "-" + ":".join(m)


def matches(pattern, name):
    return re.fullmatch(".*".join(re.escape(p) for p in pattern.split("*")), name) is not None


def runs(flt, name):
    pos, _, neg = flt.partition("-")
    return any(matches(p, name) for p in pos.split(":")) and not any(matches(p, name) for p in neg.split(":") if p)


def prove(names):
    f, m = {n: filt(n) for n in (1, 2, 3)}, measure()
    count, bad = {1: 0, 2: 0, 3: 0}, []
    for name in names:
        hit = [n for n in (1, 2, 3) if runs(f[n], name)]
        if any(matches(p, name) for p in m):
            if hit:
                bad.append(f"{name}: a measurement test in slice {hit}")
        elif len(hit) != 1:
            bad.append(f"{name}: in slices {hit}")
        else:
            count[hit[0]] += 1
    return count, bad


def listed(kexe):
    out = subprocess.run([kexe, "--ktest_list_tests"], check=True, capture_output=True, text=True).stdout
    names, cls = [], None
    for line in out.splitlines():
        if line.endswith(".") and not line.startswith(" "):
            cls = line
        elif line.startswith("  ") and cls:
            names.append(cls + line.strip())
    return names


def main(argv):
    if len(argv) == 3 and argv[1] == "filter" and argv[2] in ("1", "2", "3"):
        print(filt(int(argv[2])))
        return 0
    if len(argv) == 3 and argv[1] in ("verify", "check"):
        names = listed(argv[2]) if argv[1] == "verify" else [l.strip() for l in open(argv[2]) if l.strip()]
        if not names:
            print("no tests listed", file=sys.stderr)
            return 1
        count, bad = prove(names)
        print(f"{len(names)} tests; slice 1: {count[1]}, slice 2: {count[2]}, slice 3: {count[3]}")
        for b in bad:
            print("::error::" + b, file=sys.stderr)
        return 1 if bad else 0
    print(__doc__, file=sys.stderr)
    return 2


sys.exit(main(sys.argv))
