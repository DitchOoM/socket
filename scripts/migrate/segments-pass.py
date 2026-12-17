#!/usr/bin/env python3
"""The alpha07 segments pass: the scripted half of ByteSegments S5/S6/S11, the write/read rename and the injected
memory/clock of mqtt and websocket (socket-design-drafts: bytesegments-2026-12-14*.md, context-parameters-2026-12-14.md).

  segments-pass.py [--root DIR] [--dry-run] decls        rename the verb declarations, their imports and KDoc links
  segments-pass.py [--root DIR] [--dry-run] fix LOG...   rename the call sites and overrides a compile log names
  segments-pass.py [--root DIR] [--dry-run] kept          sans-io Kept/ChainedBytes -> ByteSegments (names, imports, release())
  segments-pass.py [--root DIR] [--dry-run] all           decls + kept

Re-runnable and idempotent: every rule matches only the old spelling, so a second run changes nothing. --dry-run prints
the unified diff and writes nothing. The tables below are the whole decision; a row the owner changes is a one-line edit.

`fix` is how call sites move: a rename by text would also hit kotlinx `Channel.send`, JDK `DatagramChannel.receive`,
Node's `socket.send` and every other verb that happens to share the name. So the declarations move first (`decls`), a
compile with --continue names every site that no longer resolves ("Unresolved reference 'send'", "'send' overrides
nothing"), and `fix` renames exactly the token at that line and column when it is one of the old names. Repeat compile +
fix until the log has none left (module order means a few rounds).
"""
import argparse, difflib, os, re, subprocess, sys
from collections import defaultdict

# ---------------------------------------------------------------------------------------------------------------------
# 1. The verb rename (owner 12-14, ByteSegments decision 1: `write`/`read` everywhere, files and sockets alike).
#    (file, receiver-or-class, old, new). receiver "" = a member of the declaring file's types.
#    Only the public byte-stream verbs and the stream verbs that mirror them; the internal datagram batch engines
#    (DatagramBatchIo, NativeSend, NwWire...) and non-I/O members (Qpack `receive(instruction)`) keep their names.
# ---------------------------------------------------------------------------------------------------------------------
VERBS = [
    # io: ByteOut / ByteIn
    ("io/src/commonMain/kotlin/com/ditchoom/io/ByteInVerbs.kt", "ByteIn", "receive", "read"),
    ("io/src/commonMain/kotlin/com/ditchoom/io/ByteInVerbs.kt", "ByteIn", "receiveEach", "readEach"),
    # quic streams
    ("quic/src/commonMain/kotlin/com/ditchoom/quic/QuicStreamSeam.kt", "QuicReadSeam", "receive", "read"),
    # webtransport streams
    ("http3/src/commonMain/kotlin/com/ditchoom/http/h3/webtransport/WebTransportStreams.kt", "WebTransportReceiveStream", "receive", "read"),
    ("http3/src/commonMain/kotlin/com/ditchoom/http/h3/webtransport/WebTransportStreams.kt", "WebTransportReceiveStream", "receiveEach", "readEach"),
    ("http3/src/commonMain/kotlin/com/ditchoom/http/h3/webtransport/WebTransportStreams.kt", "WebTransportStream", "receive", "read"),
    ("http3/src/commonMain/kotlin/com/ditchoom/http/h3/webtransport/WebTransportStreams.kt", "WebTransportStream", "receiveEach", "readEach"),
    # http exchange bodies
    ("http/src/commonMain/kotlin/com/ditchoom/http/client/Exchange.kt", "", "receive", "read"),
    ("http/src/commonMain/kotlin/com/ditchoom/http/client/Exchange.kt", "", "receiveEach", "readEach"),
    ("http/src/commonMain/kotlin/com/ditchoom/http/client/BodyStream.kt", "", "receive", "read"),
    ("http/src/commonMain/kotlin/com/ditchoom/http/client/BodyStream.kt", "", "receiveEach", "readEach"),
    # sans-io-call streams
    ("sans-io-call/src/commonMain/kotlin/com/ditchoom/sansio/call/Streams.kt", "", "receive", "read"),
    ("sans-io-call/src/commonMain/kotlin/com/ditchoom/sansio/call/Streams.kt", "", "receiveEach", "readEach"),
]

