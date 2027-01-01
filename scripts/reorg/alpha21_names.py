"""A6 to A8 and A10 to A12 of migrate-alpha21.py: renames and call shapes that need only the text of the call.

A6   trust: `QuicCertificateCheck` is `CertificateCheck`; `ClientTrust.System` is `TrustedRoots.System`; `PinnedOnly.of(LeafPins.AnyOf.of(x))` is
     `ShortLivedCertificate.of(x)`; `TrustFailure.Pin` is `TrustFailure.Hash`
A7   trust: the verifier types (ServerCertVerifier, ServerCertVerdict, PeerCertificateChain) change package
A8   `Http2Security.Tls(x)` is `x`, `Http2Security.Cleartext` is `ServerTls.Plaintext`
A10  QUIC: `accept()` of a listener takes a deadline, `QuicAccept.Closed` is `StoppedAccepting` (a file is taken only when it names a QUIC listener)
A11  `close(Shutdown.Graceful(x))` of a QUIC, HTTP/2 or HTTP/3 connection is `close(within = x)` (a file is taken only when it names one)
A12  `withTrace(Tracing.Captured(x))` is `withReplay(x)`

A9 (`withWorkers` moves to TransportConfig) is not here: it does not stand where it was, it joins another argument of the
call, which text alone cannot find; the report row of the same number lists the places.
"""
import re

import alpha21_calls as c
import kotlin_alpha21 as k

QUIC_TRUST = "com.ditchoom.quic.trust."
TLS = "com.ditchoom.transport.tls."


def code_edits(text, path, pattern, replace):
    """Edit the places where `pattern` matches in the masked view; `replace(match) -> new text or None`."""
    s = k.view(text, path)
    edits = []
    for m in re.finditer(pattern, s):
        new = replace(m)
        if new is not None and new != text[m.start() : m.end()]:
            edits.append((m.start(), m.end(), new))
    return k.apply(text, edits), bool(edits)


def import_line(text, old, new):
    """`import old` becomes `import new` (once, and not twice when the file has it already)."""
    if re.search(rf"^import {re.escape(new)}\s*$", text, re.M):
        return re.sub(rf"^import {re.escape(old)}\s*\n", "", text, flags=re.M)
    return re.sub(rf"^import {re.escape(old)}\s*$", f"import {new}", text, flags=re.M)


def pinned_only(text, path):
    """`PinnedOnly.of(LeafPins.AnyOf.of(x))` is `ShortLivedCertificate.of(x)`: the same value. Pins made anywhere else are left to a person."""
    s = k.view(text, path)
    edits = []
    for m in re.finditer(r"(?<![\w$])PinnedOnly\s*\.\s*of\s*\(\s*LeafPins\s*\.\s*AnyOf\s*\.\s*of\s*\(", s):
        inner_open = m.end() - 1
        inner_close = c.matching(s, inner_open)
        outer_close = c.matching(s, s.index("(", m.start()))
        if inner_close < 0 or outer_close < 0 or s[inner_close + 1 : outer_close].strip(" \t\n,"):
            continue
        edits.append((m.start(), outer_close + 1, "ShortLivedCertificate.of(" + text[inner_open + 1 : inner_close] + ")"))
    if not edits:
        return text
    text = k.apply(text, edits)
    if path.endswith(".kt") and re.search(r"(?<![\w$])LeafPins(?![\w$])", re.sub(r"^import .*$", "", k.view(text, path), flags=re.M)) is None:
        text = re.sub(rf"^import {re.escape(QUIC_TRUST)}LeafPins\s*\n", "", text, flags=re.M)
    return text


