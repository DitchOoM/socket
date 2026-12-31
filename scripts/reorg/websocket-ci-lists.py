#!/usr/bin/env python3
"""Puts :websocket beside :http1 in the CI task lists that name :http1's test tasks (jvm, node, native, simulator).

Not added: the wasm and browser tasks (:websocket has no wasm target, and its browser tests need a Chrome that only the Karma lane has).
Run once; a second run changes nothing.
"""
import re
import sys

TASKS = ["jvmTestClasses", "jvmTest", "jsNodeTest", "linuxX64Test", "linuxArm64Test", "iosSimulatorArm64Test", "linkDebugTestIosSimulatorArm64"]
pattern = re.compile(r"(-x )?:http1:(" + "|".join(TASKS) + r")(?![A-Za-z0-9])")
for path in sys.argv[1:]:
    text = open(path).read()

    def add(m):
        x, task = m[1] or "", m[2]
        after = text[m.end():m.end() + 80]
        if f":websocket:{task}" in after.split("\n")[0][:80]:
            return m[0]
        return f"{m[0]} {x}:websocket:{task}"

    new = pattern.sub(add, text)
    if new != text:
        open(path, "w").write(new)
        print(path, "updated")
