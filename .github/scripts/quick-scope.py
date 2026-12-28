#!/usr/bin/env python3
"""Decides whether a quick run also needs the Apple ABI check, the two publish jobs, the artifact validation and the consumer projects.

Usage: quick-scope.py < changed-files        one path per line; prints wide=true|false and, on stderr, why
       quick-scope.py --unknown WHY          no list of changed files: prints wide=true

These lanes answer one question: does what we publish still have the shape its users were promised. That can only change with an API dump, a
build definition, the published natives, a consumer project, or Apple code (the Linux ABI job, in every quick run, checks the common, JVM,
Android, JS, Wasm and Linux API against its own dumps, so a forgotten dump of common code is red there). Anything unclear runs them.
"""
import re, sys

RULES = (
    ("an API dump", r"(^|/)api/"),
    ("a build definition", r"\.gradle(\.kts)?$|^gradle/|^gradle\.properties$|^build-logic/|^rust-toolchain\.toml$|^native-toolchains\.properties$"),
    ("a workflow, an action or a CI script", r"^\.github/(workflows|actions|scripts)/(?!tests/)"),
    ("a consumer project", r"^\.ci/"),
    ("published native code", r"^(udp-natives|tcp-natives|quic-quiche-natives)/|/src/(jni|nativeInterop|qnetMain)/|^quic-quiche/(cargo|libs)/"),
    ("Apple code", r"/src/\w*([aA]pple|ios|macos|tvos|watchos|[nN]ative|posix)\w*/|^src/\w*([aA]pple|ios|macos|tvos|watchos|[nN]ative|posix)\w*/"),
    ("resources that ship", r"/src/\w+Main/resources/|^src/\w+Main/resources/"),
    ("a check of the published artifacts", r"^scripts/(LinkCheck|JarModulesCheck|ResourceClashCheck|AarMetadataCheck|BaselineProfileClassesCheck|BaselineProfileApply)\.java$"),
)


def decide(files):
    for what, rx in RULES:
        for f in files:
            if re.search(rx, f) and not re.search(r"/src/\w*Test/", f):
                return True, f"{what} changed ({f})"
    return False, f"none of the {len(files)} changed files can move the published shape"


if __name__ == "__main__":
    if sys.argv[1:2] == ["--unknown"]:
        wide, why = True, " ".join(sys.argv[2:]) or "the changed files are not known"
    else:
        names = [l.strip() for l in sys.stdin if l.strip()]
        # GitHub's compare lists at most 300 files: a full list may be a cut one.
        wide, why = (True, "no changed file was listed") if not names else (True, "300 or more files changed") if len(names) >= 300 else decide(names)
    print("wide=" + ("true" if wide else "false"))
    print("why=" + why)
