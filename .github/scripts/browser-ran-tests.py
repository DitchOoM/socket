#!/usr/bin/env python3
"""A browser test task that ran no test, in a module that has tests, is red.

    browser-ran-tests.py --root DIR TASK...        TASK is `:module:jsBrowserTest` or `:module:wasmJsBrowserTest`

A Karma run whose bundle held nothing (a filter that took every class, a source set that did not compile in, a runner that
started and found no suite) ends green with no test line. For each TASK this counts the `<testcase` elements of
DIR/<module>/build/test-results/<task name>/*.xml and fails when there are none although the module declares a test
(`@Test` under src/commonTest, or src/jsTest / src/jsNodeOnlyTest for JS and src/wasmJsTest for Wasm). A module with no test of
its own is left out. Exit 1 on the first run of a module that is red; every one is listed.
"""
import argparse
import glob
import os
import re
import sys


def sources(root, module, task):
    parts = ["commonTest", "wasmJsTest"] if task.startswith("wasmJs") else ["commonTest", "jsTest"]
    return [os.path.join(root, module, "src", p) for p in parts]


def declares_a_test(dirs):
    for d in dirs:
        for dirpath, _, names in os.walk(d):
            for name in names:
                if name.endswith(".kt"):
                    with open(os.path.join(dirpath, name), errors="replace") as f:
                        if re.search(r"^\s*@Test\b", f.read(), re.MULTILINE):
                            return True
    return False


def tests_run(root, module, task):
    count = 0
    for xml in glob.glob(os.path.join(root, module, "build", "test-results", task, "*.xml")):
        with open(xml, errors="replace") as f:
            count += len(re.findall(r"<testcase\b", f.read()))
    return count


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--root", default=".")
    ap.add_argument("tasks", nargs="+")
    args = ap.parse_args()
    red = []
    for spec in args.tasks:
        m = re.fullmatch(r":([A-Za-z0-9_.-]+):((?:js|wasmJs)BrowserTest)", spec)
        if not m:
            print(f"browser-ran-tests: '{spec}' is not :module:jsBrowserTest or :module:wasmJsBrowserTest", file=sys.stderr)
            return 2
        module, task = m.groups()
        if not declares_a_test(sources(args.root, module, task)):
            continue
        n = tests_run(args.root, module, task)
        print(f"{spec}: {n} tests")
        if n == 0:
            red.append(spec)
    for spec in red:
        print(f"::error::{spec} ran 0 tests although its module declares tests (a filter, a source set or the runner took them all)")
    return 1 if red else 0


if __name__ == "__main__":
    sys.exit(main())
