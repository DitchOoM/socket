#!/usr/bin/env python3
"""B4 / D7 ALPN revised (owner 12-20): a protocol's ALPN name lives in the module that BINDS it to a TLS transport.

  ApplicationProtocol.Http3 -> com.ditchoom.http.h3.Http3Alpn      (http3, beside ConnectHttp3 / BindHttp3)
  ApplicationProtocol.Http2 -> com.ditchoom.http.client.Http2Alpn  (http, the client binding)
  ApplicationProtocol.Http1 -> com.ditchoom.http.client.Http1Alpn  (http, the client binding)

`ApplicationProtocol` stays in the root TLS contract; its three constants go. http-core / http1 / http2 never learn ALPN.
Modules that cannot see the binding (root, tcp, quic, quic-quiche, udp, benchmarks, footprint probes) write
`ApplicationProtocol("h3")` etc. (tests and KDoc samples only: no main code in those modules used the constants).
Re-run from a clean checkout.
"""
import os, re, subprocess

ROOT = subprocess.check_output(["git", "rev-parse", "--show-toplevel"], text=True).strip()
os.chdir(ROOT)

NAMES = {"Http1": "http/1.1", "Http2": "h2", "Http3": "h3"}
FILE = "src/commonMain/kotlin/com/ditchoom/transport/tls/ApplicationProtocol.kt"
files = subprocess.check_output(["git", "ls-files", "*.kt", "*.kts", "*.md"], text=True).split("\n")
edits = 0
for p in files:
    if not p or p == FILE or p.startswith("docs/") or not os.path.exists(p):
        continue
    s = open(p, encoding="utf-8").read()
    o = s
    in_http3 = p.startswith("http3/")
    in_http = p.startswith("http/")
    if in_http3:
        s = s.replace("ApplicationProtocol.Http3", "Http3Alpn")
        if "Http3Alpn" in s and not re.search(r"^package com\.ditchoom\.http\.h3$", s, re.M) \
                and "import com.ditchoom.http.h3.Http3Alpn" not in s:
            s = re.sub(r"^(import [^\n]+\n)", r"import com.ditchoom.http.h3.Http3Alpn\n\1", s, count=1, flags=re.M)
    if in_http:
        for k, cls in (("Http1", "Http1Alpn"), ("Http2", "Http2Alpn")):
            s = s.replace("ApplicationProtocol." + k, cls)
    # everything left: neutral literal
    for k, v in NAMES.items():
        s = s.replace("ApplicationProtocol." + k, 'ApplicationProtocol("%s")' % v)
    # KDoc prose mentions of bare constants in withApplicationProtocols samples
    s = s.replace("withApplicationProtocols(Http2, Http1)",
                  'withApplicationProtocols(ApplicationProtocol("h2"), ApplicationProtocol("http/1.1"))')
    if s != o:
        # drop an ApplicationProtocol import left unused
        body = re.sub(r"^import [^\n]*\n", "", s, flags=re.M)
        if not re.search(r"\bApplicationProtocol\b", body):
            s = re.sub(r"^import com\.ditchoom\.transport\.tls\.ApplicationProtocol\n", "", s, flags=re.M)
        open(p, "w", encoding="utf-8").write(s)
        edits += 1
        print("edit", p)

# the binding homes
os.makedirs("http3/src/commonMain/kotlin/com/ditchoom/http/h3", exist_ok=True)
open("http3/src/commonMain/kotlin/com/ditchoom/http/h3/Http3Alpn.kt", "w").write('''package com.ditchoom.http.h3

import com.ditchoom.transport.tls.ApplicationProtocol

/** HTTP/3's ALPN name, "h3" (RFC 9114 section 3.1): what [com.ditchoom.http.h3.client.connectHttp3] offers and `bindHttp3` accepts over QUIC. */
public val Http3Alpn: ApplicationProtocol = ApplicationProtocol("h3")
''')
open("http/src/commonMain/kotlin/com/ditchoom/http/client/HttpAlpn.kt", "w").write('''package com.ditchoom.http.client

import com.ditchoom.transport.tls.ApplicationProtocol

/** HTTP/1.1's ALPN name, "http/1.1" (RFC 7301 section 6): what a client offers when it opens TCP with TLS for HTTP/1.1. */
public val Http1Alpn: ApplicationProtocol = ApplicationProtocol("http/1.1")

/** HTTP/2's ALPN name, "h2" (RFC 9113 section 3.2): what a client offers when it opens TCP with TLS for HTTP/2. */
public val Http2Alpn: ApplicationProtocol = ApplicationProtocol("h2")
''')

s = open(FILE, encoding="utf-8").read()
s = re.sub(r'        /\*\* HTTP/2 over TLS.*?val Http3: ApplicationProtocol = ApplicationProtocol\("h3"\)\n\n', "", s, flags=re.S)
s = s.replace("such as [Http2] or [Http1]", 'such as `ApplicationProtocol("h2")`')
open(FILE, "w", encoding="utf-8").write(s)

# migration rows
rows = [
    ("member", "com.ditchoom.transport.tls.ApplicationProtocol.Http3", "com.ditchoom.http.h3.Http3Alpn (in http3; elsewhere write ApplicationProtocol(\"h3\"))"),
    ("member", "com.ditchoom.transport.tls.ApplicationProtocol.Http2", "com.ditchoom.http.client.Http2Alpn (in http; elsewhere write ApplicationProtocol(\"h2\"))"),
    ("member", "com.ditchoom.transport.tls.ApplicationProtocol.Http1", "com.ditchoom.http.client.Http1Alpn (in http; elsewhere write ApplicationProtocol(\"http/1.1\"))"),
]
t = open("docs/migration/5.0-reorg.tsv", encoding="utf-8").read()
if not t.endswith("\n"):
    t += "\n"
t += "".join("\t".join(r) + "\n" for r in rows)
open("docs/migration/5.0-reorg.tsv", "w", encoding="utf-8").write(t)
print("edited files:", edits)
