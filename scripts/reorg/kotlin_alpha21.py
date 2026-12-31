"""The rewrites of migrate-alpha21.py, on Kotlin source and on the Kotlin blocks of Markdown and KDoc.

Every rewrite reads a *masked view* of the text: the same length, with comments, strings and everything that is not Kotlin
code replaced by spaces (a fenced `kotlin` block of a Markdown page or of a KDoc stays visible). A rewrite finds its places
in the view and edits the real text, so a string, the prose of a comment or a name in another language is never touched.
Every rewrite is safe to run twice: a place already in the new shape is not a place.
"""
import re


def strip(t):
    """`t` with comments and string contents blanked, newlines and offsets kept."""
    out, i, n = [], 0, len(t)
    while i < n:
        if t.startswith("//", i):
            j = t.find("\n", i)
            j = n if j < 0 else j
            out.append(" " * (j - i))
            i = j
        elif t.startswith("/*", i):
            d, j = 1, i + 2
            while j < n and d:
                if t.startswith("/*", j):
                    d, j = d + 1, j + 2
                elif t.startswith("*/", j):
                    d, j = d - 1, j + 2
                else:
                    j += 1
            out.append(re.sub(r"[^\n]", " ", t[i:j]))
            i = j
        elif t.startswith('"""', i):
            j = t.find('"""', i + 3)
            j = n if j < 0 else j + 3
            out.append('"' + re.sub(r"[^\n]", " ", t[i + 1 : j - 1]) + '"')
            i = j
        elif t[i] == '"':
            j = i + 1
            while j < n and t[j] != '"' and t[j] != "\n":
                j += 2 if t[j] == "\\" else 1
            j = min(j + 1, n)
            out.append('"' + " " * (j - i - 2) + '"' if j - i >= 2 else t[i:j])
            i = j
        elif t[i] == "'":
            m = re.match(r"'(\\u[0-9a-fA-F]{4}|\\.|[^'\\\n])'", t[i:])
            if m:
                out.append("' '" + " " * (len(m.group(0)) - 3))
                i += len(m.group(0))
            else:
                out.append(t[i])
                i += 1
        else:
            out.append(t[i])
            i += 1
    return "".join(out)


FENCE = re.compile(r"^([ \t]*(?:\*[ \t]?)?)```(\w*)(.*)$")


def fenced(lines_start, text, kdoc, givens=False):
    """[(start, end)] of the code lines of each fenced `kotlin` block that is compiled (no `skip=`) inside text; with `givens`,
    of the text of the `given="..."` attribute on the fence line instead (the types of what a sample takes as in hand)."""
    spans, at, state, begin = [], 0, "out", 0  # out | code | other
    for line in text.split("\n"):
        m = FENCE.match(line)
        if m:
            if state == "out":
                if m.group(2) == "kotlin" and "skip=" not in m.group(3):
                    state, begin = "code", at + len(line) + 1
                    g = re.search(r'given="([^"]*)"', line)
                    if givens and g:
                        spans.append((at + g.start(1), at + g.end(1)))
                else:
                    state = "other"
            elif state == "code":
                if not givens:
                    spans.append((begin, at))
                state = "out"
            else:
                state = "out"
        at += len(line) + 1
    return spans


def blank(t):
    return re.sub(r"[^\n]", " ", t)


def code_of_block(block, kdoc):
    """A fenced block's lines, without the ` * ` of KDoc, as masked code of the same length."""
    if kdoc:
        block = "\n".join(re.sub(r"^[ \t]*\*?[ \t]?", lambda m: " " * len(m.group(0)), line) for line in block.split("\n"))
    return strip(block)


def view(text, path):
    """The masked view of `text`: Kotlin code only, every other character a space (newlines kept)."""
    if path.endswith(".md"):
        out = list(blank(text))
        for a, b in fenced(0, text, False):
            out[a:b] = code_of_block(text[a:b], False)
        for a, b in fenced(0, text, False, givens=True):
            out[a:b] = text[a:b]
        return "".join(out)
    # .kt: code outside comments and strings, and the fenced blocks inside KDoc
    out = list(strip(text))
    for m in re.finditer(r"/\*\*.*?\*/", text, re.S):
        for a, b in fenced(0, m.group(0), True):
            a, b = a + m.start(), b + m.start()
            out[a:b] = code_of_block(text[a:b], True)
        for a, b in fenced(0, m.group(0), True, givens=True):
            a, b = a + m.start(), b + m.start()
            out[a:b] = text[a:b]
    return "".join(out)


# ---------------------------------------------------------------------------------------------------------------------
# What a rewrite is: `rewrite(text, path, say) -> text`. `say(offset, why)` reports a place a person must look at.

