#!/usr/bin/env python3
"""A1 / D7 (owner 12-19), name 2 of 4: io's UDP-named observer types become datagram-named.

  com.ditchoom.io.datagram.Udp          -> DatagramLayer    (the layer object; its display name "Udp" -> "Datagram")
  com.ditchoom.io.datagram.UdpObserved  -> DatagramObserved
  com.ditchoom.io.datagram.UdpLoopLate  -> DatagramLoopLate

Only files in package com.ditchoom.io.datagram, or that import one of the names, are touched: `Udp` is also a word in
unrelated places (kernel counter names, a replay Frame case). Re-run from a clean checkout.
"""
import os, re, subprocess

ROOT = subprocess.check_output(["git", "rev-parse", "--show-toplevel"], text=True).strip()
os.chdir(ROOT)
FROZEN = re.compile(r"^docs/(reorg|migration|rfc)/|^docs/perf-log|^scripts/reorg/|/build/")
RENAMES = [("UdpObserved", "DatagramObserved"), ("UdpLoopLate", "DatagramLoopLate"), ("Udp", "DatagramLayer")]
n = 0
for p in subprocess.check_output(["git", "ls-files", "*.kt"], text=True).split("\n"):
    if not p or FROZEN.search(p):
        continue
    s = open(p, encoding="utf-8").read()
    if not (re.search(r"^package com\.ditchoom\.io\.datagram$", s, re.M) or re.search(r"^import com\.ditchoom\.io\.datagram\.Udp(Observed|LoopLate)?$", s, re.M)):
        continue
    o = s
    for old, new in RENAMES:
        s = re.sub(rf'(?<![\w."]){old}\b(?!:)', new, s)
    for old, new in RENAMES:
        s = re.sub(rf"^import com\.ditchoom\.io\.datagram\.{old}$", f"import com.ditchoom.io.datagram.{new}", s, flags=re.M)
    s = s.replace('Layer<DatagramObserved>("Udp"', 'Layer<DatagramObserved>("Datagram"')
    if s != o:
        open(p, "w", encoding="utf-8").write(s)
        n += 1
print(n, "files")
