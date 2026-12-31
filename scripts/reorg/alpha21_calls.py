"""A2 to A5 of migrate-alpha21.py: the TLS argument of connectTcp, bindTcp (and `TcpConnection.connect`, `TcpListener.bind` under them) and TcpConnection.transport moves to the second place and is always said.

Every switch takes the calls it is given (connectTcp and bindTcp, or TcpConnection.transport). The calls are read by their brackets in the masked view (strings and comments cannot confuse them). One reading serves the
three switches, because they act on the same call:

  A2  no `tls` is given: `ClientTls.Plaintext` / `ServerTls.Plaintext` is written out, and a production file is reported
  A3  `tls` is given beside an argument by position (the old shape): it moves to the second place
  A4  an argument by position after the first (the old shape) gets its name

A call already in the new shape (its second argument is a TLS value), a call with every argument named but `tls` left out
by A2 off, and a call the script cannot tell are not changed; the last is reported.
"""
import re

import kotlin_alpha21 as k

NETWORKS = r"net|network|recording"
RECEIVER_CLIENT = rf"(?:TcpConnection|{NETWORKS})\s*\.\s*(?:Companion\s*\.\s*)?"
RECEIVER_SERVER = rf"(?:TcpListener|{NETWORKS})\s*\.\s*(?:Companion\s*\.\s*)?"

# name: (old order, new order, the TLS type, receiver pattern)
CALLS = {
    "connectTcp": (["to", "config", "onThrow", "tls", "options"], ["to", "tls", "options", "config", "onThrow"], "ClientTls", r""),
    "bindTcp": (["at", "config", "backlog", "onThrow", "tls", "options"], ["at", "tls", "options", "config", "onThrow", "backlog"], "ServerTls", r""),
    "transport": (["to", "config", "tls", "options"], ["to", "tls", "options", "config"], "ClientTls", RECEIVER_CLIENT),
    # the opens under them, named by their receiver: the type, or the fake or recording network of a test
    "connect": (["to", "config", "tls", "options"], ["to", "tls", "options", "config"], "ClientTls", RECEIVER_CLIENT),
    "bind": (["at", "config", "backlog", "tls", "options"], ["at", "tls", "options", "config", "backlog"], "ServerTls", RECEIVER_SERVER),
}
TLS_IMPORT = "com.ditchoom.tcp."
TEST_PATH = re.compile(r"(^|/)(src/[^/]*[Tt]est[^/]*|[^/]*testkit[^/]*|testsuite|benchmarks?|docs|tools)/|\.md$")


def matching(s, open_at):
    """Index of the bracket that closes the one at s[open_at], in masked code."""
    depth = 0
    for i in range(open_at, len(s)):
        c = s[i]
        if c in "([{":
            depth += 1
        elif c in ")]}":
            depth -= 1
            if depth == 0:
                return i
    return -1


def split_top(s, a, b):
    """[(start, end)] of the top-level comma separated parts of s[a:b], trimmed; angle brackets after a name nest too."""
    parts, depth, angle, start = [], 0, 0, a
    for i in range(a, b):
        c = s[i]
        if c in "([{":
            depth += 1
        elif c in ")]}":
            depth -= 1
        elif c == "<" and depth == 0 and i > a and (s[i - 1].isalnum() or s[i - 1] == "_") and i + 1 < b and (s[i + 1].isupper() or s[i + 1] in "*?"):
            angle += 1
        elif c == ">" and angle and s[i - 1] != "-":
            angle -= 1
        elif c == "," and depth == 0 and angle == 0:
            parts.append((start, i))
            start = i + 1
    parts.append((start, b))
    out = []
    for x, y in parts:
        while x < y and s[x].isspace():
            x += 1
        while y > x and s[y - 1].isspace():
            y -= 1
        if x < y:
            out.append((x, y))
    return out


def is_declaration(s, at):
    """True when the name at `at` is being declared (`fun ConnectionScope.connectTcp(`), not called."""
    line = s[s.rfind("\n", 0, at) + 1 : at]
    return re.search(r"\bfun\b[^=\n]*$", line) is not None


