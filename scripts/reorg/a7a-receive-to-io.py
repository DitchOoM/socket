#!/usr/bin/env python3
"""A7a / DS8, script 2 of 2: the datagram receive types move from udp (and root) into io, where `Datagrams` shares them.

  com.ditchoom.udp.{ReceivedDatagram, ReceiveStep, DatagramHandler, DatagramLender, ConcurrentReceiveException, receive, receiveEach}
  com.ditchoom.udp.UdpReceive                  -> com.ditchoom.io.datagram.DatagramReceiveResult (the script first wrote DatagramReceive, which quic also names; a later hand edit renamed it)
  com.ditchoom.transport.{LocalAddress, DatagramCloseReason} -> com.ditchoom.io.datagram.*
  (all become @ExperimentalIoApi / @InternalIoApi; the old annotations stay for what remains in udp)

Rewrites imports everywhere and adds the import where a file in package com.ditchoom.udp used a moved name unimported.
Re-run from a clean checkout.
"""
import os, re, subprocess

ROOT = subprocess.check_output(["git", "rev-parse", "--show-toplevel"], text=True).strip()
os.chdir(ROOT)
NEW = "com.ditchoom.io.datagram"
IO = "io/src/commonMain/kotlin/com/ditchoom/io/datagram"
subprocess.check_call(["git", "mv", "udp/src/commonMain/kotlin/com/ditchoom/udp/ReceivedDatagram.kt", f"{IO}/ReceivedDatagram.kt"])
subprocess.check_call(["git", "mv", "src/commonMain/kotlin/com/ditchoom/transport/LocalAddress.kt", f"{IO}/LocalAddress.kt"])
subprocess.check_call(["git", "mv", "src/commonMain/kotlin/com/ditchoom/transport/DatagramCloseReason.kt", f"{IO}/DatagramCloseReason.kt"])

def fix_moved(path, pkg_old):
    s = open(path, encoding="utf-8").read()
    s = s.replace(f"package {pkg_old}", f"package {NEW}", 1)
    s = re.sub(r"^import com\.ditchoom\.io\.datagram\.\w+\n", "", s, flags=re.M)
    s = re.sub(r"^import com\.ditchoom\.transport\.(DatagramCloseReason|ExperimentalDatagramApi|LocalAddress)\n", "", s, flags=re.M)
    s = re.sub(r"^import com\.ditchoom\.io\.(InternalIoApi|Lent|LentDsl)\n", "", s, flags=re.M) if False else s
    s = s.replace("@ExperimentalDatagramApi", "@ExperimentalIoApi").replace("@InternalDatagramLoopApi", "@InternalIoApi")
    s = s.replace("@OptIn(InternalDatagramLoopApi::class)", "@OptIn(InternalIoApi::class)")
    s = s.replace("UdpReceive", "DatagramReceive")
    if "ExperimentalIoApi" in s and "import com.ditchoom.io.ExperimentalIoApi" not in s:
        s = re.sub(r"(^package [^\n]+\n\n)", r"\1import com.ditchoom.io.ExperimentalIoApi\n", s, count=1, flags=re.M)
    open(path, "w", encoding="utf-8").write(s)

fix_moved(f"{IO}/ReceivedDatagram.kt", "com.ditchoom.udp")
fix_moved(f"{IO}/LocalAddress.kt", "com.ditchoom.transport")
fix_moved(f"{IO}/DatagramCloseReason.kt", "com.ditchoom.transport")

CLASSES = ["ReceivedDatagram", "ReceiveStep", "DatagramHandler", "DatagramLender", "ConcurrentReceiveException"]
FUNS = ["receive", "receiveEach"]
FROM_TRANSPORT = ["LocalAddress", "DatagramCloseReason"]
FROZEN = re.compile(r"^docs/(reorg|migration|rfc)/|^docs/perf-log|^scripts/reorg/|/build/")
touched = 0
for p in subprocess.check_output(["git", "ls-files", "*.kt", "*.kts", "*.md"], text=True).split("\n"):
    if not p or FROZEN.search(p) or not os.path.isfile(p) or p.startswith(IO + "/"):
        continue
    s = open(p, encoding="utf-8").read()
    o = s
    s = re.sub(r"(?<!\w)UdpReceive\b", "DatagramReceive", s)
    for n in CLASSES + FUNS:
        s = re.sub(rf"^import com\.ditchoom\.udp\.{n}$", f"import {NEW}.{n}", s, flags=re.M)
        s = s.replace(f"com.ditchoom.udp.{n}", f"{NEW}.{n}") if n in CLASSES else s
    s = re.sub(r"^import com\.ditchoom\.udp\.DatagramReceive$", f"import {NEW}.DatagramReceive", s, flags=re.M)
    s = s.replace("com.ditchoom.udp.DatagramReceive", f"{NEW}.DatagramReceive")
    for n in FROM_TRANSPORT:
        s = re.sub(rf"^import com\.ditchoom\.transport\.{n}$", f"import {NEW}.{n}", s, flags=re.M)
        s = s.replace(f"com.ditchoom.transport.{n}", f"{NEW}.{n}")
    if re.search(r"^package com\.ditchoom\.udp(\.|$)", s, re.M):
        add = []
        for n in CLASSES + ["DatagramReceive"]:
            if re.search(rf"(?<![\w.]){n}\b", s) and f"import {NEW}.{n}\n" not in s and not re.search(rf"^(class|interface|object|sealed interface|fun interface) {n}\b", s, re.M):
                add.append(n)
        for n in FUNS:
            if re.search(rf"\.{n}\s*[{{(]", s) and f"import {NEW}.{n}\n" not in s:
                add.append(n)
        if re.search(r"(?<![\w.])(LocalAddress|DatagramCloseReason)\b", s):
            for n in FROM_TRANSPORT:
                if re.search(rf"(?<![\w.]){n}\b", s) and f"import {NEW}.{n}\n" not in s:
                    add.append(n)
        if add:
            imp = "".join(f"import {NEW}.{n}\n" for n in add)
            m = re.search(r"^import .*\n", s, re.M)
            if m:
                s = s[: m.start()] + imp + s[m.start():]
            else:
                s = re.sub(r"(^package [^\n]+\n\n)", r"\1" + imp.replace("\\", "\\\\") + "\n", s, count=1, flags=re.M)
    if s != o:
        open(p, "w", encoding="utf-8").write(s)
        touched += 1
print(touched, "files")
