#!/usr/bin/env python3
"""The receiver-scope API sweep (owner decisions 2026-12-12): @ConnectionDsl -> @IoDsl + @LentDsl, lent bytes as a block receiver,
file scopes, Extent, QUIC streams as duplex scopes, scope-only sockets. Scripted and re-runnable on a newer base: it reads
dsl-scopes.tsv, row by row, and every rewrite it makes is a row (or a verb list), so a branch that lands later is swept by
running this again.

  dsl-scopes.py apply [STEP ...]   run the rows of the named steps (default: all), in file order
  dsl-scopes.py migrate            append the `doc` rows of the tsv to docs/migration/5.0-reorg.tsv (once; not idempotent)

TSV columns: step, kind, scope, old, new. `scope` is a path prefix under the repo root (`.` for everything). Kinds:

  rename   word-boundary rename of identifier `old` to `new`; a file that gains `new` from another package gets its import
  import   `old` import line becomes `new` (full qualified names)
  sub      literal replacement of `old` by `new` in the file `scope` (it must match; `\\n` is a newline)
  subre    regex replacement (re.M) of `old` by `new` in every Kotlin/Markdown file under `scope`
  lambda   (`new` may end in `@FILE`: a list of path fragments, one a line, whose files the row leaves alone: the verbs there take a ReadBuffer, not Lent)
           `old` = comma list of verb names, `new` = comma list of parameter kinds ("lent"): rewrite the trailing lambda of each call
           `x.verb(args) { p -> ...p.m()... }` to a receiver block `{ ...m()... }` (see rewrite_lambda); skipped when a line
           holds `fun ` (a declaration), or the call's receiver is in the `exclude` list of the row's `new` after `!`
  rm       delete the file `scope` (its declaration moved)
  addimport files matching the regex `old` gain the import `new`
  optin    files that call `R.connect(...)` without a block, R in `old` (comma list), get `@file:OptIn(new)` and its import
  doc      a row of docs/migration/5.0-reorg.tsv: `old` = kind, `scope` = old name, `new` = new name

Re-run recipe (clean checkout of the new base, -PbufferVersion=...): hand commits first (listed in the report), then
`dsl-scopes.py apply`, then `./gradlew ktlintFormat`, then compile every source set and fix what the compiler names.
"""
import os, re, subprocess, sys

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = subprocess.check_output(["git", "rev-parse", "--show-toplevel"], cwd=HERE, text=True).strip()
SKIP_DIRS = {".git", "build", ".gradle", "node_modules", ".kotlin", "out", "kotlin-js-store"}


def files(scope, exts=(".kt", ".md", ".kts")):
    base = os.path.join(ROOT, scope)
    if os.path.isfile(base):
        yield base
        return
    for d, dirs, names in os.walk(base):
        dirs[:] = [x for x in dirs if x not in SKIP_DIRS]
        for n in names:
            if n.endswith(exts):
                yield os.path.join(d, n)


def rd(p):
    return open(p, encoding="utf-8").read()


def wr(p, s):
    open(p, "w", encoding="utf-8").write(s)


# ---------------------------------------------------------------- Kotlin lexing helpers

def skip_string(s, i):
    """s[i] opens a string literal; the index just past it (raw, escaped and templated)."""
    if s.startswith('"""', i):
        j = i + 3
        while j < len(s):
            if s.startswith('"""', j):
                while s.startswith('"', j + 3):
                    j += 1
                return j + 3
            if s.startswith("${", j):
                j = match_brace(s, j + 1) + 1
                continue
            j += 1
        return len(s)
    j = i + 1
    while j < len(s):
        c = s[j]
        if c == "\\":
            j += 2
        elif c == '"':
            return j + 1
        elif s.startswith("${", j):
            j = match_brace(s, j + 1) + 1
        else:
            j += 1
    return len(s)


def skip_atom(s, i):
    """If a string, char literal or comment starts at i, the index past it; else i."""
    c = s[i]
    if c == '"':
        return skip_string(s, i)
    if c == "'":
        j = i + 1
        while j < len(s) and s[j] != "'":
            j += 2 if s[j] == "\\" else 1
        return j + 1
    if s.startswith("//", i):
        j = s.find("\n", i)
        return len(s) if j < 0 else j
    if s.startswith("/*", i):
        j = s.find("*/", i + 2)
        return len(s) if j < 0 else j + 2
    return i


