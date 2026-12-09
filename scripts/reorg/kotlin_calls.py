"""Call-shape rewrites for migrate-consumer.py: what a rename of text cannot do, done on Kotlin source by its brackets.

Each rewrite reads a call's top-level arguments (strings, templates, comments and nested brackets skipped), so a call
over many lines is rewritten whole. Every rewrite is idempotent: a call already in the 5.0 shape is left as it is, and
one whose old shape cannot be told apart from the new is reported, never guessed.
"""
import re

OR_THROW = '.orReturn { error("no connection: $it") }'
OUTCOME_IMPORT = "import com.ditchoom.outcome.orReturn"


def skip_string(text, i):
    """Index just past the string literal that starts at text[i]."""
    if text.startswith('"""', i):
        end = text.find('"""', i + 3)
        while end != -1 and text.startswith('""""', end):
            end += 1
        return len(text) if end == -1 else end + 3
    quote = text[i]
    i += 1
    while i < len(text):
        c = text[i]
        if c == "\\":
            i += 2
            continue
        if quote == '"' and text.startswith("${", i):
            i = close_of(text, i + 1) + 1
            continue
        if c == quote:
            return i + 1
        i += 1
    return i


def close_of(text, open_at):
    """Index of the bracket that closes the one at text[open_at]."""
    pairs = {"(": ")", "[": "]", "{": "}"}
    stack = [pairs[text[open_at]]]
    i = open_at + 1
    while i < len(text):
        c = text[i]
        if c in "\"'":
            i = skip_string(text, i)
            continue
        if text.startswith("//", i):
            i = text.find("\n", i)
            if i == -1:
                return len(text)
            continue
        if text.startswith("/*", i):
            i = text.find("*/", i) + 2
            continue
        if c in pairs:
            stack.append(pairs[c])
        elif c in ")]}":
            stack.pop()
            if not stack:
                return i
        i += 1
    raise ValueError("unbalanced brackets")


def arguments(text, open_at, close_at):
    """The top-level arguments of the call whose parentheses are at open_at and close_at, each as (name, value)."""
    return [(n, v) for n, v, _ in noted_arguments(text, open_at, close_at)]


LEADING_COMMENT = re.compile(r"^\s*(//[^\n]*\n|/\*.*?\*/)", re.S)


def noted_arguments(text, open_at, close_at):
    """[arguments], each with the comments written before it (stripped, one per line), so a rewrite can keep them."""
    args, start, i = [], open_at + 1, open_at + 1
    while i < close_at:
        c = text[i]
        if c in "\"'":
            i = skip_string(text, i)
            continue
        if text.startswith("//", i):
            i = text.find("\n", i)
            continue
        if text.startswith("/*", i):
            i = text.find("*/", i) + 2
            continue
        if c in "([{":
            i = close_of(text, i) + 1
            continue
        if c == ",":
            args.append(text[start:i])
            start = i + 1
        i += 1
    args.append(text[start:close_at])
    out = []
    for a in args:
        notes = []
        while m := LEADING_COMMENT.match(a):
            notes.append(m.group(1).strip())
            a = a[m.end() :]
        a = a.strip()
        if not a:
            continue
        m = re.match(r"^([A-Za-z_]\w*)\s*=(?!=)\s*(.*)$", a, re.S)
        out.append((m.group(1), m.group(2).strip(), notes) if m else (None, a, notes))
    return out


def trailing_lambda(text, close_at):
    """(open, close) of a lambda that follows the call's ')' and is its last argument, or None."""
    i = close_at + 1
    while i < len(text) and text[i] in " \t":
        i += 1
    if i < len(text) and text[i] == "{":
        return i, close_of(text, i)
    return None


def in_strings(text):
    """A test of whether an index is inside a string literal (not a comment: samples in docs are rewritten too)."""
    spans, i = [], 0
    while i < len(text):
        c = text[i]
        if text.startswith("//", i):
            j = text.find("\n", i)
            i = len(text) if j == -1 else j
            continue
        if text.startswith("/*", i):
            j = text.find("*/", i)
            i = len(text) if j == -1 else j + 2
            continue
        if c in "\"'":
            j = skip_string(text, i)
            spans.append((i, j))
            i = j
            continue
        i += 1
    return lambda at: any(a < at < b for a, b in spans)


PORTISH = re.compile(r"(?i)(port|^\d+$|^\d[\d_]*$)")
HOSTISH = re.compile(r'(?i)^"|host|name|address|ip\b|localhost')


def old_endpoint_order(first, second):
    """True for (port, host), False for (host, port), None when the two cannot be told apart."""
    if first.startswith('"') or (second is not None and re.match(r"^\d[\d_]*$", second)):
        return False
    if re.match(r"^\d[\d_]*$", first) or (second is not None and second.startswith('"')):
        return True
    p_first, h_first = bool(PORTISH.search(first)), bool(HOSTISH.search(first))
    if p_first and not h_first:
        return True
    if h_first and not p_first:
        return False
    return None


