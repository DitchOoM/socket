"""A13, B5 to B7 and B12 of migrate-alpha21.py, and the report B8, for step 8 of the alpha21 plan: QUIC and the streams of a carrier.

A13 `QuicListener` and `QuicAccept` name the connection they hand out: `QuicListener<QuicConnection>`
B5  the stream a block of `acceptEach` or `acceptUniEach` unwraps from its `Arrival` is the block's parameter
B6  the type `StreamOpen<S>` is `Outcome<S, StreamNotOpened>`, `StreamOpen.Opened(x)` is `Outcome.ok(x)`, and `getOrElse` of an open is the
    one of `com.ditchoom.outcome`
B7  a stream taken out of `StreamOpen.Opened` by a cast or an `assertIs` is taken with `getOrElse`; a `when` over it: report only
B12 the three calls of a `QuicSessionCache` are `suspend`
B8  `WebTransportSession.close` answers a `ShutdownReport`, not the `End`: report only
"""
import re

import alpha21_calls as c
import alpha21_names as n
import kotlin_alpha21 as k

IO = "com.ditchoom.io."
OUTCOME = "com.ditchoom.outcome."
LISTENERS = r"(?<![\w$.])(QuicListener|QuicAccept)(?![\w$<])"


def drop_import(text, name):
    """`text` without `import name`, when nothing but the import names it."""
    simple = name.rpartition(".")[2]
    rest = re.sub(rf"^import {re.escape(name)}[ \t]*$", "", k.strip(text), flags=re.M)
    if re.search(rf"(?<![\w$]){simple}(?![\w$])", rest):
        return text
    return re.sub(rf"^import {re.escape(name)}[ \t]*\n", "", text, flags=re.M)


def a13_listener_of(text, path, say):
    if not re.search(LISTENERS, text):
        return text
    s = k.view(text, path)

    def named(m):
        after = s[m.end() : m.end() + 2]
        before = s[: m.start()]
        # `QuicListener.x` names a member of the companion or a case, unless it is the receiver of a function or of a function type.
        if after == "::":  # a class literal names no type argument
            return None
        if after.startswith(".") and not after.startswith(".(") and not re.search(r"\bfun\s+(?:<[^>]*>\s*)?$", before):
            return None
        if re.search(r"\b(?:interface|class|object|typealias)\s+$", before):
            return None
        return f"{m.group(1)}<QuicConnection>"

    text, changed = n.code_edits(text, path, LISTENERS, named)
    if changed and path.endswith(".kt"):
        text = k.with_import(text, "com.ditchoom.quic.QuicConnection")
    return text


# acceptEach { NAME ->            (or with no name: `it`)
ACCEPT = re.compile(r"(?<![\w$])accept(?:Uni)?Each\s*\{(?:(\s*)(\w+)(\s*->))?")


def b5_arrivals(text, path, say):
    if "Arrival" not in text or not ACCEPT.search(text):
        return text
    s = k.view(text, path)
    edits = []
    for m in ACCEPT.finditer(s):
        open_at = s.index("{", m.start())
        close = c.matching(s, open_at)
        if close < 0:
            continue
        name = m.group(2) or "it"
        got = rf"(?:\(\s*{name}\s+as\s+(?:[\w.]*\.)?Arrival\.Confirmed(?:<[^()]*>)?\s*\)|assertIs<(?:[\w.]*\.)?Arrival\.Confirmed<[^()]*>>\(\s*{name}\s*\))\.stream(?![\w$])"
        body = s[m.end() : close]
        uses = list(re.finditer(rf"(?<![\w$.]){name}(?![\w$])", body))
        taken = list(re.finditer(got, body))
        if not taken or len(uses) != len(taken):
            continue  # another use of the arrival: the compiler's error is the guide
        first = re.match(rf"\s*val\s+(\w+)\s*=\s*{got}[ \t]*(?=\n|;)", body)
        if len(taken) == 1 and first:
            head = f" {first.group(1)} ->"
            edits.append((open_at + 1, m.end() + first.end(), head))
        else:
            edits.extend((m.end() + t.start(), m.end() + t.end(), name) for t in taken)
    if not edits:
        return text
    return drop_import(k.apply(text, edits), IO + "Arrival") if path.endswith(".kt") else k.apply(text, edits)


NOT_OPENED = "StreamNotOpened"
OPEN = r"(?<![\w$.])(?:com\.ditchoom\.io\.)?StreamOpen"


QUIC_ELSE = "com.ditchoom.quic.getOrElse"


def open_or_else(text, path):
    """`getOrElse` of an open was `com.ditchoom.quic`'s and is the one of `Outcome`; the engine's own answers (`QuicConnect`, `QuicServe`) keep theirs."""
    if not path.endswith(".kt") or f"import {QUIC_ELSE}\n" not in text:
        return text
    code = k.strip(text)
    if re.search(r"(?<![\w$])(?:open|openUni|openStream|openSendStream)\s*[({]", code) is None:
        return text
    text = k.with_import(text, OUTCOME + "getOrElse")
    if re.search(r"(?<![\w$])(?:QuicConnect|QuicServe|serve\w*|connect\w*OnCore|coreConnect\w*)(?![\w$])", code) is None:
        text = text.replace(f"import {QUIC_ELSE}\n", "")
    return text


