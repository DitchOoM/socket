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
