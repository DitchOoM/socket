#!/usr/bin/env python3
"""G2: a published quiche library has no entropy pin for the dynamic loader to find.

Loads each library the way a process would (dlopen) and looks its symbols up (dlsym). The lookup of
`quiche_version` must succeed, which proves the library loaded and that a lookup here can find an export;
the lookups of the simulation library's exports must all fail.

Fails closed: a library that does not exist or does not load, or whose `quiche_version` is not found,
exits non-zero, and so does a run given no library.

  release-entropy-lookup.py <libquiche.so|libquiche.dylib|quiche_jni.dll>...
"""
import ctypes
import os
import sys

MUST_RESOLVE = "quiche_version"
MUST_NOT_RESOLVE = [
    "quiche_set_thread_random_state",
    "quiche_clear_thread_random_state",
    "socket_quiche_sim_build",
    "RAND_reset_for_fuzzing",
]


def resolves(library, name):
    try:
        getattr(library, name)
        return True
    except AttributeError:
        return False


def check(path):
    failures = []
    if not os.path.isfile(path):
        return ["%s: does not exist" % path]
    try:
        library = ctypes.CDLL(os.path.abspath(path))
    except OSError as e:
        return ["%s: does not load, so nothing was looked up: %s" % (path, e)]
    if not resolves(library, MUST_RESOLVE):
        failures.append("%s: %s is not found, so this lookup proves nothing" % (path, MUST_RESOLVE))
    for name in MUST_NOT_RESOLVE:
        if resolves(library, name):
            failures.append("G2 %s: a lookup of %s succeeds" % (path, name))
    return failures


def main(argv):
    if len(argv) < 2:
        print("usage: release-entropy-lookup.py <library>...", file=sys.stderr)
        return 2
    failures = []
    for path in argv[1:]:
        found = check(path)
        failures.extend(found)
        if not found:
            print("ok   %s: %s resolves, no entropy pin does" % (path, MUST_RESOLVE))
    for failure in failures:
        print("FAIL: " + failure)
    print("release-entropy-lookup: %d libraries, %d failures" % (len(argv) - 1, len(failures)))
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
