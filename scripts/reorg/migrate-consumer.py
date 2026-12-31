#!/usr/bin/env python3
"""Moves a consumer of com.ditchoom:socket* to the 5.0 names, from docs/migration/5.0-reorg.tsv.

  migrate-consumer.py [--dry-run] DIR

Rewrites imports and qualified names in DIR's Kotlin and Java, package names in its ProGuard rules and manifests, and
coordinates in its Gradle files. What the map cannot decide is printed as file:line and left alone, and the exit status
is then 1: a name with no replacement, one that became something else (a type that is now a result's case, an artifact
that is now several), a call a `report` row names (an extension whose name another one shares), and a wildcard import
of a package something left. Run ktlintFormat (or the IDE's) after it:
import order changes.
"""
import difflib, os, re, sys
from collections import defaultdict

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import kotlin_calls  # noqa: E402
import kotlin_opens  # noqa: E402
import kotlin_queue  # noqa: E402

MAP = os.path.join(os.path.dirname(os.path.abspath(__file__)), "../../docs/migration/5.0-reorg.tsv")
SKIP = {".git", ".gradle", ".kotlin", ".idea", "build", "node_modules"}


class Moved(str):
    """A builder argument with no with… of its own: the text says where its value goes now."""


class Always(str):
    """A builder argument that is no setting any more because the behaviour is always on: dropped, and only a value other than
    `true` is reported (that no longer exists)."""


def load():
    names, artifacts, builders, exprs, reports, calls, words = {}, {}, defaultdict(dict), {}, {}, {}, {}
    for line in open(MAP, encoding="utf-8"):
        if line.startswith(("#", "kind\t")) or not line.strip():
            continue
        kind, old, new = line.rstrip("\n").split("\t")
        if kind == "artifact":
            # The map may explain a row after the coordinate ("com.ditchoom:transport (folded; …)"); only the
            # coordinate goes into a build file.
            artifacts[old] = new.split(" (", 1)[0]
        elif kind == "builder":
            # com.ditchoom.socket.TransportConfig(connectTimeout = )	TransportConfig.Default.withConnectTimeout()
            m = re.match(r"^[\w.]*?(\w+)\((\w+) = \)$", old)
            # A setting that left the type (QuicOptions' applicationProtocols is the connect's Alpn now) has no with…:
            # its argument is dropped and the line reported with where the value goes.
            method = re.search(r"\.(\w+)\(\)$", new)
            builders[m.group(1)][m.group(2)] = method.group(1) if method else Always(new) if new.startswith("always on") else Moved(new)
        elif kind == "expr":
            exprs[old] = new
        elif kind == "report":
            # ServerSocket.allocate(	ServerSocket.bind(…): text the map cannot rewrite, reported where it is found.
            reports[old] = new
        elif kind == "word":
            # setTimeToLive	setHopLimit: a name that only changed its word, spelled anywhere in code (after a dot too), outside string literals.
            words[old] = new.split(" (", 1)[0]
        elif kind == "call":
            # A call whose text did not change and whose meaning did: rewritten by code of its own, which says [new] where it cannot tell.
            calls[old] = new
        elif "<" not in old:
            names[old] = new
    return names, artifacts, builders, exprs, reports, calls, words


# The TCP names (scripts/reorg/tcp-names.py): ClientSocket became TcpConnection, ServerSocket TcpListener, and every name
# that carries them followed, so a row that ends at the old name with these parts replaced is a rename of text too.
TCP_PARTS = (("ClientToServerSocket", "TcpClientConnection"), ("ClientSocket", "TcpConnection"), ("ServerSocket", "TcpListener"))
TCP_EXPLICIT = {"NWClientSocketWrapper": "NWTcpConnection", "NWServerWrapper": "NWTcpListener", "QuicOptions": "QuicClientOptions"}
# Names that only changed their word: a rename of text, short uses included.
WORDS = {"Accept": "ConnectionArrival", "QuicArrival": "ConnectionArrival", "Unreachable": "NotOpened", "connectUdp": "openUdp", "WebTransportSubprotocol": "WebTransportProtocol",
         "SubprotocolMismatch": "ProtocolMismatch", "SubprotocolUnencodable": "ProtocolUnencodable", "SubprotocolNotOffered": "ProtocolNotOffered"}
# A `word` row whose old name is a common word applies only to a file that holds the text on the right: `subprotocol` is
# WebSocket's word too, and `PathGone` is no other library's, but a short name is not rewritten where it means something else.
WORD_ONLY_IN = {"subprotocol": "WebTransport", "subprotocols": "WebTransport", "withSubprotocol": "WebTransport", "withSubprotocols": "WebTransport",
                "offeredSubprotocols": "WebTransport", "PathGone": r"Dropped|DatagramDrop"}


def tcp_name(simple):
    if simple in TCP_EXPLICIT:
        return TCP_EXPLICIT[simple]
    for a, b in TCP_PARTS:
        simple = simple.replace(a, b)
    return simple


def moved(old, new):
    """Only the package changed, or the name is one of the TCP renames: what a rename of text gets right."""
    o, n = old.rpartition(".")[2], new.rpartition(".")[2]
    return o == n or tcp_name(o) == n or WORDS.get(o) == n


def say(new):
    return new[1:-1] if new.startswith("(") and new.endswith(")") else f"use {new}"


def reported(line, reports):
    """The `report` rows a line holds. Where one key sits inside a longer one at the same place (HttpFailure.Unavailable in
    HttpFailure.Unavailable.Later), only the longer is said."""
    spans = [(m.start(), m.end(), old) for old in reports for m in re.finditer(re.escape(old), line)]
    return [(old, reports[old]) for a, b, old in spans if not any((c <= a and b <= d) and (c, d) != (a, b) for c, d, _ in spans)]


