#!/usr/bin/env python3
"""Moves code that uses com.ditchoom:socket 5.0.0-alpha16 (or any later alpha up to alpha21) to the shapes of alpha22, one switchable rewrite at a time.

  migrate-alpha21.py [--dry-run] [--enable A2,A3,C5 | --enable all] [--disable A1] [--skip PATH]... [--list] DIR

Rewrites Kotlin (`.kt`) and the fenced `kotlin` blocks of Markdown (`.md`) and of KDoc in DIR. A rewrite changes code only:
string literals, the prose of comments and types of other libraries are left alone, and a second run changes nothing.
Each rewrite and each report has a name (`--list`). Only A1, the second type parameter of `Outcome`, is on without being asked: it changes no
meaning. The others belong to the later steps of the alpha21 plan and are switched on with `--enable`.

`--dry-run` changes nothing and prints what would change as a diff.

Code of alpha16 is moved in one run: `--enable all` holds the rewrites of alpha17 to alpha20 (A16, A17) and the reports for what text cannot move
(C10, C11) beside those of alpha21 and alpha22 (A15, A18).

Places a person must look at are printed as `file:line: by hand: why` and left as they are; the exit status is then 1.
`--skip PATH` leaves a folder or file (relative to DIR) alone, such as old release notes. Run ktlintFormat after it:
import order and line length change.
"""
import difflib
import os
import re
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import kotlin_alpha21 as k  # noqa: E402
import alpha21_names  # noqa: E402,F401  (registers A2 to A12)
import alpha21_reports  # noqa: E402,F401  (registers the reports)
import alpha21_streams  # noqa: E402,F401  (registers B9, B1 and B10)
import alpha21_opens  # noqa: E402,F401  (registers B4 and B11)
import alpha21_servers  # noqa: E402,F401  (registers A14 and B13)
import alpha21_quic  # noqa: E402,F401  (registers A13, B5 to B8 and B12)
import alpha21_earlier  # noqa: E402,F401  (registers A16 to A18, C10 and C11: what alpha17 to alpha20 and alpha22 changed)

SKIP_DIRS = {".git", ".gradle", ".kotlin", ".idea", "build", "node_modules", ".claude"}


def remap(pending, before, after):
    """The lines of `pending` carried from the text `before` to the text `after`."""
    where = []
    for op, i1, i2, j1, j2 in difflib.SequenceMatcher(None, before, after, autojunk=False).get_opcodes():
        where.append((i1, i2, j1, j2, op))
    out = []
    for line, why in pending:
        i = line - 1
        for i1, i2, j1, j2, op in where:
            if i1 <= i < i2 or (i1 == i2 == i):
                out.append([j1 + min(i - i1, max(j2 - j1 - 1, 0)) + 1, why])
                break
        else:
            out.append([line, why])
    return out


def run(root, enabled, skips, dry):
    steps = k.plan([n for n in enabled if n in k.REWRITES])
    changed_files, edits, manual = 0, 0, []
    for folder, dirs, files in os.walk(root):
        dirs[:] = sorted(d for d in dirs if d not in SKIP_DIRS and os.path.relpath(os.path.join(folder, d), root) not in skips)
        for file in sorted(files):
            if not file.endswith((".kt", ".md", ".kts")):
                continue
            path = os.path.join(folder, file)
            if os.path.relpath(path, root) in skips:
                continue
            try:
                original = open(path, encoding="utf-8").read()
            except UnicodeDecodeError:
                continue
            text = original
            pending = []  # [line, why]: lines of the text as it is after the last step
            for step in steps:
                before = text.split("\n")
                added = []
                text = step(text, path, lambda at, why, text=text, added=added: added.append([text.count("\n", 0, at) + 1, why]))
                pending.extend(added)
                if text != "\n".join(before):
                    pending = remap(pending, before, text.split("\n"))
            for name in enabled:
                check = k.REPORTS.get(name)
                if check:
                    check(text, path, lambda at, why: pending.append([text.count("\n", 0, at) + 1, why]))
            manual.extend((path, line, why) for line, why in pending)
            if text != original:
                before, after = original.split("\n"), text.split("\n")
                diff = difflib.SequenceMatcher(None, before, after, autojunk=False).get_opcodes()
                n = sum(max(i2 - i1, j2 - j1) for op, i1, i2, j1, j2 in diff if op != "equal")
                edits += n
                changed_files += 1
                print(f"{path}: {n} lines")
                if dry:
                    sys.stdout.writelines(difflib.unified_diff(original.splitlines(True), text.splitlines(True), f"a/{os.path.relpath(path, root)}", f"b/{os.path.relpath(path, root)}"))
                    if not text.endswith("\n"):
                        print()
                else:
                    open(path, "w", encoding="utf-8").write(text)
    for path, line, why in sorted(set(manual)):
        print(f"{path}:{line}: by hand: {why}")
    print(f"{edits} lines in {changed_files} files {'would change' if dry else 'changed'}, {len(set(manual))} to do by hand")
    return 1 if manual else 0


def main(argv):
    dry, enabled, skips, root, i = False, ["A1"], set(), None, 0
    while i < len(argv):
        a = argv[i]
        if a == "--dry-run":
            dry = True
        elif a == "--list":
            for name, (_, on, what) in k.REWRITES.items():
                print(f"{name}\t{'on' if on else 'off'}\t{what}")
            for name, what in k.REPORT_ROWS.items():
                print(f"{name}\treport\t{what}")
            return 0
        elif a in ("--enable", "--disable", "--skip"):
            i += 1
            value = argv[i]
            if a == "--skip":
                skips.add(os.path.normpath(value))
            else:
                names = list(k.REWRITES) + list(k.REPORT_ROWS) if value == "all" and a == "--enable" else value.split(",")
                for n in names:
                    if n not in k.REWRITES and n not in k.REPORT_ROWS:
                        sys.exit(f"no rewrite named {n}; see --list")
                    if a == "--enable" and n not in enabled:
                        enabled.append(n)
                    if a == "--disable" and n in enabled:
                        enabled.remove(n)
        elif root is None and not a.startswith("-"):
            root = a
        else:
            sys.exit(__doc__)
        i += 1
    if root is None or not os.path.isdir(root):
        sys.exit(__doc__)
    order = list(k.REWRITES)
    order += list(k.REPORT_ROWS)
    return run(root, sorted(enabled, key=order.index), skips, dry)


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
