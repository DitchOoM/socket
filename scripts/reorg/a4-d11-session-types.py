#!/usr/bin/env python3
"""A4 / D11: the session-level WebTransport types that name no QUIC and no HTTP/3 type leave `http3` for `webtransport`.

Moved (package com.ditchoom.http.h3.webtransport -> com.ditchoom.webtransport):
  WebTransportStreamCode.kt  (WebTransportAppErrorCode, WebTransportStreamCode)
  WebTransportDelivery.kt    (WebTransportStreamDelivery, WebTransportDatagramSendDelivery)

Every other file of http3's `webtransport` package names QuicStreamId / the quic seams / Http3 settings or QPACK fields, so it is the
HTTP/3 mapping (or both mapping and session in one) and stays; the module `webtransport` depends on http-core + io, not on quic.
Imports follow: a file that used a moved type from the same package now imports it. Rows go to docs/migration/5.0-reorg.tsv.
Re-run from a clean checkout.
"""
import os, re, subprocess

ROOT = subprocess.check_output(["git", "rev-parse", "--show-toplevel"], text=True).strip()
os.chdir(ROOT)

OLD_PKG = "com.ditchoom.http.h3.webtransport"
NEW_PKG = "com.ditchoom.webtransport"
FROM = "http3/src/commonMain/kotlin/com/ditchoom/http/h3/webtransport/"
TO = "webtransport/src/commonMain/kotlin/com/ditchoom/webtransport/"
MOVES = {
    "WebTransportStreamCode.kt": ["WebTransportAppErrorCode", "WebTransportStreamCode"],
    "WebTransportDelivery.kt": ["WebTransportStreamDelivery", "WebTransportDatagramSendDelivery"],
}
symbols = [s for v in MOVES.values() for s in v]

for f in MOVES:
    subprocess.check_call(["git", "mv", FROM + f, TO + f])
    s = open(TO + f).read()
    s = s.replace("package " + OLD_PKG, "package " + NEW_PKG, 1)
    open(TO + f, "w").write(s)

files = subprocess.check_output(["git", "ls-files", "*.kt", "*.md"], text=True).split("\n")
files += [TO + f for f in MOVES]
for p in files:
    if not p or p.startswith("docs/migration") or not os.path.exists(p):
        continue
    s = open(p, encoding="utf-8").read()
    o = s
    in_old_pkg = re.search(r"^package " + re.escape(OLD_PKG) + r"$", s, re.M) is not None
    for sym in symbols:
        s = s.replace("import %s.%s\n" % (OLD_PKG, sym), "import %s.%s\n" % (NEW_PKG, sym))
        s = s.replace(OLD_PKG + "." + sym, NEW_PKG + "." + sym)
        if in_old_pkg and re.search(r"(?<![\w.])" + sym + r"\b", s) and ("import %s.%s\n" % (NEW_PKG, sym)) not in s \
                and not os.path.basename(p) in MOVES:
            s = re.sub(r"^(package [^\n]+\n\n)", r"\1import %s.%s\n" % (NEW_PKG, sym), s, count=1, flags=re.M)
    # moved files used each other's / the other's types: nothing else to import
    if s != o:
        open(p, "w", encoding="utf-8").write(s)
        print("edit", p)

# migration rows: what each moved type was, and where it is now (earlier rows end at the 5.0 http3 home; they point on)
path = "docs/migration/5.0-reorg.tsv"
rows = open(path).read().split("\n")
out = []
for r in rows:
    for sym in symbols:
        r = r.replace("\t" + OLD_PKG + "." + sym + "\n", "\t" + NEW_PKG + "." + sym + "\n")
        if r.endswith("\t" + OLD_PKG + "." + sym):
            r = r[: -len(OLD_PKG + "." + sym)] + NEW_PKG + "." + sym
    out.append(r)
text = "\n".join(out)
if not text.endswith("\n"):
    text += "\n"
for f, syms in MOVES.items():
    for sym in syms:
        text += "type\t%s.%s\t%s.%s (alpha10 A4, D11: session vocabulary naming no QUIC or HTTP/3 type lives in webtransport; the HTTP/3 mapping stays in http3)\n" % (OLD_PKG, sym, NEW_PKG, sym)
text += "type\t%s.WebTransportFailure\t%s.WebTransportFailure (alpha10 A4: http3's copy, used by nothing but its own test, is deleted; the neutral failure tree is the one)\n" % (OLD_PKG, NEW_PKG)
open(path, "w").write(text)