def alternatives(names):
    return "|".join(sorted(map(re.escape, names), key=len, reverse=True))


def main(root, dry):
    names, artifacts, builders, exprs, reports, calls, words = load()
    word = re.compile(rf"(?<![\w$])({alternatives(words)})(?![\w$])") if words else None
    literal_text = re.compile(r'("(?:[^"\\\n]|\\.)*")')
    expr = re.compile(rf"(?<![\w.])({alternatives(exprs)})(?![\w$])") if exprs else None
    name = re.compile(rf"(?<![\w.])({alternatives(names)})(?![\w$])")
    coordinate = re.compile(rf"({alternatives(a for a in artifacts if ' ' not in a)})(?![\w-])")
    left = defaultdict(int)
    for old in names:
        left[old.rpartition(".")[0]] += 1
    star = re.compile(rf"^import\s+({alternatives(left)})\.\*\s*;?\s*$")
    edits, manual = 0, []
    for folder, dirs, files in os.walk(root):
        dirs[:] = [d for d in dirs if d not in SKIP]
        for file in files:
            kotlin = file.endswith((".kt", ".java"))
            if not (kotlin or file.endswith((".kts", ".gradle", ".toml", ".pro", ".xml"))):
                continue
            path = os.path.join(folder, file)
            try:
                text = open(path, encoding="utf-8").read()
            except UnicodeDecodeError:
                continue
            original = text
            if kotlin and file.endswith(".kt"):
                text = kotlin_opens.rewrite_all(text, path, manual)
                # a TODO is placed at once: the text it carries is a comment, which the next rewrite skips
                text = kotlin_opens.place_todos(kotlin_calls.rewrite_builders(text, builders, path, manual))
                text = kotlin_opens.place_todos(kotlin_calls.rewrite_copies(text, builders, path, manual))
                text = kotlin_calls.rewrite_receiver_blocks(text)
                text = kotlin_opens.place_todos(text)
                text = kotlin_queue.rewrite_queue(text, path, manual, calls["ByteOut.write(value, codec)"])
                if expr:
                    text = expr.sub(lambda m: exprs[m.group(1)], text)
                if word:
                    def say_word(m, text=text):
                        old = m.group(1)
                        return words[old] if re.search(WORD_ONLY_IN.get(old, ""), text) else old
                    text = "\n".join("".join(part if i % 2 else word.sub(say_word, part) for i, part in enumerate(literal_text.split(line)))
                                     for line in text.split("\n"))
            out = []
            renamed = {}
            for number, line in enumerate(text.split("\n"), 1):
                def rename(m):
                    old = m.group(1)
                    new = names[old]
                    if moved(old, new):
                        o, n = old.rpartition(".")[2], new.rpartition(".")[2]
                        if o != n:
                            renamed[o] = n
                        return new
                    # "(deleted: …)" is the map's own sentence: say it as it is, not as "use (deleted: …)".
                    manual.append((path, number, f"{old}: " + ("no longer public" if new == "internal" else new[1:-1] if new.startswith("(") and new.endswith(")") else f"use {new}")))
                    return old

                if kotlin:
                    manual.extend((path, number, f"{old}: {say(new)}") for old, new in reported(line, reports))
                if kotlin and (m := star.match(line)):
                    manual.append((path, number, f"{m.group(1)}.*: {left[m.group(1)]} names left this package; import what you use"))
                line = name.sub(rename, line)
                if not kotlin:
                    line = coordinate.sub(lambda m: artifacts[m.group(1)], line)
                out.append(line)
            result = "\n".join(out)
            if renamed:
                # the file imported or spelled a TCP type that changed its name: its short uses follow
                # a function is also called on an owner (`owner.connectUdp(...)`), a type stands behind no dot
                called = [o for o in renamed if o[0].islower()]
                behind_no_dot = [o for o in renamed if o not in called]
                parts = ([rf"(?<!\.)(?:{alternatives(behind_no_dot)})"] if behind_no_dot else []) + ([alternatives(called)] if called else [])
                short = re.compile(rf"(?<![\w$])({'|'.join(parts)})(?![\w$])")
                literal = re.compile(r'("(?:[^"\\\n]|\\.)*")')  # a string's text is the consumer's own: left alone
                result = "\n".join("".join(part if i % 2 else short.sub(lambda m: renamed[m.group(1)], part)
                                            for i, part in enumerate(literal.split(line))) for line in result.split("\n"))
            if result != original:
                before = original.split("\n")
                # A rewrite that joins or splits lines shifts the rest; count only the lines that differ.
                diff = difflib.SequenceMatcher(None, before, out, autojunk=False).get_opcodes()
                changed = sum(max(i2 - i1, j2 - j1) for op, i1, i2, j1, j2 in diff if op != "equal")
                edits += changed
                print(f"{path}: {changed} lines")
                if not dry:
                    open(path, "w", encoding="utf-8").write(result)
    for path, number, why in manual:
        print(f"{path}:{number}: by hand: {why}")
    print(f"{edits} lines {'would change' if dry else 'changed'}, {len(manual)} to do by hand")
    return 1 if manual else 0


if __name__ == "__main__":
    args = [a for a in sys.argv[1:] if a != "--dry-run"]
    if len(args) != 1 or not os.path.isdir(args[0]):
        sys.exit(__doc__)
    sys.exit(main(args[0], "--dry-run" in sys.argv))
