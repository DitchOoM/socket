"""`write(value, codec)` became `queue(value, codec)` (5.0.0-alpha20), for migrate-consumer.py.

The compiler does not help here: the old call still compiles and means the other thing, because a Codec is an Encoder. So every
two-argument `write` of a file that imports ours is looked at: one whose second argument is a codec by what the file or its name says
becomes `queue`, one that cannot be a codec is left, and any other is reported.

Run once: afterwards a `write(value, codec)` that is still there is meant. A file that imports `com.ditchoom.io.queue` has been
through here, or was written after alpha20, and is left as it is.
"""
import re

from kotlin_calls import close_of, in_strings, noted_arguments, trailing_lambda, with_import

OURS = re.compile(r"^import\s+com\.ditchoom\.(?:socket\.|transport\.)?(?:io|transport|socket)\.(?:write|\*)\s*$", re.M)
QUEUE = "import com.ditchoom.io.queue"
CALL = re.compile(r"(?<![\w$`])write(?=\s*\()")
DECLARED = re.compile(r"\bfun\s+(?:<[^>]*>\s*)?(?:[\w.<>?*, ]+\.)?$")
NAME = re.compile(r"^([A-Za-z_]\w*(?:\.[A-Za-z_]\w*)*)(\(.*\))?$", re.S)
# What a second argument is that is no codec: a deadline, a stream's end, a literal, a lambda.
OTHER = re.compile(r"""^(?:Deadline\b|SendEnd\b|["'{\d-]|(?:\w+\.)*\w*(?:[dD]eadline|[pP]olicy|[tT]imeout|[oO]ffset|[lL]ength|[sS]ize)$)""")


def declared_type(text, name):
    """"Codec" or "Encoder" when this file declares [name] as one (a value, a parameter, an object or a class), else None."""
    n = re.escape(name)
    for pattern in (
        rf"\b{n}\s*:\s*(?:[\w.]+\.)?(Codec|Encoder)\s*<",
        rf"\bval\s+{n}\s*=\s*object\s*:\s*(?:[\w.]+\.)?(Codec|Encoder)\s*<",
        rf"\b(?:object|class)\s+{n}\b[^{{}}=]*?:\s*(?:[^{{}}=]*?[\s,.])?(Codec|Encoder)\s*<",
    ):
        if m := re.search(pattern, text):
            return m.group(1)
    return None


def kind_of(text, argument):
    """What the second argument of a `write` is: "Codec", "Encoder", "other", or None when nothing here says it."""
    if OTHER.match(argument):
        return "other"
    m = NAME.match(argument)
    if not m:
        return None
    last = m.group(1).rpartition(".")[2]
    if said := declared_type(text, last):
        return said
    # A type or an object is named after what it is, and buffer-codec names what it generates so; a value (`codec`) can be either.
    if last[0].isupper():
        return "Codec" if last.endswith("Codec") else "Encoder" if last.endswith("Encoder") else None
    return None


def rewrite_queue(text, path, manual, said):
    if not OURS.search(text) or re.search(rf"^{re.escape(QUEUE)}\s*$", text, re.M):
        return text
    inside = in_strings(text)
    cuts, unclear = [], []
    before = text.count("\n")
    for m in CALL.finditer(text):
        if inside(m.start()) or DECLARED.search(text[max(0, m.start() - 120) : m.start()].rpartition("\n")[2]):
            continue
        open_at = text.index("(", m.end())
        try:
            close_at = close_of(text, open_at)
        except (ValueError, IndexError):
            continue
        args = noted_arguments(text, open_at, close_at)
        names = [name for name, _, _ in args]
        if "encoder" in names or "end" in names or (trailing_lambda(text, close_at) and "codec" not in names):
            continue
        if "codec" in names:
            kind = "Codec"
        elif len(args) in (2, 3) and args[1][0] is None and args[0][0] in (None, "value"):
            kind = kind_of(text, args[1][1])
            if len(args) == 3 and args[2][0] is None and args[2][1].startswith("SendEnd"):
                kind = "other"
        else:
            continue
        if kind == "Codec":
            cuts.append((m.start(), m.end()))
        elif kind is None:
            unclear.append((text.count("\n", 0, m.start()) + 1, args[1][1]))
    for start, end in reversed(cuts):
        text = text[:start] + "queue" + text[end:]
    if cuts:
        text = with_import(text, QUEUE)
        body = re.sub(r"^import .*$", "", text, flags=re.M)
        if not re.search(r"(?<![\w$])write\b", body):
            text = re.sub(r"^import\s+com\.ditchoom\.[\w.]*\bwrite[ \t]*\n", "", text, flags=re.M)
    # The import above the calls moved them: the line is the one the file has now.
    moved = text.count("\n") - before
    manual.extend((path, line + moved, f"write(…, {argument}): {said}") for line, argument in unclear)
    return text
