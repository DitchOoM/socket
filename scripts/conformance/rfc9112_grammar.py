#!/usr/bin/env python3
"""Emits http1/src/commonTest/.../Rfc9112Vectors.kt: rows derived from the ABNF of RFC 9112 (and the RFC 9110 productions it uses).

Usage: python3 -I scripts/conformance/rfc9112_grammar.py <out file>
Each production is exercised by what it admits and what it forbids: one row per character class member of token, field-vchar,
obs-text, the request-line and status-line forms, the version, chunk-size, chunk-ext and Content-Length digits. A row is the bytes of
one whole message and whether the grammar says a recipient accepts it. Re-run to regenerate.
"""
import sys

out = sys.argv[1]
TCHAR = "!#$%&'*+-.^_`|~" + "".join(chr(c) for c in range(0x30, 0x3A)) + "".join(chr(c) for c in range(0x41, 0x5B)) + "".join(chr(c) for c in range(0x61, 0x7B))
SPECIAL = "!#$%&'*+-.^_`|~"
rows = []  # (section, rule, kind, input, accepts)
REQ = "GET / HTTP/1.1\r\nHost: h\r\n\r\n"


def req(section, rule, text, ok):
    rows.append((section, rule, "request", text, ok))


def res(section, rule, text, ok):
    rows.append((section, rule, "response", text, ok))


def name(c):
    return "%02x" % ord(c)


# RFC 9110 5.6.2: token = 1*tchar
for c in SPECIAL + "A" + "z" + "0":
    req("9110 5.6.2", "method tchar %s" % name(c), "G%sT / HTTP/1.1\r\nHost: h\r\n\r\n" % c, True)
    req("9110 5.6.2", "field-name tchar %s" % name(c), "GET / HTTP/1.1\r\nHost: h\r\nX%sY: v\r\n\r\n" % c, True)
bad_token = [chr(c) for c in range(0x00, 0x21) if chr(c) not in "\r\n \t"] + list('"(),/:;<=>?@[\\]{}') + ["\x7f", "\x80", "\xa0", "\xff"]
for c in bad_token:
    if c == ":":
        continue
    req("9110 5.6.2", "method non-tchar %s" % name(c), "G%sT / HTTP/1.1\r\nHost: h\r\n\r\n" % c, False)
    req("9110 5.6.2", "field-name non-tchar %s" % name(c), "GET / HTTP/1.1\r\nHost: h\r\nX%sY: v\r\n\r\n" % c, False)
req("9110 5.6.2", "empty field-name", "GET / HTTP/1.1\r\nHost: h\r\n: v\r\n\r\n", False)
req("9110 5.6.2", "empty method", " / HTTP/1.1\r\nHost: h\r\n\r\n", False)

# RFC 9110 5.5: field-value = *field-content; field-vchar = VCHAR / obs-text; SP and HTAB allowed inside
for c in [chr(x) for x in range(0x21, 0x7F)]:
    req("9110 5.5", "field-value vchar %s" % name(c), "GET / HTTP/1.1\r\nHost: h\r\nX: a%sb\r\n\r\n" % c, True)
for c in ["\x80", "\xa0", "\xff"]:
    req("9110 5.5", "field-value obs-text %s" % name(c), "GET / HTTP/1.1\r\nHost: h\r\nX: a%sb\r\n\r\n" % c, True)
for c in [chr(x) for x in range(0x00, 0x20) if chr(x) not in "\t"] + ["\x7f"]:
    req("9110 5.5", "field-value control %s" % name(c), "GET / HTTP/1.1\r\nHost: h\r\nX: a%sb\r\n\r\n" % c, False)
req("9110 5.5", "field-value inner SP and HTAB", "GET / HTTP/1.1\r\nHost: h\r\nX: a \t b\r\n\r\n", True)
req("9110 5.5", "empty field-value", "GET / HTTP/1.1\r\nHost: h\r\nX:\r\n\r\n", True)

