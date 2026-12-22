#!/usr/bin/env python3
"""Converts HTTP/3 server handlers from the old exchange (`response.send(..)`, `request.path`, `request.method`, `request.headers`)
to the shared lane's (`respond(h3Head(..), ..)`, `request.head.target`, `request.head.method`, `request.head.fields`).

Only text inside a handler lambda is rewritten: the lambda after `onRequest =`, `Http3RequestHandler =` or `Http3RequestFilter =`.
Also rewrites the import of the moved `Responded`. Re-run it on a branch that still has the old API; it changes nothing twice.

    python3 scripts/convert-h3-server-handlers.py [root]
"""
import os
import re
import sys

root = sys.argv[1] if len(sys.argv) > 1 else "."
# .ci is not scanned: the consumer smoke builds against the PUBLISHED artifacts, whose API is still the old one.
SCAN = ["http3", "testsuite", "webtransport-testkit", "webtransport", "quic-quiche/src", "docs", "benchmarks", "http-testkit", "http"]
OPENERS = re.compile(r"(onRequest\s*=\s*|Http3RequestHandler\s*=\s*|Http3RequestFilter\s*=\s*|->\s*Responded\s*=\s*)\{")


def balanced(text, start, open_ch, close_ch):
    """Index just past the group that opens at text[start]; strings and comments are not special: the sources scanned keep braces matched."""
    depth = 0
    i = start
    while i < len(text):
        c = text[i]
        if c == open_ch:
            depth += 1
        elif c == close_ch:
            depth -= 1
            if depth == 0:
                return i + 1
        i += 1
    return -1


def split_args(args):
    out, depth, cur = [], 0, ""
    for c in args:
        if c in "([{":
            depth += 1
        elif c in ")]}":
            depth -= 1
        if c == "," and depth == 0:
            out.append(cur.strip())
            cur = ""
        else:
            cur += c
    if cur.strip():
        out.append(cur.strip())
    return out


def convert_sends(body):
    out, i = "", 0
    pat = re.compile(r"(?<![\w.])response\.send\(")
    while True:
        m = pat.search(body, i)
        if not m:
            return out + body[i:]
        end = balanced(body, m.end() - 1, "(", ")")
        args = split_args(body[m.end():end - 1])
        out += body[i:m.start()]
        if len(args) == 1:
            out += f"respond(h3Head({args[0]}))"
        elif len(args) == 2:
            out += f"respond(h3Head({args[0]}, {args[1]}))"
        elif len(args) == 3:
            out += f"respond(h3Head({args[0]}, {args[1]}), {args[2]})"
        else:
            out += body[m.start():end]
        i = end


def convert_handler(body):
    body = convert_sends(body)
    # What the shared lane has no verb for (sendHeaders, writeBody, finish, reset with a Long, answeredBefore) stays on the HTTP/3 response.
    body = re.sub(r"(?<![\w.])response\.", "h3Response.", body)
    body = re.sub(r"(?<![\w.])request\.path\b", "request.head.target", body)
    body = re.sub(r"(?<![\w.])request\.method\b", "request.head.method", body)
    body = re.sub(r"(?<![\w.])request\.headers\b", "request.head.fields", body)
    return body


CALL = re.compile(r"(?<![\w])(serveHttp3|serverOver|serveRequest)\b")


def next_region(text, i):
    """The next handler region at or after i as (start, end): a lambda after `onRequest =` and friends, or a whole call of a helper
    that takes a handler (`serveHttp3(..) { }`, `serverOver(..) { }`, `serveRequest(.., { })`) with its trailing lambda."""
    best = None
    m = OPENERS.search(text, i)
    if m:
        brace = m.end() - 1
        end = balanced(text, brace, "{", "}")
        if end > 0:
            best = (brace, end)
    c = CALL.search(text, i)
    while c:
        j = c.end()
        end = j
        if text[j:j + 1] == "(":
            end = balanced(text, j, "(", ")")
            if end < 0:
                break
        rest = re.match(r"\s*\{", text[end:])
        if rest:
            end = balanced(text, end + rest.end() - 1, "{", "}")
            if end < 0:
                break
        if end > j and (best is None or c.start() < best[0]):
            best = (c.start(), end)
        if best is not None and best[0] <= c.start():
            break
        c = CALL.search(text, c.end())
    return best


def convert(text, path=""):
    out, i = "", 0
    while True:
        region = next_region(text, i)
        if region is None:
            out += text[i:]
            break
        start, end = region
        out += text[i:start] + convert_handler(text[start:end])
        i = end
    out = out.replace("import com.ditchoom.http.h3.server.Responded\n", "import com.ditchoom.http.Responded\n")
    if "h3Head(" in out and not path.startswith("http3/"):
        # Outside :http3 there is no test helper: the head is written out.
        out = re.sub(r"\bh3Head\(((?:[^(),]|\([^()]*\))+?)(?:, ((?:[^(),]|\([^()]*\))+))?\)",
                     lambda m: f"ResponseHead({m.group(1)}, HttpVersion.Http3, {m.group(2) or 'Fields.Empty'})", out)
        for imp in ["com.ditchoom.http.HttpVersion", "com.ditchoom.http.ResponseHead", "com.ditchoom.sansio.Fields"]:
            if f"import {imp}\n" not in out:
                out = re.sub(r"^(import [^\n]*\n)", f"import {imp}\n\\1", out, count=1, flags=re.M)
    if "h3Head(" in out:
        pkg = re.search(r"^package ([\w.]+)", out, re.M)
        imp = "com.ditchoom.http.h3.h3Head"
        if pkg and pkg.group(1) != "com.ditchoom.http.h3" and f"import {imp}\n" not in out:
            out = re.sub(r"^(import [^\n]*\n)", f"import {imp}\n\\1", out, count=1, flags=re.M)
    if "h3Response." in out:
        imp = "com.ditchoom.http.h3.server.h3Response"
        pkg = re.search(r"^package ([\w.]+)", out, re.M)
        if pkg and pkg.group(1) != "com.ditchoom.http.h3.server" and f"import {imp}\n" not in out:
            out = re.sub(r"^(import [^\n]*\n)", f"import {imp}\n\\1", out, count=1, flags=re.M)
    return out


changed = 0
for top in SCAN:
    for dp, dn, fn in os.walk(os.path.join(root, top)):
        if "/build" in dp or "/node_modules" in dp:
            continue
        for f in fn:
            if not f.endswith(".kt"):
                continue
            p = os.path.join(dp, f)
            s = open(p).read()
            if not re.search(r"onRequest|Http3Request|h3\.server\.Responded|serveHttp3|serverOver|serveRequest", s):
                continue
            t = convert(s, os.path.relpath(p, root))
            if t != s:
                open(p, "w").write(t)
                changed += 1
print(f"{changed} files changed")
