#!/usr/bin/env python3
"""A1 / D7 (owner 12-19), name 3 of 4: `ConnectPhase.QuicHandshake` -> `ConnectPhase.Handshake`, neutral (the phase is the
winning attempt's handshake whatever the protocol; what QUIC settled stays in `QuicConnected`). Also its fact label and toString.
The word is replaced only as the whole identifier, so QuicHandshakeProgress, QuicHandshakeFacts and QuicHandshakeReached stay."""
import os, re, subprocess

ROOT = subprocess.check_output(["git", "rev-parse", "--show-toplevel"], text=True).strip()
os.chdir(ROOT)
n = 0
for p in subprocess.check_output(["git", "ls-files", "*.kt"], text=True).split("\n"):
    if not p or p.startswith("scripts/reorg/"):
        continue
    s = open(p, encoding="utf-8").read()
    o = s
    s = re.sub(r"\bConnectPhase\.QuicHandshake\b", "ConnectPhase.Handshake", s)
    if p == "src/commonMain/kotlin/com/ditchoom/transport/SocketObserved.kt":
        s = s.replace("data class QuicHandshake internal constructor(", "data class Handshake internal constructor(").replace('"QuicHandshake($took)"', '"Handshake($took)"')
    if p == "src/commonMain/kotlin/com/ditchoom/transport/SocketFactParts.kt":
        s = s.replace('Shown("QuicHandshake")', 'Shown("Handshake")')
    if s != o:
        open(p, "w", encoding="utf-8").write(s)
        n += 1
print(n, "files")
