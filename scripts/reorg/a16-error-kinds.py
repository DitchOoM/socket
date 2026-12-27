#!/usr/bin/env python3
"""alpha16: one `kind` on every failure, where a failure had three facts or a branch.

  scripts/reorg/a16-error-kinds.py            # in the root of the repository

What it does, each step only where the old form still stands, so it can run again on a merged tree:

1. A failure with the three facts `state`, `cause` and `retry` gets the one line `override val kind`, from a16-error-kinds.tsv. One that is in
   no row is reported and left alone: give it a row.
2. The words of the old model in the rest of the Kotlin: the printed paths `Failure/Unavailable/` and `Failure/Rejected/`, and the values of
   the old advice in the tests.
3. The first form of the kinds, where some were an object and some a type (`kind == FailureKind.Offline` beside `is FailureKind.Declined`): in a
   `when` and in a comparison it is the type with `is`, everywhere else the value in small letters. In Kotlin and in the documents.

What it cannot do is said by the compiler: a failure that was `: Unavailable` or `: Rejected` has no kind yet, and is written by hand.
"""

import re
import subprocess
import sys
from pathlib import Path

HERE = Path(__file__).parent
ROWS = {}
for line in (HERE / "a16-error-kinds.tsv").read_text().splitlines():
    if line and not line.startswith("#"):
        name, kind = line.split("\t")
        ROWS[name] = kind[2:] if kind.startswith("= ") else "FailureKind." + kind

TYPE = re.compile(r"^( *)(?:(?:public|internal|private|sealed|data|abstract|open) )*(?:class|object|interface) (\w+)")
FIRST = re.compile(r"^( *)override val state: FailureFacts\.State\b")
WORD = re.compile(
    r"(?P<compared>(?P<not>!)?={1,3} *)?(?P<before>\bis +|\bas\?? +|(?<!\?): *|[<\[`])?FailureKind\.(?P<kind>[A-Z]\w*)(?:\.(?P<finer>LoginNeeded|ForGood|Unstated)\b)?"
)
ASKED = re.compile(r"(?:,\s*(?:is )?FailureKind[\w.]*)*,?\s*->")
# What tells of the first form on purpose.
TELLS = {"FailureKind.kt", "FailureKindGrowsTest.kt"}
FENCED = re.compile(r"```.*?```", re.S)
PATHS = [("Failure/Unavailable/", "Failure/"), ("Failure/Rejected/", "Failure/")]


def names(lines, at, indent):
    """The class around line [at], whose members are indented by [indent], and the group around that."""
    found = []
    for line in reversed(lines[:at]):
        m = TYPE.match(line)
        if m and len(m[1]) < indent:
            found.append(m[2])
            indent = len(m[1])
    return found + [""]


def kinds(path, text):
    """The three facts of each failure in [text] as its kind."""
    lines, out, at, missing = text.split("\n"), [], 0, []
    while at < len(lines):
        m = FIRST.match(lines[at])
        if not m:
            out.append(lines[at])
            at += 1
            continue
        indent = len(m[1])
        end = at
        while not (lines[end].strip() and len(lines[end]) - len(lines[end].lstrip()) < indent):
            end += 1
        body = lines[at:end]
        rest = next((i for i, l in enumerate(body) if l.startswith(" " * indent + "override fun")), len(body))
        while rest > 0 and not body[rest - 1].strip():
            rest -= 1
        owner, group = names(lines, at, indent)[:2]
        row = ROWS.get(f"{group}.{owner}") or ROWS.get(f".{owner}")
        if row is None:
            missing.append(f"{path}: {group}.{owner} has three facts and no row")
            out += body
        else:
            out.append(" " * indent + f"override val kind: FailureKind get() = {row}")
            out += body[rest:]
        at = end
    return "\n".join(out), missing


def words(text):
    """[text] with every kind asked as a type and given as a value."""

    def word(m):
        kind, finer = m["kind"], m["finer"]
        compared = m["compared"] and m["compared"].strip() != "="
        if m["before"]:
            return m[0]
        typed = f"FailureKind.{kind}" + (".LoginNeeded" if finer == "LoginNeeded" else "")
        if compared:
            return ("!is " if m["not"] else "is ") + typed
        if ASKED.match(text, m.end()):
            return "is " + typed
        value = "loginNeeded" if finer == "LoginNeeded" else kind[0].lower() + kind[1:]
        return (m["compared"] or "") + "FailureKind." + value

    return WORD.sub(word, text)


def imports(text):
    """[text] with the imports it needs and without the ones nobody uses."""
    head = [l for l in text.split("\n") if l.startswith("import ")]
    if not head:
        return text
    body = "\n".join(l for l in text.split("\n") if not l.startswith("import "))
    keep = set(head)
    for name in ("FailureFacts", "Rejected", "Unavailable"):
        if not re.search(rf"\b{name}\b", re.sub(r"/\*.*?\*/", "", body, flags=re.S)):
            keep.discard(f"import com.ditchoom.outcome.{name}")
    for name in ("Cause", "Retry", "State"):
        if not re.search(rf"(?<!\.)\b{name}\.", re.sub(r"/\*.*?\*/", "", body, flags=re.S)):
            keep.discard(f"import com.ditchoom.outcome.FailureFacts.{name}")
    if "FailureKind" in body and "package com.ditchoom.outcome\n" not in text:
        keep.add("import com.ditchoom.outcome.FailureKind")
    first = text.index(head[0])
    last = text.index(head[-1]) + len(head[-1])
    return text[:first] + "\n".join(sorted(keep)) + text[last:]


def main():
    problems = []
    for name in subprocess.check_output(["git", "ls-files", "*.kt", "docs/*.md"], text=True).split():
        path = Path(name)
        if not path.exists():
            continue
        old = path.read_text()
        text = first = old if path.name in TELLS else FENCED.sub(lambda m: words(m[0]), old) if path.suffix == ".md" else words(old)
        if path.suffix == ".kt":
            for a, b in PATHS:
                text = text.replace(a, b)
            text, missing = kinds(path, text)
            problems += missing
        if text != first:
            text = imports(text)
        if text != old:
            path.write_text(text)
            print(path)
    print("\n".join(problems), file=sys.stderr)
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())