def match_brace(s, i):
    """s[i] == '{' (or '(' or '['): the index of its partner."""
    pair = {"{": "}", "(": ")", "[": "]"}
    stack = [pair[s[i]]]
    j = i + 1
    while j < len(s):
        k = skip_atom(s, j)
        if k != j:
            j = k
            continue
        c = s[j]
        if c in pair:
            stack.append(pair[c])
        elif c in ")}]":
            if c != stack[-1]:
                raise ValueError(f"unbalanced at {j}: {s[max(0, j - 40):j + 20]!r}")
            stack.pop()
            if not stack:
                return j
        j += 1
    raise ValueError("no partner")


# ---------------------------------------------------------------- the lambda rewriter

RECEIVER_OPENERS = {"apply", "with", "run", "buildString", "buildList", "buildMap", "buildSet", "also_receiver"}
CONTROL = {"if", "for", "while", "when", "catch", "switch"}
BLOCKWORD = {"else", "try", "finally", "do"}
ID = re.compile(r"[A-Za-z_][A-Za-z0-9_]*")


def lambda_params(body):
    """`{ a, b -> rest }`: (names, index of rest) or (None, 0) when the lambda names no parameter."""
    m = re.match(r"\s*((?:[A-Za-z_][A-Za-z0-9_]*(?:\s*:\s*[^,>\-]+?)?\s*,\s*)*[A-Za-z_][A-Za-z0-9_]*(?:\s*:\s*[^,>\-]+?)?)\s*->", body)
    if not m:
        return None, 0
    names = [re.match(r"\s*([A-Za-z_][A-Za-z0-9_]*)", x).group(1) for x in m.group(1).split(",")]
    return names, m.end()


def classify_open(s, i):
    """What the `{` at s[i] opens: ('block'|'lambda'|'recv', opener name)."""
    j = i - 1
    while j >= 0 and s[j] in " \t\r\n":
        j -= 1
    if j < 0:
        return "lambda", ""
    c = s[j]
    if c == ")":
        depth = 0
        k = j
        while k >= 0:
            if s[k] == ")":
                depth += 1
            elif s[k] == "(":
                depth -= 1
                if depth == 0:
                    break
            k -= 1
        w = re.search(r"([A-Za-z_][A-Za-z0-9_]*)\s*$", s[:k])
        name = w.group(1) if w else ""
        if name in CONTROL:
            return "block", name
        return ("recv" if name in RECEIVER_OPENERS else "lambda"), name
    w = re.search(r"([A-Za-z_][A-Za-z0-9_]*)\s*$", s[: j + 1])
    if w:
        name = w.group(1)
        if name in BLOCKWORD:
            return "block", name
        return ("recv" if name in RECEIVER_OPENERS else "lambda"), name
    if s.startswith("->", j - 1):
        return "block", "->"
    return "lambda", ""


def has_local(src, member):
    """Whether `member` is declared in the file as a local, parameter or function: a bare use would bind to it, not the receiver."""
    m = re.escape(member)
    return bool(re.search(r"\b(?:val|var|fun)\s+(?:[\w<>?, .]+\.)?" + m + r"\b|[(,]\s*" + m + r"\s*:\s*[A-Z(]|[{,]\s*" + m + r"\s*(?:,|->)", src))


