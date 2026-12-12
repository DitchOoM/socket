#!/usr/bin/env python3
"""Opens the internal seams the move cut: a declaration of io that the files left behind in transport (the stream engines
ChunkedReads/ChunkedSends, MemoryLink) name was `internal` to the one module they shared and is now `@InternalIoApi`.

  io-open-seams.py COMPILER_LOG...   read `Cannot access ... it is internal` errors and `exposes` errors from Gradle logs,
                                     patch the declarations they name; prints what it changed (exit 3 when nothing matched)

Only the visibility word changes; no body does. Re-runnable: an already opened declaration is not named again.
"""
import glob, os, re, subprocess, sys

ROOT = subprocess.check_output(["git", "rev-parse", "--show-toplevel"], text=True).strip()
files = [p for p in glob.glob(ROOT + "/io/src/**/*.kt", recursive=True)]
ERR = re.compile(r"^e: file://(\S+?):(\d+):(\d+) (?:Cannot access '(?P<what>[^']+)': it is internal in (?:file|'(?P<owner>[\w.]+)')|'(?P<vis>\w+)' (?:function|property|subclass|typealias|supertype|parameter)? ?exposes .*)", re.M)
ACCESS = re.compile(r"^(?P<kind>class|interface|object|val|var|fun|constructor|typealias|enum class|annotation class|data class|sealed class|sealed interface|fun interface|value class)\s*(?P<rest>.*)$")


def name_of(kind, rest):
    rest = re.sub(r"^<[^>]*>\s*", "", rest)
    if kind == "constructor":
        return None
    m = re.match(r"(?:[\w.<>?, ]+\.)?(\w+)", rest.split(":")[0].split("(")[0].strip())
    return m.group(1) if m else None


def open_decl(kind, name, rest, owner):
    candidates = [f for f in files if (owner is None or re.search(r"/" + owner.split(".")[-1] + r"\.kt$|class " + owner.split(".")[-1] + r"\b", open(f).read()))]
    for f in candidates:
        text = open(f, encoding="utf-8").read()
        if kind == "constructor":
            cls = owner.split(".")[-1]
            m = re.search(r"^(\s*)((?:[\w@]+\s+)*?)internal constructor", text, re.M) if re.search(r"class " + cls + r"\b", text) else None
            pat = re.compile(r"internal constructor")
            if m is None:
                continue
            new = pat.sub("@InternalIoApi constructor", text, count=1)
        else:
            kw = kind.split()[-1]
            pat = re.compile(r"^(\s*(?:@[\w.]+(?:\([^)]*\))?\s+)*(?:[a-z]+\s+)*?)internal\s+((?:[a-z]+\s+)*" + re.escape(kw) + r"\s+(?:<[^>]*>\s*)?(?:[\w.<>?, ]+\.)?`?" + re.escape(name) + r"\b)", re.M)
            if not pat.search(text):
                continue
            new = pat.sub(lambda m: m.group(1) + "@InternalIoApi " + m.group(2), text, count=1)
        if "InternalIoApi" in new and not re.search(r"^import com\.ditchoom\.io\.InternalIoApi$|^package com\.ditchoom\.io$", new, re.M):
            new = re.sub(r"^(package .*\n)", lambda m: m.group(1) + "\nimport com.ditchoom.io.InternalIoApi\n", new, count=1, flags=re.M)
        open(f, "w", encoding="utf-8").write(new)
        return os.path.relpath(f, ROOT)
    return None


done = set()
changed = 0
for log in sys.argv[1:]:
    for m in re.finditer(r"^e: file://\S+ Cannot access '([^']+)': it is internal in (?:file|'([\w.]+)')\.?$", open(log).read(), re.M):
        what, owner = m.group(1), m.group(2)
        k = ACCESS.match(what)
        if not k:
            print("unparsed:", what)
            continue
        kind, rest = k.group("kind"), k.group("rest")
        name = name_of(kind, rest)
        key = (kind, name, owner, rest if kind == "constructor" else "")
        if key in done:
            continue
        done.add(key)
        where = open_decl(kind, name, rest, owner)
        if where:
            changed += 1
            print(f"opened {kind} {name or rest} in {where}")
        else:
            print(f"NOT FOUND: {what} (owner {owner})")
sys.exit(0 if changed else 3)
