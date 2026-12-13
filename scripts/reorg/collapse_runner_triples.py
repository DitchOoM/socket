#!/usr/bin/env python3
"""Collapse per-platform test wrappers that differ only in their coroutine runner into ONE commonTest class.

Re-runnable: skips a class whose common file exists. For each (module, ClassName) it takes the commonJvmTest copy,
rewrites `runBlocking(Dispatchers.IO) { withTimeout(..) { .. } }` to the common idiom already used by the module's
commonTest (`runTest { withContext(Dispatchers.Default) { .. } }`: real time, every target, Node returns the Promise),
writes it under commonTest, and `git rm`s the jvm/native/js copies. Run ktlintFormat afterwards.

usage: collapse_runner_triples.py <module> <ClassName>...
"""
import re, subprocess, sys, pathlib

module, classes = sys.argv[1], sys.argv[2:]
src = pathlib.Path(module) / "src"
PLATFORM_SETS = ["commonJvmTest", "jvmTest", "nativeTest", "jsTest", "wasmJsTest", "linuxTest", "appleTest"]
pat = re.compile(r"runBlocking\(Dispatchers\.IO\) \{\n(\s+)(withTimeout\([^\n]*\n)(\s*)\}", re.M)

for cls in classes:
    copies = list(src.glob(f"*/kotlin/**/{cls}.kt"))
    copies = [c for c in copies if c.relative_to(src).parts[0] in PLATFORM_SETS]
    jvm = next(c for c in copies if c.relative_to(src).parts[0] == "commonJvmTest")
    pkgdir = jvm.relative_to(src / "commonJvmTest")
    dest = src / "commonTest" / pkgdir
    if dest.exists():
        print("exists", dest); continue
    t = jvm.read_text()
    t = pat.sub(lambda m: f"runTest(timeout = 3.minutes) {{\n{m.group(1)}withContext(Dispatchers.Default) {{\n{m.group(1)}{m.group(2)}{m.group(1)}}}\n{m.group(3)}}}", t)
    t = t.replace("import kotlinx.coroutines.runBlocking\n", "import kotlinx.coroutines.test.runTest\n")
    t = t.replace("import kotlinx.coroutines.withTimeout\n", "import kotlinx.coroutines.withContext\nimport kotlinx.coroutines.withTimeout\n")
    t = t.replace("import kotlin.test.Test\n", "import kotlin.test.Test\nimport kotlin.time.Duration.Companion.minutes\n")
    t = t.replace("on real JVM/Android NIO sockets", "on the real sockets of every platform")
    t = t.replace("only the runner is\n * per-platform", "the runner is common")
    dest.parent.mkdir(parents=True, exist_ok=True)
    dest.write_text(t)
    subprocess.check_call(["git", "add", str(dest)])
    for c in copies:
        subprocess.check_call(["git", "rm", "-q", str(c)])
    print("collapsed", cls, "->", dest, "removed", len(copies))
