#!/usr/bin/env python3
"""O1: every public sealed-variant `data class` (rule K's findings) becomes a `@Value class`.

Usage: python3 scripts/reorg/o1-value-classes.py [repository root]   (run from the root; needs `java`)

For each `K: data class X` finding of `java scripts/CoreDefaultsCheck.java --rules=all .`: drops the `data` modifier, puts `@Value`
(com.ditchoom.outcome.Value, which Poko turns into equals, hashCode and toString) on its own line above the declaration, drops a
`@ConsistentCopyVisibility` / `@ExposedCopyVisibility` line (a data class's, meaningless without `copy`) and adds the import.
Import ORDER is left to `./gradlew ktlintFormat`. Prints the count per module. Idempotent: a converted class is no longer a finding.
"""
import re
import subprocess
import sys
from collections import defaultdict

root = sys.argv[1] if len(sys.argv) > 1 else "."
run = subprocess.run(["java", "scripts/CoreDefaultsCheck.java", "--rules=all", root], capture_output=True, text=True, cwd=root)
findings = defaultdict(list)
for line in (run.stdout + run.stderr).splitlines():
    m = re.match(r"^(\S+\.kt):(\d+): K: (.*)$", line)
    if m and "data class" in m.group(3):
        findings[m.group(1)].append(int(m.group(2)))

IMPORT = "import com.ditchoom.outcome.Value"
per_module = defaultdict(int)
for path, lines in sorted(findings.items()):
    with open(f"{root}/{path}") as f:
        src = f.read().split("\n")
    # bottom-up so inserted lines do not move the findings still to do
    for ln in sorted(lines, reverse=True):
        i = ln - 1
        text = src[i]
        if not re.search(r"\bdata\s+class\b", text):
            print(f"SKIP {path}:{ln}: no `data class` on the line: {text.strip()}")
            continue
        indent = re.match(r"\s*", text).group(0)
        src[i] = re.sub(r"\bdata\s+class\b", "class", text, count=1)
        # a copy-visibility annotation directly above belongs to `data`: drop it
        j = i - 1
        while j >= 0 and src[j].strip().startswith("@"):
            if re.match(r"\s*@(ConsistentCopyVisibility|ExposedCopyVisibility)\s*$", src[j]):
                del src[j]
                i -= 1
            j -= 1
        src.insert(i, f"{indent}@Value")
        per_module[path.split("/")[0]] += 1
    body = "\n".join(src)
    if IMPORT not in body and not re.search(r"^package com\.ditchoom\.outcome\s*$", body, re.M):
        # after the last import, else after the package line
        idx = [k for k, l in enumerate(src) if l.startswith("import ")]
        if idx:
            src.insert(idx[-1] + 1, IMPORT)
        else:
            k = next(k for k, l in enumerate(src) if l.startswith("package "))
            src[k + 1 : k + 1] = ["", IMPORT]
    with open(f"{root}/{path}", "w") as f:
        f.write("\n".join(src))
total = sum(per_module.values())
for m, c in sorted(per_module.items(), key=lambda kv: -kv[1]):
    print(f"{c:5d}  {m}")
print(f"{total:5d}  total in {len(findings)} files")