# RFC 9112 5: field-line = field-name ":" OWS field-value OWS
req("9112 5", "no OWS after the colon", "GET / HTTP/1.1\r\nHost: h\r\nX:v\r\n\r\n", True)
req("9112 5", "SP after the colon", "GET / HTTP/1.1\r\nHost: h\r\nX: v\r\n\r\n", True)
req("9112 5", "HTAB after the colon", "GET / HTTP/1.1\r\nHost: h\r\nX:\tv\r\n\r\n", True)
req("9112 5", "OWS on both sides", "GET / HTTP/1.1\r\nHost: h\r\nX: \t v \t\r\n\r\n", True)
req("9112 5.1", "SP between field-name and colon", "GET / HTTP/1.1\r\nHost: h\r\nX : v\r\n\r\n", False)
req("9112 5.1", "HTAB between field-name and colon", "GET / HTTP/1.1\r\nHost: h\r\nX\t: v\r\n\r\n", False)
req("9112 5.2", "obs-fold with SP", "GET / HTTP/1.1\r\nHost: h\r\nX: a\r\n b\r\n\r\n", False)
req("9112 5.2", "obs-fold with HTAB", "GET / HTTP/1.1\r\nHost: h\r\nX: a\r\n\tb\r\n\r\n", False)
req("9112 2.2", "bare LF as a line end", "GET / HTTP/1.1\r\nHost: h\nX: v\r\n\r\n", False)
req("9112 2.2", "bare CR in a value", "GET / HTTP/1.1\r\nHost: h\r\nX: a\rb\r\n\r\n", False)

# RFC 9112 3: request-line = method SP request-target SP HTTP-version
req("9112 3", "one SP between the parts", REQ, True)
req("9112 3", "two SP after the method", "GET  / HTTP/1.1\r\nHost: h\r\n\r\n", False)
req("9112 3", "two SP before the version", "GET /  HTTP/1.1\r\nHost: h\r\n\r\n", False)
req("9112 3", "HTAB between the parts", "GET\t/\tHTTP/1.1\r\nHost: h\r\n\r\n", False)
req("9112 3", "SP at the end of the line", "GET / HTTP/1.1 \r\nHost: h\r\n\r\n", False)
req("9112 3", "SP at the start of the line", " GET / HTTP/1.1\r\nHost: h\r\n\r\n", False)
req("9112 3", "no version (HTTP/0.9 shape)", "GET /\r\n\r\n", False)
req("9112 2.2", "one empty line before the request-line", "\r\n" + REQ, True)
req("9112 2.2", "two empty lines before the request-line", "\r\n\r\n" + REQ, True)

# RFC 9112 2.3: HTTP-version = HTTP-name "/" DIGIT "." DIGIT
for v, ok in [("HTTP/1.1", True), ("HTTP/1.0", True), ("HTTP/1.2", True), ("HTTP/1.9", True), ("HTTP/2.0", False), ("HTTP/0.9", False), ("HTTP/1", False),
              ("HTTP/1.", False), ("HTTP/.1", False), ("HTTP/1.10", False), ("HTTP/11.1", False), ("HTTP/01.1", False), ("HTTP/1.a", False),
              ("http/1.1", False), ("Http/1.1", False), ("HTTP /1.1", False), ("HTTP/ 1.1", False), ("HTTPS/1.1", False), ("HTTP-1.1", False), ("HTTP/1,1", False)]:
    req("9112 2.3", "request version %s" % v.replace(" ", "_"), "GET / %s\r\nHost: h\r\n\r\n" % v, ok)
    res("9112 2.3", "response version %s" % v.replace(" ", "_"), "%s 200 OK\r\nContent-Length: 0\r\n\r\n" % v, ok)

# RFC 9112 3.2: request-target forms
for t, m, ok, why in [("/", "GET", True, "origin-form root"), ("/a/b?c=d&e=f", "GET", True, "origin-form with query"), ("/%41%2f", "GET", True, "pct-encoded"),
                      ("/a?b?c", "GET", True, "query may hold ?"), ("//a", "GET", True, "empty first segment"), ("/a b", "GET", False, "SP inside the target"),
                      ("/a%zz", "GET", False, "malformed pct-encoding"), ("/a%4", "GET", False, "truncated pct-encoding"), ("/a#b", "GET", False, "fragment"),
                      ("/é", "GET", False, "obs-text in the target"), ("/a\x01", "GET", False, "control in the target"), ("a", "GET", False, "no leading slash"),
                      ("http://h/p", "GET", True, "absolute-form"), ("http://h", "GET", True, "absolute-form no path"), ("*", "OPTIONS", True, "asterisk-form with OPTIONS"),
                      ("*", "GET", False, "asterisk-form with GET"), ("h:80", "CONNECT", True, "authority-form with CONNECT"), ("h", "CONNECT", False, "authority-form without port"),
                      ("/", "CONNECT", False, "origin-form with CONNECT"), ("h:80", "GET", True, "scheme-only absolute-URI h:80 (not an authority-form: GET has none)"), ("[::1]:80", "CONNECT", True, "authority-form IPv6")]:
    req("9112 3.2", "target %s" % why, "%s %s HTTP/1.1\r\nHost: h\r\n\r\n" % (m, t), ok)

