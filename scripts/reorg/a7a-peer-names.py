#!/usr/bin/env python3
"""A7a / DS8 (owner 12-18), script 1 of 2: the engine-side "connected / addressed" datagram names become one-peer / any-peer.

  ConnectedDatagram{Channel,Sink,Source}   -> OnePeerDatagram...      AddressedDatagram{Channel,Sink,Source} -> AnyPeerDatagram...
  Connected|Addressed{Nio,Node,IoUring,Posix,Nw}DatagramChannel, Memory{Connected,Addressed}DatagramChannel
  NonSuspending{Connected,Addressed}Send, Owned{Connected,Addressed} (udp's private owner wrappers)
  Peering.Connected / Peering.Unconnected -> Peering.OnePeer / Peering.AnyPeer (the Peering definition lines are edited by hand)

Word-bounded, so `ConnectionState.Connected`, `QuicConnected` and prose are untouched. Prints the counts. Re-run from a clean checkout.
"""
import os, re, subprocess

ROOT = subprocess.check_output(["git", "rev-parse", "--show-toplevel"], text=True).strip()
os.chdir(ROOT)
FROZEN = re.compile(r"^docs/(reorg|migration|rfc)/|^docs/perf-log|^scripts/reorg/|/build/|\.api$")
RULES = []
for kind, new in (("Connected", "OnePeer"), ("Addressed", "AnyPeer")):
    for suffix in ("Channel", "Sink", "Source"):
        RULES.append((f"{kind}Datagram{suffix}", f"{new}Datagram{suffix}"))
    for engine in ("Nio", "Node", "IoUring", "Posix", "Nw"):
        RULES.append((f"{kind}{engine}DatagramChannel", f"{new}{engine}DatagramChannel"))
    RULES.append((f"Memory{kind}DatagramChannel", f"Memory{new}DatagramChannel"))
    RULES.append((f"NonSuspending{kind}Send", f"NonSuspending{new}Send"))
    RULES.append((f"Owned{kind}", f"Owned{new}"))
RULES.append((r"Peering\.Connected", "Peering.OnePeer"))
RULES.append((r"Peering\.Unconnected", "Peering.AnyPeer"))
files = lines = 0
for p in subprocess.check_output(["git", "ls-files", "*.kt", "*.kts", "*.md", "baseline-prof.txt"], text=True).split("\n"):
    if not p or FROZEN.search(p) or not os.path.isfile(p):
        continue
    s = open(p, encoding="utf-8").read()
    o = s
    for old, new in RULES:
        s = re.sub(rf"(?<!\w){old}\b", new, s)
    if s != o:
        open(p, "w", encoding="utf-8").write(s)
        files += 1
        lines += sum(1 for a, b in zip(o.split("\n"), s.split("\n")) if a != b)
print(files, "files,", lines, "lines")
