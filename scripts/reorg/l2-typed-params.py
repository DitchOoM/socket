#!/usr/bin/env python3
"""L2: TCP and TLS settings leave TransportConfig and become typed parameters of the TCP verbs.

  l2-typed-params.py <root or file>...    rewrites *.kt and *.md in place; prints what it left for a hand edit

In the config argument of a call of connectTcp / bindTcp / TcpConnection.connect / TcpListener.bind / TcpConnection.transport /
bindLoopback, the chain elements that were TCP's move to named arguments of the same call:

  .withTls(X)                    -> tls = X                         (client calls)
  .withServerTls(X)              -> tls = X                         (server calls; an identity is TlsServerConfig.of(identity))
  .withKeepAlive() .withReuseAddress() .withIo(IoTuning.Default.<tcp>)
                                 -> options = TcpOptions.Default.<tcp>
  .withNetwork(N)                -> reach = Reach.Through(N)

  .withNoDelay()                 -> nothing (no-delay is always on since alpha14; withNoDelay(false) is printed)

and `PlatformTcpListener.allocate(cfg)` / `TcpConnection.allocate(cfg)` wrap their config in TcpConfig.server / TcpConfig.client.
Only a chain written inside the call is moved: a config built elsewhere (a val, a helper) is left, and the compiler names it.
"""
import os
import re
import sys

LEFT = []
SERVER_CALLS = r"(?:bindTcp|TcpListener\.bind|bindLoopback)"
CLIENT_CALLS = r"(?:connectTcp|TcpConnection\.connect|TcpConnection\.transport)"
ALLOC = r"(?:PlatformTcpListener|TcpConnection)\.allocate"
TCP_OPT = ("withKeepAlive", "withReuseAddress", "withReceiveBuffer", "withSendBuffer")


def match_paren(text, i):
    """Index of the ')' that closes the '(' at i (strings and comments skipped), or -1."""
    depth, n = 0, len(text)
    while i < n:
        c = text[i]
        if c == '"':
            if text.startswith('"""', i):
                j = text.find('"""', i + 3)
                i = n if j < 0 else j + 3
                continue
            i += 1
            while i < n and text[i] != '"':
                i += 2 if text[i] == "\\" else 1
        elif c == "'":
            i += 1
            while i < n and text[i] != "'":
                i += 2 if text[i] == "\\" else 1
        elif text.startswith("//", i):
            i = text.find("\n", i)
            if i < 0:
                return -1
            continue
        elif c in "([{":
            depth += 1
        elif c in ")]}":
            depth -= 1
            if depth == 0:
                return i
        i += 1
    return -1


def split_args(text):
    """Top-level arguments of the text between a call's parentheses, as (start, end) spans."""
    spans, depth, start, i, n = [], 0, 0, 0, len(text)
    while i < n:
        c = text[i]
        if c == '"':
            if text.startswith('"""', i):
                j = text.find('"""', i + 3)
                i = n if j < 0 else j + 3
                continue
            i += 1
            while i < n and text[i] != '"':
                i += 2 if text[i] == "\\" else 1
        elif c == "'":
            i += 1
            while i < n and text[i] != "'":
                i += 2 if text[i] == "\\" else 1
        elif c in "([{":
            depth += 1
        elif c in ")]}":
            depth -= 1
        elif c == "," and depth == 0:
            spans.append((start, i))
            start = i + 1
        i += 1
    if text[start:].strip():
        spans.append((start, n))
    return spans


def chain_elements(expr):
    """[(start, end, name, args)] of the top-level `.name(args)` elements of expr, in order."""
    out, depth, i, n = [], 0, 0, len(expr)
    while i < n:
        c = expr[i]
        if c == '"':
            if expr.startswith('"""', i):
                j = expr.find('"""', i + 3)
                i = n if j < 0 else j + 3
                continue
            i += 1
            while i < n and expr[i] != '"':
                i += 2 if expr[i] == "\\" else 1
        elif c in "([{":
            depth += 1
        elif c in ")]}":
            depth -= 1
        elif c == "." and depth == 0:
            m = re.match(r"\.\s*(\w+)\s*\(", expr[i:])
            if m:
                open_at = i + m.end() - 1
                close = match_paren(expr, open_at)
                if close > 0:
                    out.append((i, close + 1, m.group(1), expr[open_at + 1:close]))
                    i = close
        i += 1
    return out