OUTCOME = "com.ditchoom.outcome"
FAILURE_IMPORT = f"{OUTCOME}.Failure"


def generic_end(s, i):
    """(index of the `>` that closes the `<` at s[i], top-level commas) in masked code `s`, or (None, 0) if it is no type."""
    depth, par, commas, j = 0, 0, 0, i
    while j < len(s):
        c = s[j]
        if c == "<":
            depth += 1
        elif c == ">" and s[j - 1] != "-":
            depth -= 1
            if depth == 0:
                return j, commas
        elif c in "([":
            par += 1
        elif c in ")]":
            par -= 1
            if par < 0:
                return None, 0
        elif c == "," and depth == 1 and par == 0:
            commas += 1
        elif c in ";{}":
            return None, 0
        j += 1
    return None, 0


def has_other_failure(text):
    """True when `Failure` in this file may mean another type: imported from elsewhere, or declared here."""
    code = strip(text)
    if re.search(r"^import\s+(?!com\.ditchoom\.outcome\.(?:Failure|\*)\s*$)[\w.]*\.Failure\s*$", code, re.M):
        return True
    return re.search(r"\b(?:class|interface|object|typealias)\s+Failure\b", code) is not None


def with_import(text, imp):
    """`text` with `import imp` added in its place by name, unless it is there, or the file is in the package of the type."""
    if re.search(rf"^import {re.escape(imp)}\s*$", text, re.M) or re.search(rf"^import {re.escape(imp.rpartition('.')[0])}\.\*\s*$", text, re.M):
        return text
    if re.search(rf"^package {re.escape(imp.rpartition('.')[0])}\s*$", text, re.M):
        return text
    imports = list(re.finditer(r"^import .*$", text, re.M))
    line = f"import {imp}"
    if imports:
        later = next((m for m in imports if m.group(0) > line), None)
        at = later.start() if later else imports[-1].end() + 1
        if later is None and not text[imports[-1].end() :].startswith("\n"):
            return text[: imports[-1].end()] + "\n" + line + text[imports[-1].end() :]
        return text[:at] + line + "\n" + text[at:]
    pkg = re.search(r"^package .*$", text, re.M)
    if pkg:
        return text[: pkg.end()] + "\n\n" + line + text[pkg.end() :]
    return line + "\n" + text


def apply(text, edits):
    """`edits` [(start, end, new)] applied from the back; they must not overlap."""
    for a, b, new in sorted(edits, reverse=True):
        text = text[:a] + new + text[b:]
    return text


def a1_outcome_second_parameter(text, path, say):
    """`Outcome<X>` becomes `Outcome<X, Failure>` (`Outcome<*>` becomes `Outcome<*, *>`): the widest failure, the same meaning."""
    if "Outcome<" not in text:
        return text
    s = view(text, path)
    code = strip(text) if path.endswith(".kt") else ""
    clash = bool(code) and has_other_failure(text)
    edits, real = [], False
    for m in re.finditer(r"(?<![\w.])(?:com\.ditchoom\.outcome\.)?Outcome<", s):
        end, commas = generic_end(s, m.end() - 1)
        if end is None or commas > 0:
            continue
        inner = s[m.end() : end].strip()
        if not inner:
            continue
        in_code = bool(code) and code[m.start()] != " "
        if inner == "*":
            edits.append((end, end, ", *"))
        elif in_code and clash:
            edits.append((end, end, f", {FAILURE_IMPORT}"))
        else:
            edits.append((end, end, ", Failure"))
            real = real or in_code
    if not edits:
        return text
    text = apply(text, edits)
    return with_import(text, FAILURE_IMPORT) if real else text


REWRITES = {
    "A1": (a1_outcome_second_parameter, True, "Outcome<X> becomes Outcome<X, Failure>, with the import of Failure"),
}


GROUPS = {}  # a name -> (group, builder): the names of one group are done in one pass, made by builder(enabled names of the group)


def register(name, function, on, what, group=None, builder=None):
    REWRITES[name] = (function, on, what)
    if group:
        GROUPS[name] = (group, builder)


def plan(enabled):
    """The functions to run, in order: one for each rewrite, and one for all the enabled rewrites of a group."""
    steps, built = [], set()
    for name in enabled:
        if name in GROUPS:
            group, builder = GROUPS[name]
            if group not in built:
                built.add(group)
                steps.append(builder([n for n in enabled if GROUPS.get(n, (None,))[0] == group]))
        else:
            steps.append(REWRITES[name][0])
    return steps

# A report is `check(text, path, say)`: it reads and never edits.
REPORTS = {}
REPORT_ROWS = {}