# HELD (open question to the owner, 2026-12-14): `send` -> `write`. Every type that has the `send` verbs also has a member
# `write` with a ReadBuffer first parameter whose other parameters default: `ByteSink.write(buffer): WriteResult` (a
# partial write; TcpConnection is a ByteSink), `QuicSendSeam.write(bytes, end = More, policy = ...)`, the WebTransport
# streams' `write(bytes, end, policy)`. A member beats an extension, so a renamed `socket.send(bytes)` would compile as
# `socket.write(bytes)` and silently call the partial member. Plus io's batched `write(codec, value)` (a7/wiresize-write)
# against `send(value, encoder)` renamed to `write(value, encoder)`. `--with-send` applies these rows once decided.
SEND_VERBS = [
    ("io/src/commonMain/kotlin/com/ditchoom/io/ByteOutVerbs.kt", "ByteOut", "send", "write"),
    ("quic/src/commonMain/kotlin/com/ditchoom/quic/QuicSends.kt", "QuicSendStream", "send", "write"),
    ("http3/src/commonMain/kotlin/com/ditchoom/http/h3/webtransport/WebTransportStreams.kt", "", "send", "write"),
    ("sans-io-call/src/commonMain/kotlin/com/ditchoom/sansio/call/Streams.kt", "", "send", "write"),
]

# Packages whose top-level extension verbs are imported by name: `import <pkg>.<old>` becomes `import <pkg>.<new>`.
VERB_IMPORTS = {
    "com.ditchoom.io": {"send": "write", "receive": "read", "receiveEach": "readEach"},
    "com.ditchoom.quic": {"send": "write", "receive": "read"},
    "com.ditchoom.http.h3.webtransport": {"send": "write", "receive": "read", "receiveEach": "readEach"},
}
# Packages where another declaration keeps the old name, so the old import may still be needed.
SHARED_IMPORT_NAMES = {"com.ditchoom.quic"}

if '--with-send' in sys.argv:
    VERBS += SEND_VERBS
    sys.argv.remove('--with-send')
else:
    for names in VERB_IMPORTS.values():
        names.pop('send', None)
KDOC = [(r, o, n) for (_, r, o, n) in VERBS if r] + [("ByteIn", "receive", "read"), ("ByteIn", "receiveEach", "readEach")]

OLD_TO_NEW = {}
for (_, _, o, n) in VERBS:
    OLD_TO_NEW.setdefault(o, n)

# ---------------------------------------------------------------------------------------------------------------------
# 2. sans-io `Kept` and `ChainedBytes` become buffer-pool's ByteSegments (ByteSegments S5, decision 3).
# ---------------------------------------------------------------------------------------------------------------------
KEPT_IMPORTS = [
    ("import com.ditchoom.sansio.Kept\n", "import com.ditchoom.buffer.pool.ByteSegments\n"),
    ("import com.ditchoom.sansio.ChainedBytes\n", "import com.ditchoom.buffer.pool.ByteSegments\n"),
]
# Type positions only: `: Kept`, `<Kept>`, `Kept?`, `-> Kept`, `(Kept)`, `Kept,` after a colon. Never `Takeover.Kept` or
# `RetainAsPublished.Kept` (an enum entry is always qualified there), nor `ChunkedReads.Kept` (io's own nested type).
KEPT_TYPE = re.compile(r'(?<![.\w])(Kept|ChainedBytes)(?=\s*[?>,)=\n{]|\s*$)', re.M)
KEPT_TYPE_AFTER = re.compile(r'(:\s*|<|\(|->\s*|arrayOfNulls<|as\s+|is\s+)(Kept|ChainedBytes)\b')

EXTS = ('.kt', '.kts', '.md')
SKIP = ('scripts/', 'docs/reorg/', 'docs/perf-log.md', '/build/', 'api/')


def tracked(root):
    out = subprocess.run(['git', '-C', root, 'ls-files', '-z'], capture_output=True, text=True, check=True).stdout
    for p in out.split('\0'):
        if p.endswith(EXTS) and not any(s in p for s in SKIP):
            yield p


class Tree:
    def __init__(self, root, dry):
        self.root, self.dry, self.changed = root, dry, 0

    def read(self, rel):
        try:
            return open(os.path.join(self.root, rel), encoding='utf-8').read()
        except (FileNotFoundError, UnicodeDecodeError):
            return None

    def write(self, rel, old, new):
        if new == old:
            return
        self.changed += 1
        if self.dry:
            sys.stdout.writelines(difflib.unified_diff(old.splitlines(True), new.splitlines(True), 'a/' + rel, 'b/' + rel))
        else:
            open(os.path.join(self.root, rel), 'w', encoding='utf-8').write(new)