def receiver_lambda(text, lam):
    """The lambda at lam with its parameter made the receiver: `{ s -> body }` becomes `{ val s = this; body }`."""
    o, c = lam
    body = text[o + 1 : c]
    m = re.match(r"^(\s*)([A-Za-z_]\w*)(\s*:\s*[\w.<>?, ]+)?\s*->", body)
    if m:
        name, rest = m.group(2), body[m.end() :]
        if name == "_":
            return "{" + rest + "}"
        return "{ val " + name + " = this" + (rest if rest.startswith("\n") else ";" + rest) + "}"
    if re.search(r"(?<![\w.])it(?![\w])", body):
        lead = re.match(r"^\s*", body).group(0)
        if "\n" in lead:
            return "{" + lead + "val it = this" + body + "}"
        return "{ val it = this;" + body + "}"
    return "{" + body + "}"


def endpoint_args(args, host_names=("hostname", "host")):
    """(host, port, rest) of an old (port, host, ...) call's arguments; host is None when the call named none."""
    positional = [v for n, v in args if n is None]
    named = {n: v for n, v in args if n is not None}
    host = next((named.pop(h) for h in host_names if h in named), None)
    port = named.pop("port", None)
    if port is None and positional:
        port = positional.pop(0)
    if host is None and positional:
        host = positional.pop(0)
    return host, port, positional, named


def rewrite_connects(text, path, manual):
    """ClientSocket.connect / connectTls / transport: host first, TLS on the config, Outcome answered."""
    out, last, changed = [], 0, False
    pattern = re.compile(r"(?<![\w.])ClientSocket\.(connectTls|connect|transport)\(")
    quoted = in_strings(text)
    for m in pattern.finditer(text):
        if m.start() < last or quoted(m.start()) or re.search(r"fun\s+(<[^>]*>\s*)?$", text[max(0, m.start() - 60) : m.start()]):
            continue
        kind, open_at = m.group(1), m.end() - 1
        try:
            close_at = close_of(text, open_at)
            args = arguments(text, open_at, close_at)
        except ValueError:
            continue
        line = text.count("\n", 0, m.start()) + 1
        named = {n for n, _ in args if n}
        positional = [v for n, v in args if n is None]
        lam = trailing_lambda(text, close_at) if kind != "transport" else None
        lambda_is_arg = any(n == "lambda" for n in named) or (positional and positional[-1].lstrip().startswith("{"))
        if lambda_is_arg:
            manual.append((path, line, f"ClientSocket.{kind}: pass the block as a trailing lambda, then run again"))
            continue
        if kind != "connectTls":
            if "host" in named and "hostname" not in named:
                continue  # already 5.0
            if not named & {"hostname", "port"}:
                if not positional:
                    continue
                order = old_endpoint_order(positional[0], positional[1] if len(positional) > 1 else None)
                if order is False:
                    continue
                if order is None:
                    manual.append((path, line, f"ClientSocket.{kind}: cannot tell port from host here; 5.0 takes (host, port)"))
                    continue
        host, port, rest, extra = endpoint_args(args)
        if host is None:
            host = '"localhost"'
            manual.append((path, line, f"ClientSocket.{kind}: no host was named; 5.0 needs one (\"localhost\" put in)"))
        if kind == "connectTls":
            tls = extra.pop("tls", rest.pop(0) if rest else "TlsConfig.Default")
            config = extra.pop("config", rest.pop(0) if rest else "TransportConfig.Default")
            config = f"{config}.withTls({tls})" if re.match(r"^[\w.]+(\(\))?$", config) else f"({config}).withTls({tls})"
            new_args = [host, port, config]
            manual.append((path, line, "connectTls: TLS is TransportConfig.withTls now; what the handshake settled is socket.tls"))
        else:
            new_args = [host, port] + rest + ([extra.pop("config")] if "config" in extra else [])
        new_args += [f"{n} = {v}" for n, v in extra.items()]
        call = f"ClientSocket.{'transport' if kind == 'transport' else 'connect'}({', '.join(new_args)})"
        end = close_at + 1
        if lam:
            call += " " + receiver_lambda(text, lam)
            end = lam[1] + 1
        if kind != "transport":
            call += OR_THROW
            manual.append((path, line, "ClientSocket.connect answers an Outcome now; .orReturn { error(..) } keeps the old throw"))
        out.append(text[last : m.start()])
        out.append(call)
        last, changed = end, True
    if not changed:
        return text
    out.append(text[last:])
    return with_import("".join(out), OUTCOME_IMPORT) if OR_THROW in "".join(out) else "".join(out)


# A member whose block took the value as its parameter and now takes it as the receiver: old name -> new name.
RECEIVER_BLOCKS = {"handleConnections": "serve"}


