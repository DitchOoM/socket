#!/usr/bin/env python3
"""Fail a lane whose failed JVM test left no evidence.

Every failed test of a JVM test task writes a bundle under <module>/build/core-flight/<TestClass>/<method>.* (testkit's
FailureEvidenceListener, on every module with JVM tests; quic-quiche lists a listener of its own): the failure and its stack, every thread's stack, the
coroutines alive, and the facts the test's layers told. This reads the JUnit XML each test task wrote and the bundle
directory beside it, and reports every failed test with no bundle as an evidence gap, as a GitHub annotation, and exits 1.

    evidence-gap.py [--root DIR] [--tasks REGEX]

--root   the repository checkout (default: the current directory); every <module>/build/test-results/<task>/TEST-*.xml
         under it is read.
--tasks  the test tasks whose results are read (default: the JVM tasks and the Kotlin/JS, wasm and Kotlin/Native tasks, whose
         bundles the build's Gradle-side listener writes).

A bundle is any file named <method>.<something> in <module>/build/core-flight/<TestClass>/, or a line of that module's
manifest.jsonl for <TestClass>.<method> that names a file. Exit 0: every failed test has one (or none failed).
"""
import argparse
import json
import os
import re
import sys
import xml.etree.ElementTree as ET

JVM_TASKS = (
    r"^(jvm\w*|lincheckTest|coreAllocationTest|timingSensitiveTest|mainThreadSafetyTest|retainedMemoryTest|pendingTest|"
    r"http3AllocationTest)$"
)
# Kotlin/JS, wasm and Kotlin/Native tasks run by Gradle: the build's own listener (OffJvmFailureBundles in build.gradle.kts) writes their bundle.
OFF_JVM_TASKS = r"^(js\w*Test|wasmJs\w*Test|(macos|ios|tvos|watchos|linux|mingw)\w*Test)$"
ALL_TASKS = JVM_TASKS[:-1] + "|" + OFF_JVM_TASKS[1:]


def method_of(name):
    """A testcase name as the listener files it: without a parameter list or a [jvm] suffix."""
    name = re.sub(r"\[[^\]]*\]$", "", name)
    return re.sub(r"\(.*\)$", "", name)


def failed_cases(xml_path):
    try:
        root = ET.parse(xml_path).getroot()
    except ET.ParseError as e:
        return [("unreadable", xml_path, f"the result file does not parse: {e}")]
    out = []
    for case in root.iter("testcase"):
        if case.find("failure") is not None or case.find("error") is not None:
            out.append((case.get("classname", ""), case.get("name", ""), ""))
    return out


def has_bundle(module_dir, classname, name):
    simple = classname.rsplit(".", 1)[-1]
    method = method_of(name)
    flight = os.path.join(module_dir, "build", "core-flight")
    directory = os.path.join(flight, simple)
    if os.path.isdir(directory):
        prefix = method + "."
        if any(f.startswith(prefix) for f in os.listdir(directory)):
            return True
    manifest = os.path.join(flight, "manifest.jsonl")
    if os.path.isfile(manifest):
        with open(manifest, encoding="utf-8", errors="replace") as fh:
            for line in fh:
                try:
                    entry = json.loads(line)
                except ValueError:
                    continue
                if entry.get("test") == f"{simple}.{method}" and entry.get("files"):
                    return True
    return False


def unnamed_note(module_dir):
    """Why a bundle may be missing though a test wrote one: files kept under core-flight/unnamed/ belong to a test the listener
    never named, so the test ran off the JUnit Platform (or the module lists no listener); it names no test to match."""
    unnamed = os.path.join(module_dir, "build", "core-flight", "unnamed")
    if os.path.isdir(unnamed) and os.listdir(unnamed):
        return (
            "no bundle under build/core-flight named for this test, but build/core-flight/unnamed/ holds one that was written for "
            "a test the listener did not name: the test task runs off the JUnit Platform, or the module lists no listener"
        )
    return "no bundle under build/core-flight"


def main(argv):
    ap = argparse.ArgumentParser()
    ap.add_argument("--root", default=".")
    ap.add_argument("--tasks", default=ALL_TASKS)
    args = ap.parse_args(argv)
    tasks = re.compile(args.tasks)
    root = os.path.abspath(args.root)
    failed = 0
    gaps = []
    for dirpath, _dirs, files in os.walk(root):
        if os.sep + "node_modules" in dirpath or os.sep + ".git" in dirpath:
            continue
        parts = dirpath.split(os.sep)
        if len(parts) < 3 or parts[-2] != "test-results" or parts[-3] != "build":
            continue
        if not tasks.match(parts[-1]):
            continue
        module_dir = os.sep.join(parts[:-3])
        for f in files:
            if not (f.startswith("TEST-") and f.endswith(".xml")):
                continue
            for classname, name, note in failed_cases(os.path.join(dirpath, f)):
                failed += 1
                if note:
                    gaps.append((os.path.relpath(module_dir, root), classname, name, note))
                elif not has_bundle(module_dir, classname, name):
                    gaps.append((os.path.relpath(module_dir, root), classname, name, unnamed_note(module_dir)))
    if not gaps:
        print(f"evidence gap check: {failed} failed test(s), every one has a bundle")
        return 0
    for module, classname, name, why in sorted(gaps):
        print(f"::error title=Evidence gap::{classname}.{name} ({module}) failed with no evidence: {why}")
    print(
        f"evidence gap check: {len(gaps)} of {failed} failed test(s) left no bundle. A failed test must write its failure, its threads and "
        "its layers' facts under <module>/build/core-flight (TESTING_STRATEGY.md section 12); a module without the listener "
        "(META-INF/services/org.junit.platform.launcher.TestExecutionListener) leaves none."
    )
    return 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