FUN_HEAD = r'(\bfun\s+(?:<[^>]*>\s*)?)'


# Code generators emit the verbs as text (http-ksp's client generator and its golden files): renamed as text.
GENERATED = [
    ("http-ksp/src/main/kotlin/com/ditchoom/http/ksp/Generator.kt", "call.receiveEach(", "call.readEach("),
    ("http-ksp/src/main/kotlin/com/ditchoom/http/ksp/Generator.kt", "call.receive(", "call.read("),
    ("http-ksp/src/test/golden/FeedApiClient.kt.txt", "call.receiveEach(", "call.readEach("),
    ("http-ksp/src/test/golden/UserApiClient.kt.txt", "call.receive(", "call.read("),
]


def generated(tree):
    for rel, old, new in GENERATED:
        text = tree.read(rel)
        if text is not None and old in text:
            tree.write(rel, text, text.replace(old, new))


def decls(tree):
    generated(tree)
    by_file = defaultdict(list)
    for (f, recv, old, new) in VERBS:
        by_file[f].append((recv, old, new))
    for f, rows in by_file.items():
        old_text = tree.read(f)
        if old_text is None:
            continue
        text = old_text
        for (recv, old, new) in rows:
            if recv:
                # `fun <T> Recv.old(` (extension), generic receivers included: `Recv<...>.old(`
                text = re.sub(FUN_HEAD + r'(' + re.escape(recv) + r'(?:<[^>]*>)?\.)' + re.escape(old) + r'(?=\s*\()',
                              lambda m: m.group(1) + m.group(2) + new, text)
            else:
                text = re.sub(FUN_HEAD + re.escape(old) + r'(?=\s*\()', lambda m: m.group(1) + new, text)
        tree.write(f, old_text, text)
    for rel in tracked(tree.root):
        old_text = tree.read(rel)
        if old_text is None:
            continue
        text = old_text
        for pkg, names in VERB_IMPORTS.items():
            for o, n in names.items():
                imp_old, imp_new = f'import {pkg}.{o}\n', f'import {pkg}.{n}\n'
                if imp_old not in text:
                    continue
                if pkg in SHARED_IMPORT_NAMES:
                    # quic's datagram verbs (QuicDatagrams.receive, QuicDatagramSender.send) share the import name: add
                    # the new import beside the old one there; ktlintFormat drops whichever stays unused.
                    if imp_new not in text:
                        text = text.replace(imp_old, imp_old + imp_new)
                else:
                    text = text.replace(imp_old, '' if imp_new in text else imp_new)
        for (recv, o, n) in KDOC:
            text = re.sub(r'\[' + re.escape(recv) + r'\.' + re.escape(o) + r'\]', f'[{recv}.{n}]', text)
        if text != old_text:
            text = sort_imports(text)
        tree.write(rel, old_text, text)


def sort_imports(text):
    lines = text.split('\n')
    idx = [i for i, l in enumerate(lines) if l.startswith('import ')]
    if not idx:
        return text
    a, b = idx[0], idx[-1]
    block = lines[a:b + 1]
    if any(l and not l.startswith('import ') for l in block):
        return text
    imps = sorted(set(l for l in block if l), key=lambda l: (l.startswith('import java') or l.startswith('import javax') or l.startswith('import kotlin.'), l))
    # ktlint's order: everything, then java/javax/kotlin, then aliases; keep it simple: lexicographic, java/javax/kotlin last
    return '\n'.join(lines[:a] + imps + lines[b + 1:])


ERR = re.compile(r"^e: file://(?P<path>[^:]+):(?P<line>\d+):(?P<col>\d+) (?P<msg>.*)$")
UNRESOLVED = re.compile(r"Unresolved reference '?(\w+)'?|Candidate '(?:[\w ]+ )?fun (?:<[^>]*> )?[\w.<>?, ]+\.(\w+)\(.*receiver type mismatch")
OVERRIDES_NOTHING = re.compile(r"'(\w+)' overrides nothing")
# A renamed extension that a member of the old name now shadows: the error names the member and points at an argument.
SHADOWED = re.compile(r"(?:Too many arguments|No value passed for parameter '\w+') for '(?:[\w ]+ )?fun (?:<[^>]*> )?(?:[\w.<>?]+\.)?(\w+)\(")