def b6_open_types(text, path, say):
    text = open_or_else(text, path)
    if "StreamOpen" not in text:
        return text
    s = k.view(text, path)
    edits, failure, made = [], False, False
    for m in re.finditer(OPEN + r"<", s):
        end, commas = k.generic_end(s, m.end() - 1)
        if end is None or commas or re.search(r"\b(?:interface|class|object|typealias)\s+$", s[: m.start()]):
            continue
        edits += [(m.start(), m.end(), "Outcome<"), (end, end, f", {NOT_OPENED}")]
        failure = True
    for m in re.finditer(OPEN + r"\.Opened\s*\(", s):
        edits.append((m.start(), m.end() - 1, "Outcome.ok"))
        made = True
    if not edits:
        return text
    text = k.apply(text, edits)
    if path.endswith(".kt"):
        text = k.with_import(text, OUTCOME + "Outcome")
        if failure:
            text = k.with_import(text, IO + NOT_OPENED)
        text = drop_import(text, IO + "StreamOpen")
    return text


def receiver_start(s, end):
    """Where the postfix expression that ends at s[end - 1] begins, inside its brackets."""
    depth = 0
    for i in range(end - 1, -1, -1):
        ch = s[i]
        if ch in ")]}":
            depth += 1
        elif ch in "([{":
            if depth == 0:
                return i + 1
            depth -= 1
    return 0


def b7_taken_out(text, path, say):
    if "StreamOpen.Opened" not in text:
        return text
    s = k.view(text, path)
    edits, fails = [], False
    for m in re.finditer(r"assertIs<(?:com\.ditchoom\.io\.)?StreamOpen\.Opened<", s):
        end, _ = k.generic_end(s, m.start() + len("assertIs"))
        if end is None or s[end + 1 : end + 2] != "(":
            continue
        close = c.matching(s, end + 1)
        if close < 0 or not s.startswith(".stream", close + 1):
            continue
        parts = c.split_top(s, end + 2, close)
        if len(parts) != 1:
            continue
        a, b = parts[0]
        edits += [(m.start(), a, ""), (b, close + 1 + len(".stream"), '.getOrElse { fail("no stream: $it") }')]
        fails = True
    for m in re.finditer(r"\s+as(\?)?\s+(?:com\.ditchoom\.io\.)?StreamOpen\.Opened(?:<[^()]*>)?\s*\)(\?)?\.stream(?![\w$])", s):
        begin = receiver_start(s, m.start())
        if s[begin - 1] != "(":
            continue
        end, answer = m.end(), 'throw AssertionError("no stream: $it")'
        if m.group(1):
            other = re.match(r"\s*\?:\s*", s[end:])
            if not other:
                continue
            stop = re.match(r"[\w.]+\s*\(", s[end + other.end() :])
            close = c.matching(s, end + other.end() + stop.end() - 1) if stop else -1
            if close < 0:
                continue
            answer, end = text[end + other.end() : close + 1], close + 1
        edits += [(begin - 1, begin, ""), (m.start(), end, f".getOrElse {{ {answer} }}")]
    if edits:
        text = k.apply(text, edits)
        if path.endswith(".kt"):
            text = k.with_import(text, OUTCOME + "getOrElse")
            if fails:
                text = k.with_import(text, "kotlin.test.fail")
            text = drop_import(text, IO + "StreamOpen")
            text = drop_import(text, "kotlin.test.assertIs")
    s = k.view(text, path)
    for m in re.finditer(r"\bis\s+(?:[\w.]*\.)?StreamOpen\.Opened\b", s):
        say(m.start(), "a `when` over StreamOpen: open() answers an Outcome now, so fold or orReturn it")
    return text


def b12_cache_suspends(text, path, say):
    if "QuicSessionCache" not in text:
        return text
    text, _ = n.code_edits(
        text,
        path,
        r"\boverride\s+fun\s+(?=(?:take|keep|restore)\s*\(\s*\w+\s*:\s*(?:[\w.]*\.)?QuicSessionKey\b)",
        lambda m: "override suspend fun ",
    )
    return text


def b8_session_close(text, path, say):
    if not re.search(r"WebTransport\w*Session|connectWebTransport", text):
        return
    s = k.view(text, path)
    for m in re.finditer(r"assertIs<(?:[\w.]*\.)?End\.\w+>\(\s*(?:\w+\.)*close\(|:\s*End\s*=\s*(?:\w+\.)*close\(", s):
        say(m.start(), "WebTransportSession.close answers a ShutdownReport: how the session ended is awaitEnd()")


k.register("A13", a13_listener_of, False, "QuicListener is QuicListener<QuicConnection>, QuicAccept is QuicAccept<QuicConnection>")
k.register("B5", b5_arrivals, False, "acceptEach and acceptUniEach hand over the stream: the block that took it out of Arrival.Confirmed takes it as its parameter")
k.register("B7", b7_taken_out, False, "(open() as StreamOpen.Opened).stream and assertIs<StreamOpen.Opened<S>>(open()).stream are open().getOrElse { … }")
k.register("B6", b6_open_types, False, "StreamOpen<S> is Outcome<S, StreamNotOpened>, StreamOpen.Opened(x) is Outcome.ok(x)")
k.register("B12", b12_cache_suspends, False, "take, keep and restore of a QuicSessionCache are suspend")
k.REPORTS["B8"] = b8_session_close
k.REPORT_ROWS["B8"] = "WebTransportSession.close answers a ShutdownReport, the end is awaitEnd()"
