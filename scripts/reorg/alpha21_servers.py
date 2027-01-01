"""A14 of migrate-alpha21.py, and the report B13: one HttpServerOptions for every HTTP version.

A14 a chain of `with…` calls on `Http2ServerOptions.Default` or `Http3ServerOptions.Default` is one on `HttpServerOptions.Default`: the waits are in
    `withWaits`, and what a version has alone in `withHttp2`, `withDispatcher` and `withHttp3`
B13 what a person must look at: options that are not written as one chain, those of a `serveHttp3`, a write policy, and the waits, the head limits and the
    protocol settings that the settings of a version had (report only)
"""
import re

import alpha21_calls as c
import kotlin_alpha21 as k
from alpha21_quic import drop_import

HTTP = "com.ditchoom.http."
OLD = (HTTP + "h2.server.Http2ServerOptions", HTTP + "h3.server.Http3ServerOptions")
WAITS = {"withHeadWait": "withHead", "withContentWait": "withContent", "withWriteWait": "withWrite", "withIdleWait": "withIdle", "withReadPolicy": "withContent"}
TCP = {"withSettings": "withHttp2", "withDispatcher": "withDispatcher"}
QUIC = ("withQpackCapacity", "withWebTransport", "withUdpProxy")
CHAIN = re.compile(r"(?<![\w$.])(Http[23]ServerOptions)\.Default(?![\w$])")
CALL = re.compile(r"\s*\.(with\w+)\s*\(")


def calls_from(s, at):
    """The `.with…(…)` calls that follow `at`: [(name, start of the argument, its end)], and where the chain ends."""
    found = []
    while True:
        m = CALL.match(s, at)
        if not m:
            return found, at
        close = c.matching(s, m.end() - 1)
        if close < 0:
            return found, at
        found.append((m.group(1), m.end(), close))
        at = close + 1


def callee(s, at):
    """The name of the call that the expression at `at` is an argument of, or an empty string."""
    depth = 0
    for i in range(at - 1, -1, -1):
        if s[i] in ")]}":
            depth += 1
        elif s[i] in "([{":
            if depth == 0:
                named = re.search(r"([\w$]+)\s*$", s[:i])
                return named.group(1) if named and s[i] == "(" else ""
            depth -= 1
    return ""


def a14_one_options_type(text, path, say):
    if "ServerOptions.Default" not in text:
        return text
    s = k.view(text, path)
    edits, imports = [], set()
    for m in CHAIN.finditer(s):
        calls, end = calls_from(s, m.end())
        known = list(WAITS) + (list(TCP) if m.group(1) == "Http2ServerOptions" else list(QUIC))
        if callee(s, m.start()) == "serveHttp3" or any(name not in known for name, _, _ in calls):
            continue
        waits = "".join(f".{WAITS[name]}({text[a:b]})" for name, a, b in calls if name in WAITS)
        new = "HttpServerOptions.Default" + (f".withWaits(ServerWaits.Default{waits})" if waits else "")
        imports.add(HTTP + "server.HttpServerOptions")
        if waits:
            imports.add(HTTP + "server.ServerWaits")
        if m.group(1) == "Http2ServerOptions":
            for name, a, b in calls:
                if name in TCP:
                    new += f".{TCP[name]}({text[a:b]})"
                    imports.add(HTTP + "serving." + TCP[name])
        else:
            own = "".join(f".{name}({text[a:b]})" for name, a, b in calls if name in QUIC)
            if own:
                new += f".withHttp3(H3ServerSettings.Default{own})"
                imports |= {HTTP + "h3.server.H3ServerSettings", HTTP + "h3.server.withHttp3"}
        edits.append((m.start(), end, new))
    if not edits:
        return text
    text = k.apply(text, edits)
    for name in sorted(imports):
        text = k.with_import(text, name)
    for name in OLD:
        text = drop_import(text, name)
    return text


def b13_what_is_left(text, path, say):
    s = k.view(text, path)
    for m in re.finditer(r"(?<![\w$.])Http[23]ServerOptions(?![\w$])", s):
        line = s[s.rfind("\n", 0, m.start()) + 1 : m.start()]
        if not re.match(r"\s*import\b", line):
            say(m.start(), "the options of a server are HttpServerOptions now, and what a version has alone is put on with withHttp2 or withHttp3; serveHttp3 takes waits, head and http3")
    if not re.search(r"\b(?:H1ServerSettings|H2ServerSettings|H2AbuseLimits|Http2ServerOptions)\b", s):
        return
    for m in re.finditer(r"\.(withWritePolicy|withProtocol|withHeadLimits|withWindowStallWait|with(?:Head|Content|Idle)Wait)\s*\(", s):
        say(m.start(), MOVED[m.group(1)])


WAIT = "a wait of every version: HttpServerOptions.Default.withWaits(ServerWaits.Default…)"
MOVED = {
    "withWritePolicy": "the time of one write: TransportConfig.withWritePolicy",
    "withProtocol": "the stream window is ServerLimits.withUnreadBody, the head limits are ServerLimits.withHead, the rest are with… calls of H2ServerSettings",
    "withHeadLimits": "HttpServerOptions.Default.withLimits(ServerLimits.Default.withHead(…))",
    "withWindowStallWait": "ServerWaits.withWrite",
    "withHeadWait": WAIT,
    "withContentWait": WAIT,
    "withIdleWait": WAIT,
}