# Members of the old sans-io Kept whose ByteSegments spelling differs: renamed where the compiler names that receiver.
ON_SEGMENTS = {"release": "close"}
UNRESOLVED_ON = re.compile(r"Unresolved reference '(\w+)' on receiver of type 'ByteSegments'")


# A seam the rename made @InternalIoApi (the partial write): its users and overriders opt in for the file.
NEEDS_IO_OPT_IN = re.compile(r"This is a seam between socket's own modules")
IO_OPT_IN = "com.ditchoom.io.InternalIoApi::class"


def opt_in_file(text):
    if IO_OPT_IN in text or 'OptIn(InternalIoApi::class' in text:
        return text
    m = re.match(r'@file:OptIn\(', text)
    if m:
        return text.replace('@file:OptIn(', '@file:OptIn(' + IO_OPT_IN + ', ', 1)
    return '@file:OptIn(' + IO_OPT_IN + ')\n\n' + text


def fix(tree, logs):
    opt_ins = set()
    edits = defaultdict(set)  # path -> {(line, col, old)}
    overrides = defaultdict(set)
    shadowed = defaultdict(set)
    segs = defaultdict(set)
    for log in logs:
        for raw in open(log, encoding='utf-8', errors='replace'):
            m = ERR.match(raw.rstrip('\n'))
            if not m:
                continue
            path = m.group('path')
            if not path.startswith(tree.root):
                continue
            rel = os.path.relpath(path, tree.root)
            if NEEDS_IO_OPT_IN.search(m.group('msg')):
                opt_ins.add(rel)
                continue
            u = UNRESOLVED.search(m.group('msg'))
            on = UNRESOLVED_ON.search(m.group('msg'))
            if on and on.group(1) in ON_SEGMENTS:
                segs[rel].add((int(m.group('line')), int(m.group('col')), on.group(1)))
                continue
            name = u and (u.group(1) or u.group(2))
            if name in OLD_TO_NEW:
                edits[rel].add((int(m.group('line')), int(m.group('col')), name))
            sh = SHADOWED.search(m.group('msg'))
            if sh and sh.group(1) in OLD_TO_NEW:
                shadowed[rel].add((int(m.group('line')), int(m.group('col')), sh.group(1)))
            o = OVERRIDES_NOTHING.search(m.group('msg'))
            if o and o.group(1) in OLD_TO_NEW:
                overrides[rel].add((int(m.group('line')), o.group(1)))
    for rel in sorted(opt_ins):
        old_text = tree.read(rel)
        if old_text is not None:
            tree.write(rel, old_text, opt_in_file(old_text))
    for rel in sorted(set(edits) | set(overrides) | set(shadowed) | set(segs)):
        old_text = tree.read(rel)
        if old_text is None:
            continue
        lines = old_text.split('\n')
        for (ln, col, old) in sorted(edits[rel], key=lambda e: (e[0], -e[1])):
            line = lines[ln - 1]
            at = col - 1
            if line[at:at + len(old)] == old and (at + len(old) == len(line) or not (line[at + len(old)].isalnum() or line[at + len(old)] == '_')):
                lines[ln - 1] = line[:at] + OLD_TO_NEW[old] + line[at + len(old):]
        for (ln, col, old) in sorted(segs[rel], key=lambda e: (e[0], -e[1])):
            line = lines[ln - 1]
            at = col - 1
            if line[at:at + len(old)] == old:
                lines[ln - 1] = line[:at] + ON_SEGMENTS[old] + line[at + len(old):]
        for (ln, col, old) in sorted(shadowed[rel], key=lambda e: (e[0], -e[1])):
            line = lines[ln - 1]
            calls = [c for c in re.finditer(r'\b' + re.escape(old) + r'(?=\s*[({])', line) if c.start() < col - 1]
            if calls:
                c = calls[-1]
                lines[ln - 1] = line[:c.start()] + OLD_TO_NEW[old] + line[c.end():]
        for (ln, old) in overrides[rel]:
            for k in range(ln - 1, min(ln + 6, len(lines))):
                new_line = re.sub(r'(\bfun\s+(?:<[^>]*>\s*)?)' + re.escape(old) + r'(?=\s*\()', lambda m: m.group(1) + OLD_TO_NEW[old], lines[k])
                if new_line != lines[k]:
                    lines[k] = new_line
                    break
        tree.write(rel, old_text, '\n'.join(lines))


