#!/usr/bin/env python3
"""Adds the InternalIoApi opt-in to the files whose compile errors ask for it.

  io-optin.py COMPILER_LOG...   for every file a log names under "needs opt-in" / "seam between socket's own modules", add
                                InternalIoApi::class to its file-level @OptIn (or start one) and import the marker

The marker's message is the one InternalSocketApi has, so the log cannot tell them apart; a file that compiled before the
move and asks now can only mean the new one. Re-runnable: a file that opts in already is left alone.
"""
import re, subprocess, sys

ROOT = subprocess.check_output(["git", "rev-parse", "--show-toplevel"], text=True).strip()
files = set()
for log in sys.argv[1:]:
    for m in re.finditer(r"^e: file://(\S+\.kt):\d+:\d+ (?:.*needs opt-in|This is a seam between socket's own modules)", open(log).read(), re.M):
        files.add(m.group(1))
for f in sorted(files):
    text = open(f, encoding="utf-8").read()
    if re.search(r"InternalIoApi::class", text.split("\npackage ")[0]):
        continue
    m = re.search(r"^@file:OptIn\((.*)\)$", text, re.M)
    if m:
        text = text[:m.end(1)] + ", InternalIoApi::class" + text[m.end(1):]
    else:
        text = "@file:OptIn(InternalIoApi::class)\n\n" + text
    if not re.search(r"^import com\.ditchoom\.io\.InternalIoApi$", text, re.M) and not re.search(r"^package com\.ditchoom\.io$", text, re.M):
        if re.search(r"^import ", text, re.M):
            text = re.sub(r"^(import .*\n)", lambda x: "import com.ditchoom.io.InternalIoApi\n" + x.group(1), text, count=1, flags=re.M)  # sort-imports.py orders it
        else:
            text = re.sub(r"^(package .*\n)", lambda x: x.group(1) + "\nimport com.ditchoom.io.InternalIoApi\n", text, count=1, flags=re.M)
    open(f, "w", encoding="utf-8").write(text)
    subprocess.check_call([sys.executable, __file__.replace("io-optin.py", "sort-imports.py"), f])
    print("opted in:", f.replace(ROOT + "/", ""))