def rewrite_body(body, name, label, whole=""):
    """Rewrites the uses of the lambda parameter `name` (`it` when the lambda named none) in `body` for a receiver block.
    Returns (new body, whether any use could not be a plain member call)."""
    out = []
    i = 0
    n = len(body)
    stack = []  # entries: (kind, shadow) for each open brace
    shadow = 0  # depth of nested lambdas that shadow `name` (only meaningful for `it`, or an explicit parameter of the same name)
    recv = 0
    while i < n:
        k = skip_atom(body, i)
        if k != i:
            seg = body[i:k]
            if seg[0] == '"':
                seg = rewrite_template(seg, name, label, recv, shadow)
            out.append(seg)
            i = k
            continue
        c = body[i]
        if c == "{":
            kind, opener = classify_open(body, i)
            sh = False
            if kind in ("lambda", "recv"):
                names, _ = lambda_params(body[i + 1:])
                if names is None:
                    sh = name == "it"
                elif name in names:
                    sh = True
            stack.append((kind, sh))
            if sh:
                shadow += 1
            if kind == "recv":
                recv += 1
            out.append(c)
            i += 1
            continue
        if c == "}":
            if stack:
                kind, sh = stack.pop()
                if sh:
                    shadow -= 1
                if kind == "recv":
                    recv -= 1
            out.append(c)
            i += 1
            continue
        m = ID.match(body, i)
        if m:
            word = m.group(0)
            prev = body[:i].rstrip()[-1:] if i else ""
            prev_dot = i > 0 and body[i - 1] == "." and body[i - 2:i] != ".."
            if word == name and not prev_dot and shadow == 0 and not body.startswith("@", m.end()):
                rest = body[m.end():]
                tgt = "this" if recv == 0 else "this@" + label
                if rest.startswith("."):
                    mem = ID.match(rest, 1)
                    if mem and has_local(whole, mem.group(0)):
                        out.append(tgt + ".")
                    else:
                        out.append("" if recv == 0 else "this@" + label + ".")
                    i = m.end() + 1
                    continue
                if rest.startswith("?."):
                    out.append(tgt + "?.")
                    i = m.end() + 2
                    continue
                if re.match(r"\s*=[^=]", rest) and not rest.lstrip().startswith("=="):
                    out.append(word)  # a named argument or an assignment, not a use
                else:
                    out.append(tgt)
                i = m.end()
                continue
            out.append(word)
            i = m.end()
            continue
        out.append(c)
        i += 1
    return "".join(out)


def rewrite_template(seg, name, label, recv, shadow):
    if shadow:
        return seg
    tgt = "this" if recv == 0 else "this@" + label
    seg = seg.replace("${" + name + ".", "${" + ("" if recv == 0 else tgt + "."))
    seg = seg.replace("${" + name + "}", "${" + tgt + "}")
    seg = re.sub(r"\$" + re.escape(name) + r"\b", "${" + tgt + "}", seg)
    return seg


def rename_idents(body, mapping):
    """Renames the identifiers (not members, not in strings) of [mapping] in [body]."""
    out = []
    i = 0
    while i < len(body):
        k = skip_atom(body, i)
        if k != i:
            seg = body[i:k]
            if seg[0] == '"':
                for old, new in mapping.items():
                    seg = seg.replace("${" + old + "}", "${" + new + "}")
                    seg = re.sub(r"\$" + re.escape(old) + r"\b", "${" + new + "}", seg)
            out.append(seg)
            i = k
            continue
        m = ID.match(body, i)
        if m:
            w = m.group(0)
            if w in mapping and not (i > 0 and body[i - 1] == "." and body[i - 2:i] != ".."):
                w = mapping[w]
            out.append(w)
            i = m.end()
            continue
        out.append(body[i])
        i += 1
    return "".join(out)


DESTRUCTURED = re.compile(r"\s*\(\s*([A-Za-z_][A-Za-z0-9_]*)\s*,\s*([A-Za-z_][A-Za-z0-9_]*)\s*\)\s*->")


def rewrite_lambda(src, verbs, skip_receivers, only_receivers=None, destructure=None, noargs=False):
    pat = re.compile(r"(?<![A-Za-z0-9_])(" + "|".join(re.escape(v) for v in verbs) + r")\b")
    out = []
    pos = 0
    changed = 0
    for m in pat.finditer(src):
        if m.start() < pos:
            continue
        i = m.end()
        line_start = src.rfind("\n", 0, m.start()) + 1
        line = src[line_start:src.find("\n", m.start()) if "\n" in src[m.start():] else len(src)]
        if re.search(r"\bfun\b", line) or src[line_start:m.start()].lstrip().startswith(("*", "//", "import ")):
            continue
        # optional type arguments and a parenthesised argument list
        j = i
        while j < len(src) and src[j] in " \t":
            j += 1
        if j < len(src) and src[j] == "(":
            if noargs:
                continue
            try:
                j = match_brace(src, j) + 1
            except ValueError:
                continue
        while j < len(src) and src[j] in " \t\r\n":
            j += 1
        if j >= len(src) or src[j] != "{":
            continue
        recvtext = src[max(0, m.start() - 160):m.start()]
        rm = re.search(r"([A-Za-z_][A-Za-z0-9_]*)\s*\??\.\s*$", recvtext)
        if rm and rm.group(1) in skip_receivers:
            continue
        if only_receivers is not None and not (rm and rm.group(1) in only_receivers):
            continue
        try:
            end = match_brace(src, j)
        except ValueError:
            continue
        body = src[j + 1:end]
        dm = DESTRUCTURED.match(body) if destructure else None
        if dm:
            # `{ (send, receive) -> }`: the stream is the receiver, and its two directions are its properties of those names
            mapping = {dm.group(1): destructure[0], dm.group(2): destructure[1]}
            new_body = " " + rename_idents(body[dm.end():].lstrip(" "), {k: v for k, v in mapping.items() if k != v})
            out.append(src[pos:j + 1])
            out.append(new_body)
            pos = end
            changed += 1
            continue
        names, rest = lambda_params(body)
        if names is not None and len(names) != 1:
            continue
        if names is not None and names[0] == "_":
            new_body = body[rest:]
        elif names is not None:
            new_body = rewrite_body(body[rest:], names[0], m.group(1), src)
        else:
            new_body = rewrite_body(body, "it", m.group(1), src)
        if names is not None and not new_body.startswith((" ", "\n")):
            new_body = " " + new_body
        out.append(src[pos:j + 1])
        out.append(new_body)
        pos = end
        changed += 1
    out.append(src[pos:])
    return "".join(out), changed