# RFC 9112 3.2 / RFC 9110 7.2: Host
req("9112 3.2", "Host present", REQ, True)
req("9112 3.2", "Host absent in HTTP/1.1", "GET / HTTP/1.1\r\n\r\n", False)
req("9112 3.2", "Host absent in HTTP/1.0", "GET / HTTP/1.0\r\n\r\n", True)
req("9112 3.2", "two Host fields", "GET / HTTP/1.1\r\nHost: a\r\nHost: b\r\n\r\n", False)
req("9112 3.2", "Host with userinfo", "GET / HTTP/1.1\r\nHost: u@h\r\n\r\n", False)
req("9112 3.2", "Host with port", "GET / HTTP/1.1\r\nHost: h:8080\r\n\r\n", True)
req("9112 3.2", "Host empty", "GET / HTTP/1.1\r\nHost:\r\n\r\n", True)

# RFC 9110 8.6 / RFC 9112 6.2: Content-Length = 1*DIGIT
for v, ok in [("0", True), ("5", True), ("007", True), ("5, 5", True), ("5,5", True), (",5", True), ("5,", True), ("", False), ("+5", False), ("-5", False), ("5.0", False), ("0x5", False),
              ("5 5", False), ("5, 6", False), ("1e3", False), ("99999999999999999999", False)]:
    body = "x" * 5 if v in ("5", "5, 5", "5,5", ",5", "5,") else ""
    req("9112 6.2", "Content-Length %s" % (v.replace(" ", "_") or "empty"), "POST / HTTP/1.1\r\nHost: h\r\nContent-Length: %s\r\n\r\n%s" % (v, body), ok)
    res("9112 6.2", "response Content-Length %s" % (v.replace(" ", "_") or "empty"), "HTTP/1.1 200 OK\r\nContent-Length: %s\r\n\r\n%s" % (v, body), ok)

# RFC 9112 6.1: Transfer-Encoding and chunked
req("9112 6.1", "Transfer-Encoding chunked", "POST / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n", True)
req("9112 6.1", "Transfer-Encoding Chunked (case-insensitive)", "POST / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: Chunked\r\n\r\n0\r\n\r\n", True)
req("9112 6.1", "Transfer-Encoding with Content-Length", "POST / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\nContent-Length: 4\r\n\r\n0\r\n\r\n", False)
req("9112 6.1", "Transfer-Encoding chunked not last", "POST / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked, gzip\r\n\r\n0\r\n\r\n", False)
req("9112 6.1", "Transfer-Encoding chunked in HTTP/1.0", "POST / HTTP/1.0\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n", False)

# RFC 9112 7.1: chunk = chunk-size [ chunk-ext ] CRLF chunk-data CRLF ; chunk-size = 1*HEXDIG
CH = "POST / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\n"
for size, data, ok in [("1", "a", True), ("a", "a" * 10, True), ("A", "a" * 10, True), ("0a", "a" * 10, True), ("00000001", "a", True), ("f", "a" * 15, True),
                       ("g", "a", False), ("-1", "a", False), ("+1", "a", False), ("0x1", "a", False), ("", "a", False), (" 1", "a", False), ("1 ", "a", False),
                       ("ffffffffffffffffff", "a", False), ("1.0", "a", False)]:
    req("9112 7.1", "chunk-size %s" % (size.replace(" ", "_") or "empty"), CH + "%s\r\n%s\r\n0\r\n\r\n" % (size, data), ok)
