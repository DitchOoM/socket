#!/usr/bin/env python3
"""Moves `Unfinished` and `UnfinishedWhy` from package com.ditchoom.transport to com.ditchoom.sansio (clean break, no alias).

Rewrites the package line of sans-io's Unfinished.kt, every `import com.ditchoom.transport.<Name>` for exactly those names,
and adds the import where a file of package com.ditchoom.transport itself used them without one. Run from anywhere in the repo.
"""
import re, subprocess, os
ROOT = subprocess.check_output(["git", "rev-parse", "--show-toplevel"], text=True).strip()
NAMES = ["Unfinished", "UnfinishedWhy"]
OLD, NEW = "com.ditchoom.transport", "com.ditchoom.sansio"
DECL = "sans-io/src/commonMain/kotlin/com/ditchoom/sansio/Unfinished.kt"
imp = re.compile(r"^import com\.ditchoom\.transport\.(Unfinished(?:Why)?)((?:\.[\w.]+)?(?: as \w+)?)$", re.M)
n = 0
for p in subprocess.check_output(["git", "ls-files", "*.kt"], cwd=ROOT, text=True).split("\n"):
    if not p:
        continue
    f = os.path.join(ROOT, p)
    t = open(f, encoding="utf-8").read()
    o = t
    if p == DECL:
        t = re.sub(r"^// The package stays.*?\n(?://.*\n)*\n", "", t, flags=re.M)
        t = t.replace(f"package {OLD}\n", f"package {NEW}\n")
        t = t.replace("import com.ditchoom.sansio.ExperimentalSansIoApi\nimport com.ditchoom.sansio.FactWriter\nimport com.ditchoom.sansio.Where\n", "")
    else:
        t = imp.sub(lambda m: f"import {NEW}.{m.group(1)}{m.group(2)}", t)
        if re.search(rf"^package {re.escape(OLD)}$", t, re.M):
            body = re.sub(r"^(import|package) .*$", "", t, flags=re.M)
            need = [x for x in NAMES if re.search(rf"\b{x}\b", body) and f"import {NEW}.{x}\n" not in t]
            if need:
                add = "".join(f"import {NEW}.{x}\n" for x in need)
                t = re.sub(r"^(package .*\n\n?)", lambda m: m.group(1) + add, t, count=1, flags=re.M)
    if t != o:
        open(f, "w", encoding="utf-8").write(t)
        n += 1
print(n, "files rewritten")