def rewrite_receiver_blocks(text):
    """`listener.handleConnections { c -> body }` becomes `listener.serve { val c = this; body }`."""
    pattern = re.compile(rf"(?<![\w])({'|'.join(RECEIVER_BLOCKS)})(\s*)(?=\{{)")
    quoted = in_strings(text)
    out, last = [], 0
    for m in pattern.finditer(text):
        if m.start() < last or quoted(m.start()):
            continue
        if re.search(r"fun\s+(\w+\.)?$", text[max(0, m.start() - 40) : m.start()]):
            continue
        lam = (m.end(), close_of(text, m.end()))
        out.append(text[last : m.start()])
        out.append(RECEIVER_BLOCKS[m.group(1)] + m.group(2) + receiver_lambda(text, lam))
        last = lam[1] + 1
    if not out:
        return text
    out.append(text[last:])
    return "".join(out)


def rewrite_builders(text, builders, path, manual):
    """`Type(a = x, b = y)` becomes `Type.Default.withA(x).withB(y)`; `Type()` becomes `Type.Default`."""
    if not builders:
        return text
    types = "|".join(sorted(map(re.escape, builders), key=len, reverse=True))
    pattern = re.compile(rf"(?<![\w.])({types})\(")
    out, last = [], 0
    quoted = in_strings(text)
    for m in pattern.finditer(text):
        if m.start() < last or quoted(m.start()):
            continue
        before = text[max(0, m.start() - 40) : m.start()]
        if re.search(r"(class|constructor|fun)\s*$", before):
            continue
        kind, open_at = m.group(1), m.end() - 1
        try:
            close_at = close_of(text, open_at)
            noted = noted_arguments(text, open_at, close_at)
        except ValueError:
            continue
        args = [(n, v) for n, v, _ in noted]
        notes = {n: c for n, _, c in noted}
        line = text.count("\n", 0, m.start()) + 1
        methods = builders[kind]
        if any(n is None for n, _ in args) or any(n not in methods for n, _ in args):
            unknown = [n or v for n, v in args if n is None or n not in methods]
            manual.append((path, line, f"{kind}(...): {', '.join(unknown)} has no with… here; start from {kind}.Default"))
            continue
        for n, v in args:
            if type(methods[n]) is not str:
                manual.append((path, line, f"{kind}({n} = {v}): moved, {methods[n]}"))
        kept = [(n, v) for n, v in args if v != "null" and type(methods[n]) is str]
        call = f"{kind}.Default" + "".join(("\n" + "\n".join(notes[n]) + "\n" if notes[n] else "") + f".{methods[n]}({v})" for n, v in kept)
        out.append(text[last : m.start()])
        out.append(call)
        last = close_at + 1
    if not out:
        return text
    out.append(text[last:])
    return "".join(out)


def rewrite_copies(text, builders, path, manual):
    """`x.copy(a = v, b = w)` becomes `x.withA(v).withB(w)` when every name is a setting of exactly one builder type
    this file names; a copy whose names fit no such type, or more than one, is left alone."""
    named = [k for k in builders if re.search(rf"(?<![\w]){re.escape(k)}(?![\w])", text)]
    if not named:
        return text
    quoted = in_strings(text)
    out, last = [], 0
    for m in re.finditer(r"\.copy\(", text):
        if m.start() < last or quoted(m.start()):
            continue
        open_at = m.end() - 1
        try:
            close_at = close_of(text, open_at)
            noted = noted_arguments(text, open_at, close_at)
        except ValueError:
            continue
        if not noted or any(n is None for n, _, _ in noted):
            continue
        fits = [k for k in named if all(n in builders[k] for n, _, _ in noted)]
        if len(fits) != 1:
            continue
        methods = builders[fits[0]]
        line = text.count("\n", 0, m.start()) + 1
        if any(v == "null" for _, v, _ in noted):
            # `copy(tls = null)` takes a setting away; its with… cannot (TransportConfig's is withoutTls()).
            manual.append((path, line, f"{fits[0]}.copy(..= null): unset it with the type's without…/Default"))
            continue
        for n, v, _ in noted:
            if type(methods[n]) is not str:
                manual.append((path, line, f"{fits[0]}.copy({n} = {v}): moved, {methods[n]}"))
        kept = [(n, v, c) for n, v, c in noted if type(methods[n]) is str]
        out.append(text[last : m.start()])
        out.append("".join(("\n" + "\n".join(c) + "\n" if c else "") + f".{methods[n]}({v})" for n, v, c in kept))
        last = close_at + 1
    if not out:
        return text
    out.append(text[last:])
    return "".join(out)


def with_import(text, imp):
    if re.search(rf"^{re.escape(imp)}$", text, re.M):
        return text
    imports = list(re.finditer(r"^import .*$", text, re.M))
    if imports:
        at = imports[-1].end()
        return text[:at] + "\n" + imp + text[at:]
    pkg = re.search(r"^package .*$", text, re.M)
    if pkg:
        return text[: pkg.end()] + "\n\n" + imp + text[pkg.end() :]
    return imp + "\n" + text