k.register("A14", a14_one_options_type, False, "Http2ServerOptions.Default and Http3ServerOptions.Default are HttpServerOptions.Default, with withWaits, withHttp2, withHttp3")
k.REPORTS["B13"] = b13_what_is_left
k.REPORT_ROWS["B13"] = "options of an HTTP server that are not one chain, and the waits and limits that the settings of a version had"


# ---------------------------------------------------------------------------------------------------------------------
# A15: the bind of a server with a handler is the bind of alpha21 with `serve { handler }`, whole or not at all.

from alpha21_names import drop_unused_import  # noqa: E402

BINDS = re.compile(r"(?<![\w$])(bindHttp2|bindHttp3)\s*\(")
TLS_LIKE = re.compile(r"QuicTlsConfig|TlsServerConfig|ServerTls|Http2Security|(?<![\w$])[\w.]*[tT]ls\w*(?![\w$])")


def _tls_like(value):
    return TLS_LIKE.search(value) is not None


def a15_bind_with_serve(text, path, say):
    """`bindHttp2(Http2Security.Tls(x), at) { h }` is `bindHttp2(at, x) { serve { h } }`; `bindHttp3(engine, tls, at) { h }` is `bindHttp3(engine, at, tls) { serve { h } }`.

    Done only when the call is in exactly that shape (positional arguments, the handler as the trailing lambda without a parameter of its own,
    none of it in the new shape already). Any other old-looking call is left as it is and named: a half rewrite is worse than none."""
    if "bindHttp2" not in text and "bindHttp3" not in text:
        return text
    s = k.view(text, path)
    edits, used_plaintext = [], False
    for m in BINDS.finditer(s):
        if c.is_declaration(s, m.start()):
            continue
        open_ = m.end() - 1
        close = c.matching(s, open_)
        if close < 0:
            continue
        parts = c.split_top(s, open_ + 1, close)
        args = [c.argument(text, a, b) for a, b in parts]
        lam = re.match(r"\s*\{", s[close + 1 :])
        name = m.group(1)
        first = args[0][1] if args else ""
        if name == "bindHttp2":
            old = bool(args) and first.lstrip().startswith(("Http2Security.", "com.ditchoom.http.h2.server.Http2Security."))
        else:
            old = len(args) >= 3 and _tls_like(args[1][1]) and not _tls_like(args[2][1]) and not _tls_like(first)
        if not old:
            continue
        where = m.start()
        if len(args) != (2 if name == "bindHttp2" else 3) or any(n for n, _ in args) or lam is None:
            say(where, f"{name}: the old shape, but not one that is rewritten whole (positional arguments, a trailing handler lambda): move the arguments to (at, tls, ...) and put the handler in serve {{ }} by hand")
            continue
        lb = close + 1 + lam.end() - 1
        rb = c.matching(s, lb)
        body = s[lb + 1 : rb]
        if rb < 0 or re.match(r"\s*[\w, ]+->", body):
            say(where, f"{name}: the handler lambda has a parameter of its own: move the arguments to (at, tls, ...) and put the handler in serve {{ }} by hand")
            continue
        if re.search(r"(?<![\w$.])serve\s*[({]", body):
            continue
        real = text[lb + 1 : rb]
        if name == "bindHttp2":
            sec = first.strip()
            tls = re.sub(r"^(?:com\.ditchoom\.http\.h2\.server\.)?Http2Security\.Tls\s*\((.*)\)$", r"\1", sec, flags=re.S)
            if sec.endswith("Cleartext"):
                tls, used_plaintext = "ServerTls.Plaintext", True
            elif tls == sec:
                say(where, "bindHttp2: the security is not Http2Security.Tls(x) or Http2Security.Cleartext: rewrite the call by hand")
                continue
            at = args[1][1]
            new = f"{at.strip()}, {tls.strip()}) {{ serve {{{real}}} }}"
            edits.append((open_ + 1, rb + 1, new))
        else:
            engine, tls, at = (a[1].strip() for a in args)
            edits.append((open_ + 1, rb + 1, f"{engine}, {at}, {tls}) {{ serve {{{real}}} }}"))
    if not edits:
        return text
    text = k.apply(text, edits)
    if used_plaintext and path.endswith(".kt"):
        text = k.with_import(text, "com.ditchoom.tcp.ServerTls")
    if path.endswith(".kt"):
        text = drop_unused_import(text, "com.ditchoom.http.h2.server.Http2Security")
    return text


def c1_bind_still_old(text, path, say):
    """C1: a bindHttp2 or bindHttp3 with a handler that is not `serve { }` yet."""
    if "bindHttp2" not in text and "bindHttp3" not in text:
        return
    s = k.view(text, path)
    for m in BINDS.finditer(s):
        if c.is_declaration(s, m.start()) or re.match(r"\s*import\b", s[s.rfind("\n", 0, m.start()) + 1 : m.start()]):
            continue
        close = c.matching(s, m.end() - 1)
        lam = re.match(r"\s*\{", s[close + 1 :]) if close > 0 else None
        if lam is not None:
            lb = close + 1 + lam.end() - 1
            rb = c.matching(s, lb)
            if rb > 0 and re.search(r"(?<![\w$.])serve\s*[({]", s[lb + 1 : rb]):
                continue
        say(m.start(), "bindHttp2/bindHttp3: the handler becomes serve { }; what stood in the block may have to run beside it")


k.register("A15", a15_bind_with_serve, False, "bindHttp2(Http2Security.Tls(x), at) { h } and bindHttp3(engine, tls, at) { h } are (at, tls) { serve { h } }, whole or not at all")
k.REPORTS["C1"] = c1_bind_still_old