def a6_trust_names(text, path, say):
    if not any(name in text for name in ("QuicCertificateCheck", "ClientTrust.System", "TrustFailure.Pin")):
        return text
    text = pinned_only(text, path)
    text, _ = code_edits(text, path, r"(?<![\w$.])TrustFailure\.Pin(?![\w$])", lambda m: "TrustFailure.Hash")
    text, _ = code_edits(text, path, r"(?<![\w$.])QuicCertificateCheck(?![\w$])", lambda m: "CertificateCheck")
    text, _ = code_edits(text, path, r"(?<![\w$.])ClientTrust\.System(?![\w$])", lambda m: "TrustedRoots.System")
    if path.endswith(".kt"):
        text = import_line(text, QUIC_TRUST + "QuicCertificateCheck", TLS + "CertificateCheck")
        s = k.view(text, path)
        if re.search(r"(?<![\w$.])ClientTrust(?![\w$])", s) is None and f"import {TLS}ClientTrust" in text:
            text = import_line(text, TLS + "ClientTrust", TLS + "TrustedRoots")
        elif "TrustedRoots." in s and re.search(r"^import com\.ditchoom\.transport\.tls\.(TrustedRoots|\*)\s*$", text, re.M) is None:
            text = k.with_import(text, TLS + "TrustedRoots")
        if "CertificateCheck" in s and re.search(r"(?<![\w$.])CertificateCheck(?![\w$])", s):
            if re.search(r"^import com\.ditchoom\.[\w.]*\.CertificateCheck\s*$|^import com\.ditchoom\.[\w.]*\.\*\s*$", text, re.M) is None and "package com.ditchoom.transport.tls" not in text:
                text = k.with_import(text, TLS + "CertificateCheck")
    return text


VERIFIERS = ("ServerCertVerifier", "ServerCertVerdict", "PeerCertificateChain")


def a7_verifier_package(text, path, say):
    if "com.ditchoom.quic.trust." not in text:
        return text
    for name in VERIFIERS:
        text = import_line(text, QUIC_TRUST + name, TLS + name)
        text, _ = code_edits(text, path, rf"com\.ditchoom\.quic\.trust\.{name}\b", lambda m, name=name: TLS + name)
    return text


def a8_http2_security(text, path, say):
    if "Http2Security" not in text:
        return text
    s = k.view(text, path)
    edits = []
    for m in re.finditer(r"(?<![\w$])(?:com\.ditchoom\.http\.h2\.server\.)?Http2Security\.Tls\s*\(", s):
        close = c.matching(s, m.end() - 1)
        parts = c.split_top(s, m.end(), close)
        if close < 0 or len(parts) != 1:
            continue
        if first_of_bind_http2(s, m.start()):
            say(m.start(), "bindHttp2(Http2Security.Tls(x), at) { handler }: the order and the handler change with it; A15 rewrites the whole call")
            continue
        edits.append((m.start(), close + 1, text[parts[0][0] : parts[0][1]]))
    for m in re.finditer(r"(?<![\w$])(?:com\.ditchoom\.http\.h2\.server\.)?Http2Security\.Cleartext(?![\w$])", s):
        if first_of_bind_http2(s, m.start()):
            say(m.start(), "bindHttp2(Http2Security.Cleartext, at) { handler }: the order and the handler change with it; A15 rewrites the whole call")
            continue
        edits.append((m.start(), m.end(), "ServerTls.Plaintext"))
    if not edits:
        return text
    text = k.apply(text, edits)
    if "ServerTls.Plaintext" in text and path.endswith(".kt"):
        text = k.with_import(text, "com.ditchoom.tcp.ServerTls")
    if path.endswith(".kt"):
        text = drop_unused_import(text, "com.ditchoom.http.h2.server.Http2Security")
    return text


def first_of_bind_http2(s, at):
    """True when the code at `at` is the first argument of a `bindHttp2(` call: the whole call is A15's, half of it is nobody's."""
    return re.search(r"(?<![\w$])bindHttp2\s*\(\s*$", s[:at]) is not None


def drop_unused_import(text, name):
    """`text` without `import name` when no code names it any more."""
    simple = name.rpartition(".")[2]
    rest = re.sub(rf"^import {re.escape(name)}[ \t]*$", "", k.strip(text), flags=re.M)
    if re.search(rf"(?<![\w$]){simple}(?![\w$])", rest):
        return text
    return re.sub(rf"^import {re.escape(name)}[ \t]*\n", "", text, flags=re.M)


def a10_accept(text, path, say):
    if not re.search(r"QuicListener|bindQuic|QuicAccept", text):
        return text
    s = k.view(text, path)
    edits = []
    for m in re.finditer(r"\.accept\(\s*\)", s):
        edits.append((m.start(), m.end(), ".accept(Deadline.UntilClosed)"))
    for m in re.finditer(r"(?<![\w$.])QuicAccept\.Closed(?![\w$])", s):
        edits.append((m.start(), m.end(), "QuicAccept.StoppedAccepting"))
    if not edits:
        return text
    text = k.apply(text, edits)
    if "Deadline.UntilClosed" in text and path.endswith(".kt"):
        text = k.with_import(text, "com.ditchoom.io.Deadline")
    return text