def strip_ws_before(expr, start):
    """The start of the whitespace (newline and indent) in front of a chain element, so deleting it leaves the chain tidy."""
    while start > 0 and expr[start - 1] in " \t\n":
        start -= 1
    return start


def note_no_delay(arg):
    """Turning no-delay off no longer exists: said, then dropped like the on."""
    if arg.strip() not in ("", "true"):
        LEFT.append("no-delay can no longer be turned off: TCP always sends at once")
        print("left: withNoDelay(" + arg.strip() + "): no-delay can no longer be turned off: TCP always sends at once")


def tcp_options_of(arg):
    """`IoTuning.Default.withKeepAlive()` / `it.io.withReuseAddress()` as `TcpOptions.Default.withKeepAlive()`, or None when it holds more.
    A withNoDelay in it is dropped (no-delay is always on)."""
    elems = chain_elements(arg)
    names = [e[2] for e in elems]
    if not names or any(n not in TCP_OPT and n != "withNoDelay" for n in names):
        return None
    for e in elems:
        if e[2] == "withNoDelay":
            note_no_delay(e[3])
    elems = [e for e in elems if e[2] != "withNoDelay"]
    base = arg.strip()
    if not re.match(r"(IoTuning\.Default|\w+\.io)\s*\.", base):
        return None
    if not elems:
        return ""
    return "TcpOptions.Default" + "".join("." + e[2] + "(" + e[3] + ")" for e in elems)


def rewrite_config(expr, server):
    """(the config expression without TCP's chain elements, the named arguments they become)."""
    lead = len(expr) - len(expr.lstrip())
    if expr[lead:lead + 1] == "(":
        close = match_paren(expr, lead)
        if close > 0:
            # A parenthesised receiver: `(Default.withNoDelay().withConnectTimeout(5.seconds)).withTls(x)`.
            inner, inner_named = rewrite_config(expr[lead + 1:close], server)
            rest, rest_named = rewrite_config_chain(expr[close + 1:], server)
            return expr[:lead + 1] + inner + ")" + rest, merge_named(inner_named, rest_named)
    return rewrite_config_chain(expr, server)


def merge_named(a, b):
    """The named arguments of two parts of one chain: the options chains join, the others keep their order."""
    options = [x for x in a + b if x.startswith("options = ")]
    joined = []
    if options:
        joined = ["options = TcpOptions.Default" + "".join(o[len("options = TcpOptions.Default"):] for o in options)]
    return [x for x in a + b if x.startswith("tls = ")] + joined + [x for x in a + b if x.startswith("reach = ")]


def rewrite_config_chain(expr, server):
    moved, spans = [], []
    options = []
    for start, end, name, args in chain_elements(expr):
        if name == ("withServerTls" if server else "withTls"):
            moved.append(("tls", args.strip()))
            spans.append((start, end))
        elif name == "withNoDelay":
            note_no_delay(args)
            spans.append((start, end))
        elif name in TCP_OPT:
            options.append("." + name + "(" + args + ")")
            spans.append((start, end))
        elif name == "withIo":
            tuned = tcp_options_of(args)
            if tuned is not None:
                options.append(tuned[len("TcpOptions.Default"):])
                spans.append((start, end))
        elif name == "withNetwork":
            moved.append(("reach", "Reach.Through(" + args.strip() + ")"))
            spans.append((start, end))
    for start, end in sorted(spans, reverse=True):
        expr = expr[:strip_ws_before(expr, start)] + expr[end:]
    options = [o for o in options if o]
    named = [f"{k} = {v}" for k, v in moved if k == "tls"]
    if options:
        named.append("options = TcpOptions.Default" + "".join(options))
    named += [f"{k} = {v}" for k, v in moved if k == "reach"]
    return expr, named