for ext, ok in [(";a", True), (";a=b", True), (';a="b c"', True), (';a="b\\"c"', True), (";a=b;c=d", True), (";a=", False), (";=b", False), (";", False),
                ('; a=b', True), (';a =b', True), (';a= b', True), (';a="b', False), (";a=b c", False), (";a=\x01", False)]:
    req("9112 7.1.1", "chunk-ext %s" % ext.replace(" ", "_").replace("\x01", "ctl"), CH + "1%s\r\na\r\n0\r\n\r\n" % ext, ok)
req("9112 7.1", "chunk-data longer than the size", CH + "1\r\nab\r\n0\r\n\r\n", False)
req("9112 7.1", "chunk-data shorter than the size (the size reads on)", CH + "2\r\na\r\n0\r\n\r\n", False)
req("9112 7.1", "chunk-size line ends in bare LF", CH + "1\na\r\n0\r\n\r\n", False)
req("9112 7.1", "last-chunk with a trailer field", CH + "0\r\nX: v\r\n\r\n", True)
req("9112 7.1.2", "trailer field with obs-fold", CH + "0\r\nX: a\r\n b\r\n\r\n", False)
req("9112 7.1.2", "trailer field with a bad name", CH + "0\r\nX Y: v\r\n\r\n", False)
req("9112 7.1", "several chunks", CH + "1\r\na\r\n2\r\nbc\r\n0\r\n\r\n", True)

# RFC 9112 4: status-line = HTTP-version SP status-code SP [ reason-phrase ]
for code, ok in [("200", True), ("100", True), ("599", True), ("099", False), ("99", False), ("1000", False), ("20", False), ("abc", False), ("2a0", False), ("-20", False), ("+20", False), ("", False)]:
    res("9112 4", "status-code %s" % (code or "empty"), "HTTP/1.1 %s OK\r\nContent-Length: 0\r\n\r\n" % code, ok)
for reason, ok in [("OK", True), ("", True), ("Not Found", True), ("a\tb", True), ("é", True), ("a\x01b", False), ("a\x7fb", False)]:
    res("9112 4", "reason-phrase %s" % (reason.replace("\t", "HTAB").replace("\x01", "ctl").replace("\x7f", "del") or "empty"), "HTTP/1.1 200 %s\r\nContent-Length: 0\r\n\r\n" % reason, ok)
res("9112 4", "no SP after the status-code", "HTTP/1.1 200\r\nContent-Length: 0\r\n\r\n", False)
res("9112 4", "two SP after the version", "HTTP/1.1  200 OK\r\nContent-Length: 0\r\n\r\n", False)
res("9112 4", "status-line then field-line with SP before colon", "HTTP/1.1 200 OK\r\nContent-Length : 0\r\n\r\n", False)

seen = set()
for r in rows:
    key = (r[1], r[2])
    assert key not in seen, key
    seen.add(key)


def lit(text):
    o = []
    for c in text:
        if c in '"\\$':
            o.append("\\" + c)
        elif 0x20 <= ord(c) < 0x7F:
            o.append(c)
        else:
            o.append("\\u%04x" % ord(c))
    return "".join(o)


with open(out, "w") as w:
    w.write("// GENERATED by scripts/conformance/rfc9112_grammar.py from the ABNF of RFC 9112 and RFC 9110. Do not edit; re-run.\n")
    w.write("// Third-party notice: THIRD_PARTY_NOTICES/ietf-rfc.md\n")
    w.write("package com.ditchoom.http.h1\n\n")
    w.write("/** One grammar row: a whole message ([input], one char a byte), the RFC section of its production, and whether the grammar admits it. */\n")
    w.write("internal class GrammarVector(\n    val section: String,\n    val rule: String,\n    val response: Boolean,\n    val input: String,\n    val admitted: Boolean,\n)\n\n")
    w.write("internal val rfc9112Grammar: List<GrammarVector> =\n    listOf(\n")
    for section, rule, kind, text, ok in rows:
        w.write('        GrammarVector("%s", "%s", %s, "%s", %s),\n' % (section, lit(rule), "true" if kind == "response" else "false", lit(text), "true" if ok else "false"))
    w.write("    )\n")
print(len(rows), "rows")