CLOSERS = re.compile(r"QuicConnection|Http2Connection|Http3Connection|connectQuic|connectHttp3|connectHttp2|serveHttp3|serveHttp2")


def a11_close_within(text, path, say):
    if not CLOSERS.search(text) or "Shutdown.Graceful" not in text:
        return text
    s = k.view(text, path)
    edits = []
    for m in re.finditer(r"\.close\(\s*Shutdown\.Graceful\s*\(", s):
        inner_open = m.end() - 1
        inner_close = c.matching(s, inner_open)
        outer_close = c.matching(s, m.start() + len(".close"))
        if inner_close < 0 or outer_close < 0 or s[inner_close + 1 : outer_close].strip(" \t\n,"):
            continue
        parts = c.split_top(s, inner_open + 1, inner_close)
        if not parts:
            edits.append((m.start(), outer_close + 1, ".close()"))
        elif len(parts) == 1:
            n, v = c.argument(text, *parts[0])
            if n in (None, "within"):
                edits.append((m.start(), outer_close + 1, f".close(within = {v})"))
    for m in re.finditer(r"\.close\(\s*Shutdown\.Graceful\s*\)", s):
        edits.append((m.start(), m.end(), ".close()"))
    return k.apply(text, edits) if edits else text


def a12_with_replay(text, path, say):
    if "withTrace" not in text:
        return text
    s = k.view(text, path)
    edits = []
    for m in re.finditer(r"\.withTrace\s*\(\s*(?:com\.ditchoom\.quic\.)?Tracing\.Captured\s*\(", s):
        inner_open = m.end() - 1
        inner_close = c.matching(s, inner_open)
        outer_close = c.matching(s, s.index("(", m.start()))
        if inner_close < 0 or outer_close < 0 or s[inner_close + 1 : outer_close].strip(" \t\n,"):
            continue
        parts = c.split_top(s, inner_open + 1, inner_close)
        if len(parts) != 1:
            continue
        n, v = c.argument(text, *parts[0])
        if n in (None, "capture"):
            edits.append((m.start(), outer_close + 1, f".withReplay({v})"))
    return k.apply(text, edits) if edits else text


def tcp_group(names):
    return c.tcp_calls(("connectTcp", "bindTcp", "connect", "bind"), "A2" in names, "A3" in names, "A4" in names)


def transport_group(names):
    return c.tcp_calls(("transport",), True, True, True)


k.register("A2", None, False, "connectTcp, bindTcp (and TcpConnection.connect, TcpListener.bind) without TLS: ClientTls.Plaintext / ServerTls.Plaintext written out, second; the others by name", group="tcp", builder=tcp_group)
k.register("A3", None, False, "connectTcp, bindTcp with tls = (or tls by position) beside arguments by position: tls goes second, the others by name", group="tcp", builder=tcp_group)
k.register("A4", None, False, "connectTcp, bindTcp: config (and the others) by position get their names", group="tcp", builder=tcp_group)
k.register("A5", None, False, "TcpConnection.transport(to, config, tls, options): the same as A2, A3 and A4 together", group="transport", builder=transport_group)
k.register("A6", a6_trust_names, False, "QuicCertificateCheck is CertificateCheck, ClientTrust.System is TrustedRoots.System, a PinnedOnly is a ShortLivedCertificate, TrustFailure.Pin is TrustFailure.Hash")
k.register("A7", a7_verifier_package, False, "ServerCertVerifier, ServerCertVerdict, PeerCertificateChain: com.ditchoom.transport.tls")
k.register("A8", a8_http2_security, False, "Http2Security.Tls(x) is x, Http2Security.Cleartext is ServerTls.Plaintext")
k.register("A10", a10_accept, False, "QuicListener.accept() is accept(Deadline.UntilClosed), QuicAccept.Closed is StoppedAccepting (files naming a QUIC listener only)")
k.register("A11", a11_close_within, False, "close(Shutdown.Graceful(x)) of a QUIC, HTTP/2 or HTTP/3 connection is close(within = x)")
k.register("A12", a12_with_replay, False, "withTrace(Tracing.Captured(x)) is withReplay(x)")