def argument(text, a, b):
    """(name or None, value) of text[a:b]."""
    m = re.match(r"(\w+)\s*=(?!=)\s*", text[a:b])
    return (m.group(1), text[a + m.end() : b]) if m else (None, text[a:b])


TLS_VALUE = re.compile(r"^(?:[\w.]*\.)?(?:ClientTls|ServerTls|TlsConfig|TlsServerConfig|Plaintext)\b|^[\w.]*[tT]ls\w*(?:\(.*\))?$")
CONFIG_VALUE = re.compile(
    r"TransportConfig|^\w*[cC]onfig\w*$|^[\w.]*\.\w*[cC]onfig\w*$|^cfg$"
    r"|^[\w.]*\b(?:[cC]onfig\w*|client|server|within\w+|bounded\w*)\b(?:\(.*\))?$"  # config(), net.config(x), client(x), boundedConfig()
    r"|\.(?:observe|leaked|with[A-Z]\w*)\(.*\)$"  # a TransportConfig builder at the end of a chain
)


def classify(value):
    """"tls", "config" or None for the second argument by position."""
    v = value.strip()
    if TLS_VALUE.search(v):
        return "tls"
    if CONFIG_VALUE.search(v):
        return "config"
    return None


# A name's declaration: `val x`, `fun x`, a parameter or property `x: Type`. It is a TcpConfig when its type, or what it is set to, says so.
DECLARATION = re.compile(r"\b(?:val|var)\s+(\w+)\b|\bfun\s+(?:[\w.<>]+\.)?(\w+)\b|\b(\w+)\s*:\s*[A-Z]")
TCP_CONFIG_AFTER = re.compile(r"\s*(?:\((?:[^()]|\([^()]*\))*\))?\s*(?::\s*TcpConfig\b|=\s*(?:if\s*\([^)]*\)\s*\{\s*)?TcpConfig\b)")
TCP_CONFIG_PARAM = re.compile(r"\s*:\s*TcpConfig\b")


def tcp_config_at(s, value, at):
    """True when `value` (a name, or a call of one) at offset `at` is the name of a TcpConfig: its nearest declaration before
    `at` (else the nearest after) is one. The tests' own verbs take one in the place of the config, the TLS and the options."""
    head = re.match(r"(\w+)", value)
    if not head:
        return False
    if head.group(1) == "TcpConfig":
        return True  # TcpConfig.client(...), TcpConfig.server(...)
    name, found = head.group(1), []
    for m in DECLARATION.finditer(s):
        for g in (1, 2, 3):
            if m.group(g) == name:
                is_tcp = TCP_CONFIG_PARAM.match(s, m.end(g)) is not None if g == 3 else TCP_CONFIG_AFTER.match(s, m.end(g)) is not None
                found.append((m.start(g), is_tcp))
    before = [f for f in found if f[0] < at]
    chosen = before[-1] if before else (found[0] if found else None)
    return bool(chosen and chosen[1])


def network_in_scope(text, name):
    """The `connect`, `bind` and `transport` of a test's net are TCP's when the file sees them (imported, or in the package of :tcp)."""
    return re.search(rf"^import com\.ditchoom\.(?:tcp|testkit\.net)\.(?:{name}|\*)\s*$|^package com\.ditchoom\.tcp\s*$", text, re.M) is not None