def process(text, path):
    out, pos = [], 0
    pattern = re.compile(r"(?<![\w])(?:(?P<srv>" + SERVER_CALLS + r")|(?P<cli>" + CLIENT_CALLS + r")|(?P<alloc>" + ALLOC + r"))\s*\(")
    for m in pattern.finditer(text):
        if m.start() < pos:
            continue
        open_at = m.end() - 1
        close = match_paren(text, open_at)
        if close < 0:
            continue
        inner = text[open_at + 1:close]
        spans = split_args(inner)
        server = bool(m.group("srv")) or (m.group("alloc") or "").startswith("PlatformTcpListener")
        new_inner, named = inner, []
        for s, e in reversed(spans):
            arg = inner[s:e]
            if re.match(r"\s*\w+\s*=(?!=)", arg) and not re.match(r"\s*config\s*=", arg):
                continue
            expr = arg
            m2 = re.match(r"\s*config\s*=\s*", arg)
            if m2:
                expr = arg[m2.end():]
            rewritten, args = rewrite_config(expr, server)
            if args or rewritten != expr:
                new_arg = (arg[:m2.end()] if m2 else "") + rewritten
                new_inner = new_inner[:s] + new_arg + new_inner[e:]
                named = args
                break
        if new_inner == inner:
            continue
        out.append(text[pos:open_at + 1])
        if not named and not m.group("alloc"):
            out.append(new_inner)
        elif m.group("alloc"):
            kind = "server" if server else "client"
            # the allocate takes one config: wrap it with the TCP values
            core = new_inner.strip()
            out.append(f"TcpConfig.{kind}({core}" + "".join(", " + n for n in named) + ")")
        else:
            tail = new_inner.rstrip()
            sep = ""
            trailing_nl = new_inner[len(tail):]
            if tail.endswith(","):
                tail = tail[:-1]
            multiline = "\n" in new_inner and trailing_nl.startswith("\n")
            if multiline:
                indent = re.search(r"\n([ \t]*)\S[^\n]*$", tail)
                ind = indent.group(1) if indent else "    "
                out.append(tail + "," + "".join(f"\n{ind}{a}," for a in named).rstrip(",") + "," + trailing_nl)
            else:
                out.append(tail + ", " + ", ".join(named) + trailing_nl)
        pos = close
    out.append(text[pos:])
    return "".join(out)


def ensure_imports(text, path):
    if not path.endswith(".kt"):
        return text
    pkg = re.search(r"^package\s+([\w.]+)", text, re.M)
    if pkg and pkg.group(1) == "com.ditchoom.tcp":
        return text
    for name in ("TcpOptions", "Reach", "TcpConfig"):
        if re.search(r"(?<![\w.])" + name + r"\b", text) and not re.search(r"^import com\.ditchoom\.tcp\." + name + r"$", text, re.M):
            if re.search(r"^import ", text, re.M):
                text = re.sub(r"^(import )", "import com.ditchoom.tcp." + name + r"\n\1", text, count=1, flags=re.M)
    return text


def main(paths):
    for root in paths:
        files = [root] if os.path.isfile(root) else [os.path.join(r, f) for r, _, fs in os.walk(root) for f in fs if f.endswith((".kt", ".md"))]
        for path in files:
            if "/build/" in path or "/scripts/reorg/" in path or "api/" in path.split("/")[-2:-1]:
                continue
            try:
                text = open(path, encoding="utf-8").read()
            except UnicodeDecodeError:
                continue
            new = process(text, path)
            if new != text:
                new = ensure_imports(new, path)
                open(path, "w", encoding="utf-8").write(new)
                print("rewrote", path)


if __name__ == "__main__":
    main(sys.argv[1:] or ["."])