# ---------------------------------------------------------------------------------------------------------------------
# 3. The partial write leaves the public API (owner 12-14, Q1): `ByteSink.write(buffer[, deadline]): WriteResult` takes what
#    fits now. It becomes `writeAvailable`, @InternalIoApi, for the transports and packers; `write` is then only ever the
#    whole write. Call sites and overrides follow from the compiler: `fix --map write=writeAvailable LOG...`.
# ---------------------------------------------------------------------------------------------------------------------
PARTIAL_FILE = "io/src/commonMain/kotlin/com/ditchoom/io/ByteStreams.kt"


def partial(tree):
    old_text = tree.read(PARTIAL_FILE)
    if old_text is None or 'fun writeAvailable(' in old_text:
        return
    text = old_text.replace(
        "    suspend fun write(\n        buffer: ReadBuffer,\n        deadline: Duration,\n    ): WriteResult\n",
        "    @InternalIoApi\n    suspend fun writeAvailable(\n        buffer: ReadBuffer,\n        deadline: Duration,\n    ): WriteResult\n")
    text = text.replace(
        "    suspend fun write(buffer: ReadBuffer): WriteResult = write(buffer, writePolicy.toDuration())\n",
        "    @InternalIoApi\n    suspend fun writeAvailable(buffer: ReadBuffer): WriteResult = writeAvailable(buffer, writePolicy.toDuration())\n")
    text = text.replace("/** The deadline a [write] without one waits. */", "/** The deadline a [writeAvailable] without one waits. */")
    text = text.replace("/** Writes [buffer] within [writePolicy]. */", "/** [writeAvailable] within [writePolicy]. */")
    tree.write(PARTIAL_FILE, old_text, text)


# Outlet.link takes owned segments: every Outlet's `link(body: ReadBuffer, mark: Mark)` override follows.
LINK_OVERRIDE = re.compile(r'(override fun link\(\s*body: )ReadBuffer(,\s*mark: Mark,?\s*\))')


def kept(tree):
    for rel in tracked(tree.root):
        old_text = tree.read(rel)
        if old_text is not None and LINK_OVERRIDE.search(old_text) and 'Outlet' in old_text:
            text = LINK_OVERRIDE.sub(lambda m: m.group(1) + 'ByteSegments' + m.group(2), old_text)
            if 'import com.ditchoom.buffer.pool.ByteSegments' not in text:
                text = text.replace('import com.ditchoom.buffer.ReadBuffer\n', 'import com.ditchoom.buffer.ReadBuffer\nimport com.ditchoom.buffer.pool.ByteSegments\n', 1)
            tree.write(rel, old_text, sort_imports(text))
            old_text = tree.read(rel) if not tree.dry else text
        if old_text is None or ('Kept' not in old_text and 'ChainedBytes' not in old_text):
            continue
        uses_sansio = ('import com.ditchoom.sansio.Kept' in old_text or 'import com.ditchoom.sansio.ChainedBytes' in old_text
                       or re.search(r'^package com\.ditchoom\.sansio$', old_text, re.M))
        if not uses_sansio:
            continue
        text = old_text
        for a, b in KEPT_IMPORTS:
            if a in text:
                text = text.replace(a, '' if b in text else b)
        text = KEPT_TYPE_AFTER.sub(lambda m: m.group(1) + 'ByteSegments', text)
        if text != old_text:
            text = sort_imports(text)
        tree.write(rel, old_text, text)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument('--root', default=None)
    ap.add_argument('--dry-run', action='store_true')
    ap.add_argument('--map', action='append', default=[], help='fix only: old=new, replacing the verb table')
    ap.add_argument('step', choices=['decls', 'fix', 'kept', 'partial', 'all'])
    ap.add_argument('logs', nargs='*')
    a = ap.parse_args()
    root = os.path.realpath(a.root or subprocess.run(['git', 'rev-parse', '--show-toplevel'], capture_output=True, text=True, check=True).stdout.strip())
    tree = Tree(root, a.dry_run)
    if a.step in ('decls', 'all'):
        decls(tree)
    if a.step in ('kept', 'all'):
        kept(tree)
    if a.step == 'partial':
        partial(tree)
    if a.step == 'fix':
        if a.map:
            OLD_TO_NEW.clear()
            OLD_TO_NEW.update(dict(m.split('=', 1) for m in a.map))
        fix(tree, a.logs)
    print(f'# {tree.changed} files {"would change" if a.dry_run else "changed"}', file=sys.stderr)


main()