# ---------------------------------------------------------------- rows

def package_of(text):
    m = re.search(r"^package\s+([\w.]+)", text, re.M)
    return m.group(1) if m else ""


def add_import(text, fq):
    if re.search(r"^import\s+" + re.escape(fq) + r"\s*$", text, re.M):
        return text
    if package_of(text) == fq.rsplit(".", 1)[0]:
        return text
    m = list(re.finditer(r"^import .*$", text, re.M))
    if m:
        return text[:m[-1].end()] + "\nimport " + fq + text[m[-1].end():]
    p = re.search(r"^package .*$", text, re.M)
    if p:
        return text[:p.end()] + "\n\nimport " + fq + text[p.end():]
    return text


def do_rename(scope, old, new, fq=None):
    n = 0
    pat = re.compile(r"(?<![A-Za-z0-9_.])" + re.escape(old) + r"(?![A-Za-z0-9_])")
    for p in files(scope):
        t = rd(p)
        u = pat.sub(new, t)
        u = re.sub(r"^(import [\w.]+\.)" + re.escape(old) + r"$", r"\g<1>" + new, u, flags=re.M)
        if u != t:
            if fq and p.endswith(".kt") and not re.search(r"^import\s+" + re.escape(fq) + r"\s*$", u, re.M):
                u = add_import(u, fq)
            wr(p, u)
            n += 1
    return n


def do_import(scope, old, new):
    n = 0
    for p in files(scope, (".kt",)):
        t = rd(p)
        u = re.sub(r"^import " + re.escape(old) + r"$", "import " + new, t, flags=re.M)
        if u != t:
            wr(p, u)
            n += 1
    return n


def blockless_calls(src, receivers):
    """Whether the file calls `Receiver.connect(...)` for one of [receivers] without a trailing block."""
    for m in re.finditer(r"(?<![A-Za-z0-9_.])(" + "|".join(receivers) + r")\s*\.\s*connect\s*\(", src):
        line_start = src.rfind("\n", 0, m.start()) + 1
        if src[line_start:m.start()].lstrip().startswith(("*", "//")):
            continue
        try:
            j = match_brace(src, m.end() - 1) + 1
        except ValueError:
            continue
        while j < len(src) and src[j] in " \t\r\n":
            j += 1
        if not (j < len(src) and src[j] == "{"):
            return True
    return False


def add_file_optin(text, fq):
    short = fq.rsplit(".", 1)[1]
    m = re.search(r"^@file:OptIn\(([^)]*)\)", text, re.M)
    if m:
        if short + "::class" in m.group(1):
            return text
        args = m.group(1)
        if args.rstrip().endswith(","):
            cut = m.start(1) + len(args.rstrip())
            text = text[:cut] + "\n    " + short + "::class," + text[cut + 1:]
        else:
            text = text[:m.end(1)] + ", " + short + "::class" + text[m.end(1):]
    else:
        p = re.search(r"^package .*$", text, re.M)
        text = text[:p.start()] + "@file:OptIn(" + short + "::class)\n\n" + text[p.start():]
    return add_import(text, fq)


