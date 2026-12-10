#!/usr/bin/env python3
"""docs/migration/5.0-reorg.tsv for the 5.0 rename: the second hop (the names before the rename -> the final ones).

  migration-rows.py HOP2.tsv

HOP2.tsv is `move-packages.py --public 5.0` run on the tree before the rename (type, member and facade rows). Rows
already in the map that end at a name the rename moved are collapsed to end at the final name (4.x -> 5.0 directly);
names the map did not have (unchanged since 4.x) are added; the artifact rows end at the final artifacts.
"""
import re, sys

p = "docs/migration/5.0-reorg.tsv"
hop = {}
rows2 = [l.rstrip("\n").split("\t") for l in open(sys.argv[1]) if l.strip()]
for k, o, n in rows2:
    hop[o] = n
lines = open(p).read().split("\n")
olds = {l.split("\t")[1] for l in lines if l.count("\t") == 2}
amap = [("socket-quic-natives", "quic-quiche-natives"), ("socket-quic-sim", "quic-quiche-sim"), ("socket-quic-trace-tools", "quic-trace-tools"),
        ("socket-quic", "quic"), ("socket-tcp", "tcp"), ("socket-udp", "udp"), ("socket-loop", "transport-loop"), ("socket-network", "transport"),
        ("socket-http3", "http3"), ("socket-trace", "trace"), ("socket-testkit", "testkit"), ("socket-testsuite", "testsuite"),
        ("socket-webtransport", "webtransport")]
out = []
for l in lines:
    f = l.split("\t")
    if len(f) == 3 and f[0] in ("type", "member", "facade"):
        f[2] = hop.get(f[2], f[2])
        l = "\t".join(f)
    elif len(f) == 3 and f[0] == "artifact":
        n = f[2]
        for a, b in amap:
            n = re.sub(r"com\.ditchoom:" + a + r"\b(?!-)", "com.ditchoom:" + b, n)
        f[2] = n
        l = "\t".join(f)
    out.append(l)
while out and out[-1] == "":
    out.pop()
art = ["artifact\tcom.ditchoom:socket-network\tcom.ditchoom:transport (folded; the network-monitor bridge is in package com.ditchoom.transport.network)",
       "artifact\tcom.ditchoom:socket-http3\tcom.ditchoom:http3 (merged; its client, server and WebTransport side are packages com.ditchoom.http.h3.client/.server/.webtransport)",
       "artifact\tcom.ditchoom:socket-loop\tcom.ditchoom:transport-loop", "artifact\tcom.ditchoom:socket-trace\tcom.ditchoom:trace",
       "artifact\tcom.ditchoom:socket-testkit\tcom.ditchoom:testkit", "artifact\tcom.ditchoom:socket-testsuite\tcom.ditchoom:testsuite",
       "artifact\tcom.ditchoom:socket-webtransport\tcom.ditchoom:webtransport", "artifact\tcom.ditchoom:socket-quic-trace-tools\tcom.ditchoom:quic-trace-tools",
       "artifact\tcom.ditchoom:socket-bom\tcom.ditchoom:socket-bom (kept)"]
add = ["\t".join(r) for r in rows2 if r[1] not in olds]
open(p, "w").write("\n".join(out + art + add) + "\n")