def tcp_calls(names, on_a2, on_a3, on_a4):
    def rewrite(text, path, say):
        if not any(n in text for n in names):
            return text
        s = k.view(text, path)
        edits = []
        for name, (old, new, tls_type, receiver) in ((n, CALLS[n]) for n in names):
            for m in re.finditer(rf"(?<![\w$]){receiver}{name}\s*\(", s):
                if is_declaration(s, m.start()):
                    continue
                if name in ("connect", "bind", "transport") and re.match(rf"\s*(?:{NETWORKS})\b", s[m.start() : m.end()]) and not network_in_scope(text, name):
                    continue
                open_at = m.end() - 1
                close = matching(s, open_at)
                if close < 0:
                    continue
                parts = split_top(s, open_at + 1, close)
                real = text[open_at + 1 : close]
                if "//" in real or "/*" in real:
                    say(m.start(), f"{name}: a comment inside the call: put the TLS argument second and name the others by hand")
                    continue
                values, order, positional, second = {}, [], 0, ""
                firsts = [argument(text, x, y) for x, y in parts if argument(text, x, y)[0] is None]
                if len(firsts) >= 2 and tcp_config_at(s, firsts[1][1], m.start()):
                    continue  # a TcpConfig (the TLS and the options in it) in the place of the config: the tests' own verb over a TcpConfig
                if len(firsts) >= 2 and classify(firsts[1][1]) == "tls":
                    continue  # already the new shape (also where more is given by position than the old shape had)
                for x, y in parts:
                    n, v = argument(text, x, y)
                    was_positional = n is None
                    if was_positional:
                        if positional >= len(old):
                            values = None
                            break
                        n = old[positional]
                        positional += 1
                    if was_positional and positional == 2:
                        second = v
                    values[n] = v
                    order.append((n, was_positional))
                if values is None:
                    say(m.start(), f"{name}: more arguments by position than the call has parameters")
                    continue
                other = [n for n in values if n not in new and n not in old and n != "block"]
                if other:
                    say(m.start(), f"{name}: the argument {other[0]} is not one the script knows: put the TLS argument second and name the others by hand")
                    continue
                if positional >= 2:
                    named = {n for n, was_positional in order if not was_positional}
                    # `tls =` given by name: the second one is the config; `config =` given by name: it is the TLS setting
                    kind = "config" if "tls" in named else "tls" if "config" in named else classify(second)
                    if kind == "tls":
                        continue  # already the new shape
                    if kind is None:
                        say(m.start(), f"{name}: the second argument is neither a TransportConfig nor a TLS setting the script can tell: put the TLS argument second by hand")
                        continue
                first_positional = bool(order) and order[0][1]
                old_shape = positional >= 2
                has_tls = "tls" in values
                put_tls = None
                if not has_tls and on_a2:
                    put_tls = f"{tls_type}.Plaintext"
                elif has_tls and old_shape and on_a3:
                    put_tls = values["tls"]
                if put_tls is not None:
                    # the new order: the first argument, then tls, then the rest by name
                    texts = []
                    for p in [*new, "block"]:  # `block =` by name goes last, as the declarations have it
                        v = put_tls if p == "tls" else values.get(p)
                        if v is None:
                            continue
                        in_place = first_positional and ((p == new[0]) or (p == "tls" and len(texts) == 1))
                        texts.append(v if in_place else f"{p} = {v}")
                elif old_shape and on_a4:
                    texts = [values[n] if (pos and n == old[0]) else f"{n} = {values[n]}" for n, pos in order]
                else:
                    continue
                if "\n" in real:
                    lead = re.search(r"\n([ \t]*)\S", real)
                    pad = lead.group(1) if lead else "    "
                    end = re.search(r"\n([ \t]*)$", real)
                    new_args = "\n" + ",\n".join(pad + t for t in texts) + ("," if real.rstrip().endswith(",") else "") + "\n" + (end.group(1) if end else "")
                else:
                    new_args = ", ".join(texts)
                if new_args == real:
                    continue
                edits.append((open_at + 1, close, new_args))
                if not has_tls and put_tls is not None and not TEST_PATH.search(path.replace("\\", "/")):
                    say(m.start(), f"{name}: {tls_type}.Plaintext was written out; this call sent clear text without saying so. Is that what you want?")
        if not edits:
            return text
        text = k.apply(text, edits)
        if path.endswith(".kt"):
            code = k.strip(text)  # an import is needed by code, not by the sample of a KDoc (the module may not even see :tcp)
            for t in ("ClientTls", "ServerTls"):
                if f"{t}.Plaintext" in code:
                    text = k.with_import(text, TLS_IMPORT + t)
        return text

    return rewrite