def run(rows, only):
    for step, kind, scope, old, new in rows:
        if only and step not in only:
            continue
        if kind == "rename":
            fq = None
            if "=>" in new:
                new, fq = new.split("=>")
            print(f"{step} rename {old}->{new}: {do_rename(scope, old, new, fq)} files")
        elif kind == "import":
            print(f"{step} import {old}: {do_import(scope, old, new)} files")
        elif kind == "sub":
            p = os.path.join(ROOT, scope)
            t = rd(p)
            o, nw = old.replace("\\n", "\n"), new.replace("\\n", "\n")
            if nw in t:
                print(f"{step} sub {scope}: already applied")
                continue
            if o not in t:
                sys.exit(f"{step} sub: no match in {scope}: {o[:60]!r}")
            wr(p, t.replace(o, nw))
            print(f"{step} sub {scope}")
        elif kind == "subre":
            n = 0
            for p in files(scope):
                t = rd(p)
                u = re.sub(old, new.replace("\\n", "\n"), t, flags=re.M)
                if u != t:
                    wr(p, u)
                    n += 1
            print(f"{step} subre {old}: {n} files")
        elif kind == "lambda":
            skip = set()
            incl = None
            excl_paths = []
            if "@" in new:
                new, ex = new.split("@", 1)
                excl_paths = [x for x in open(os.path.join(HERE, ex)).read().split("\n") if x and not x.startswith("#")]
            if "!" in new:
                new, ex = new.split("!", 1)
                skip = set(ex.split(","))
            if "+" in new:
                new, inc = new.split("+", 1)
                incl = set(inc.split(","))
            verbs = old.split(",")
            noargs = "#noargs" in new
            new = new.replace("#noargs", "")
            destructure = None
            if new.startswith("stream"):
                destructure = ("send", "receive")
            tot = fil = 0
            for p in files(scope, (".kt", ".md")):
                if any(x in p for x in excl_paths):
                    continue
                t = rd(p)
                if p.endswith(".md"):
                    # fenced kotlin blocks only
                    def fenced(mm):
                        u, c = rewrite_lambda(mm.group(2), verbs, skip, incl, destructure, noargs)
                        return mm.group(1) + u + mm.group(3)
                    u = re.sub(r"(```kotlin\n)(.*?)(```)", fenced, t, flags=re.S)
                    c = int(u != t)
                else:
                    u, c = rewrite_lambda(t, verbs, skip, incl, destructure, noargs)
                if u != t:
                    wr(p, u)
                    fil += 1
                    tot += c
            print(f"{step} lambda {old}: {tot} lambdas in {fil} files")
        elif kind == "rm":
            fp = os.path.join(ROOT, scope)
            if os.path.exists(fp):
                os.remove(fp)
            print(f"{step} rm {scope}")
        elif kind == "addimport":
            # old = a regex a file must match, new = the import to add to it
            n = 0
            for p in files(scope, (".kt",)):
                t = rd(p)
                if re.search(old, t, re.S):
                    u = add_import(t, new)
                    if u != t:
                        wr(p, u)
                        n += 1
            print(f"{step} addimport {new}: {n} files")
        elif kind == "optin":
            # old = the receivers whose block-less `.connect(` is internal now, comma separated; new = the opt-in class
            n = 0
            for p in files(scope, (".kt",)):
                t = rd(p)
                if blockless_calls(t, old.split(",")):
                    u = add_file_optin(t, new)
                    if u != t:
                        wr(p, u)
                        n += 1
            print(f"{step} optin {new}: {n} files")
        elif kind == "doc":
            pass
        else:
            sys.exit(f"unknown kind {kind}")


def load():
    rows = []
    for line in open(os.path.join(HERE, "dsl-scopes.tsv"), encoding="utf-8"):
        if not line.strip() or line.startswith("#"):
            continue
        f = line.rstrip("\n").split("\t")
        f += [""] * (5 - len(f))
        rows.append(tuple(f[:5]))
    return rows


def migrate(rows):
    p = os.path.join(ROOT, "docs/migration/5.0-reorg.tsv")
    t = rd(p).rstrip("\n").split("\n")
    have = {tuple(x.split("\t")[:3]) for x in t}
    add = []
    for step, kind, scope, old, new in rows:
        if kind == "doc" and (old, scope, new) not in have:
            add.append(f"{old}\t{scope}\t{new}")
    wr(p, "\n".join(t + add) + "\n")
    print(f"{len(add)} migration rows")


if __name__ == "__main__":
    a = sys.argv[1:]
    if a[:1] == ["apply"]:
        run(load(), set(a[1:]))
    elif a[:1] == ["migrate"]:
        migrate(load())
    else:
        sys.exit(__doc__)
