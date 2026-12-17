#!/usr/bin/env python3
"""The TCP names: ClientSocket -> TcpConnection, ServerSocket -> TcpListener, ClientToServerSocket -> TcpClientConnection
and every declared name that carries them (rename list 2026-12-17).

  tcp-names.py WORKTREE code|docs|rows        (rerunnable on a later head: a second run changes nothing)

rows: docs/migration/5.0-reorg.tsv. Rows that end at a renamed name end at the new one (every old name maps straight to
the final one, no chains), the text of every row is spelled with the new names, and the names the map ended at before
(the alpha05/06 names) get rows of their own. Like migration-rows.py it reads the tree it is run on, so run it once.

code: every tracked text file outside docs/ and *.md, plus git mv of files named after the classes.
docs: docs/docs, README.md, TESTING_STRATEGY.md, test-harness/README.md (+ git mv of the two docs pages).
Skipped always: docs/reorg, docs/perf-log.md, docs/migration, scripts/reorg, the migrate-consumer test, *.patch, *.api,
RFC_*.md, CLAUDE.md, kotlin-js-store, lockfiles.
"""
import os, re, subprocess, sys

root, phase = sys.argv[1], sys.argv[2]
os.chdir(root)
sys.setrecursionlimit(10000)

EXPLICIT = {
    "NWClientSocketWrapper": "NWTcpConnection",
    "NWServerWrapper": "NWTcpListener",
    "SeatServerToClientSocket": "SeatAcceptedTcpConnection",
}
# Names that mean something else and stay: quic's UDP client socket, the old Swift class a comment mentions.
KEEP = {"openClientSocket", "ClientSocketOpen", "ClientSocketOpenKt", "mostClientSockets", "ClientSocketWrapper",
        "createServerSocket", "openAsyncServerSocketChannel"}
SUBS = [("ClientToServerSocket", "TcpClientConnection"), ("ClientSocket", "TcpConnection"), ("ServerSocket", "TcpListener")]
TOKEN = re.compile(r"(?<![A-Za-z0-9_])([A-Za-z_][A-Za-z0-9_]*)")
FOREIGN_IMPORT = re.compile(r"^import (java\.net|io\.ktor\.[\w.]*)\.ServerSocket$|^import java\.net\.\*$", re.M)
OURS_IMPORT = re.compile(r"^import com\.ditchoom\.[\w.]*\.ServerSocket$", re.M)


def foreign(token):
    return ("ServerSocketChannel" in token or "ServerSocketFactory" in token or token.startswith("SSL")
            or token.startswith("Windows") or token in KEEP)


def new_name(token):
    if token in EXPLICIT:
        return EXPLICIT[token]
    if foreign(token):
        return token
    for a, b in SUBS:
        token = token.replace(a, b)
    return token


def rewrite(text, path, notes):
    own_server = True
    if FOREIGN_IMPORT.search(text):
        if OURS_IMPORT.search(text):
            notes.append(f"{path}: imports a foreign ServerSocket and ours: check by hand")
        own_server = False

    def sub(m):
        t = m.group(1)
        if t == "ServerSocket" and not own_server:
            return t
        # java.net.ServerSocket / java/net/ServerSocket spelled out
        before = text[max(0, m.start() - 9):m.start()]
        if t == "ServerSocket" and (before.endswith("java.net.") or before.endswith("java/net/") or before.endswith("javax.net.")):
            return t
        return new_name(t)

    return TOKEN.sub(sub, text)


SKIP = re.compile(r"^(docs/(reorg|migration)/|docs/perf-log|scripts/reorg/|kotlin-js-store/|\.github/scripts/tests/migrate-consumer\.test\.sh$|CLAUDE\.md$|RFC_[A-Z_]+\.md$)|\.patch$|\.api$|package-lock|\.lock$|\.png$|\.jar$|\.so$|\.a$")


def in_phase(p):
    docs = p.startswith("docs/") or p.endswith(".md")
    return docs if phase == "docs" else not docs


def rows():
    p = "docs/migration/5.0-reorg.tsv"
    lines = open(p, encoding="utf-8").read().split("\n")
    olds = {l.split("\t")[1] for l in lines if l.count("\t") == 2}
    fqn = re.compile(r"^[\w.$]+$")
    hop, out = {}, []
    for l in lines:
        f = l.split("\t")
        if len(f) == 3 and f[0] in ("type", "facade") and fqn.match(f[2]):
            n = rewrite(f[2], p, [])
            if n != f[2]:
                hop[f[2]] = (f[0], n)
    for l in lines:
        f = l.split("\t")
        if len(f) == 3 and f[0] not in ("artifact",):
            f[2] = hop[f[2]][1] if f[2] in hop else rewrite(f[2], p, [])
            l = "\t".join(f)
        out.append(l)
    while out and out[-1] == "":
        out.pop()
    add = [f"{k}\t{o}\t{n}" for o, (k, n) in sorted(hop.items()) if o not in olds]
    open(p, "w", encoding="utf-8").write("\n".join(out + add) + "\n")
    print(f"{len(add)} rows added, {len(hop)} names collapsed")


if phase == "rows":
    rows()
    sys.exit(0)

files = subprocess.check_output(["git", "ls-files", "-z"]).decode().split("\0")[:-1]
notes, changed = [], 0
for p in files:
    if SKIP.search(p) or not in_phase(p) or not os.path.isfile(p):
        continue
    try:
        text = open(p, encoding="utf-8").read()
    except UnicodeDecodeError:
        continue
    if "ClientSocket" not in text and "ServerSocket" not in text and "NWServerWrapper" not in text:
        continue
    out = rewrite(text, p, notes)
    if out != text:
        open(p, "w", encoding="utf-8").write(out)
        changed += 1

# file moves
moves = []
for p in subprocess.check_output(["git", "ls-files", "-z"]).decode().split("\0")[:-1]:
    if SKIP.search(p) or not in_phase(p):
        continue
    d, base = os.path.split(p)
    stem, dot, ext = base.partition(".")
    if stem == "NWServerWrapper" or "ClientSocket" in stem or "ServerSocket" in stem:
        if stem in KEEP:
            continue
        n = new_name(stem)
        if n != stem:
            moves.append((p, os.path.join(d, n + dot + ext)))
    elif phase == "docs" and base in ("client-socket.md", "server-socket.md"):
        moves.append((p, os.path.join(d, {"client-socket.md": "tcp-connection.md", "server-socket.md": "tcp-listener.md"}[base])))
for a, b in moves:
    subprocess.check_call(["git", "mv", a, b])
print(f"{changed} files rewritten, {len(moves)} moved")
for a, b in moves:
    print("mv", a, "->", b)
for n in notes:
    print("NOTE", n)
