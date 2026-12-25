"""The alpha09 shape of the calls that open a connection or a listener, for migrate-consumer.py.

alpha08's `TcpConnection.connect(host, port, config)` is alpha09's `connectTcp(Dial(host, port), config, tls = , options = )`, and
so on for bind, QUIC, HTTP/3 and WebTransport (docs/docs/migration/alpha09.md, "Find and replace" and "TCP and TLS settings are
arguments"). Each rewrite reads the call's top-level arguments, so a call over many lines is rewritten whole, and each is
idempotent: the new names are not matched again.

What cannot be done mechanically and safely is left as it was, with a `// TODO(migrate alpha09): ...` line above it that names the
guide's section, and is also listed by the tool (exit status 1). That is a host or port whose meaning the text does not show, a
host name a bind would listen on, a QuicPeer held in a variable, a network seam, and a socket option held in an IoTuning.
"""
import re

from kotlin_calls import (
    NO_DELAY_OFF,
    OR_THROW,
    OUTCOME_IMPORT,
    close_of,
    arguments,
    in_strings,
    old_endpoint_order,
    receiver_lambda,
    skip_string,
    trailing_lambda,
    with_import,
)

TODO = "TODO(migrate alpha09): "
START, END = "\x00", "\x01"

GUIDE_DIAL = '"Typed dial and bind"'
GUIDE_SETTINGS = '"TCP and TLS settings are arguments"'
GUIDE_OWNER = '"The connection owner"'

IMPORTS = {
    "connectTcp": "com.ditchoom.tcp.connectTcp",
    "bindTcp": "com.ditchoom.tcp.bindTcp",
    "TcpOptions": "com.ditchoom.tcp.TcpOptions",
    "Dial": "com.ditchoom.address.Dial",
    "BindTo": "com.ditchoom.address.BindTo",
    "Port": "com.ditchoom.address.Port",
    "LocalPort": "com.ditchoom.address.LocalPort",
    "Backlog": "com.ditchoom.address.Backlog",
    "Stack": "com.ditchoom.address.Stack",
    "IpFamily": "com.ditchoom.address.IpFamily",
    "IpAddress": "com.ditchoom.address.IpAddress",
    "connectQuic": "com.ditchoom.quic.connectQuic",
    "bindQuic": "com.ditchoom.quic.bindQuic",
    "connectHttp3": "com.ditchoom.http.h3.client.connectHttp3",
    "bindHttp3": "com.ditchoom.http.h3.server.bindHttp3",
    "Origin": "com.ditchoom.http.Origin",
    "Url": "com.ditchoom.http.Url",
    "connectWebTransport": "com.ditchoom.webtransport.connectWebTransport",
}


def todo(message):
    """A marker in the text that place_todos turns into a comment line above the line it sits on."""
    return f"{START}{TODO}{message}{END}"


def place_todos(text):
    """Each marker becomes a `// TODO(migrate alpha09): ...` line above its line, at that line's indentation."""
    if START not in text:
        return text
    out = []
    for line in text.split("\n"):
        notes = re.findall(rf"{START}([^{END}]*){END}", line)
        if notes:
            line = re.sub(rf"{START}[^{END}]*{END}", "", line)
            indent = re.match(r"\s*", line).group(0)
            # the line above already says it (a call left as it was, run again): not said twice
            out.extend(f"{indent}// {note}" for note in notes if not (out and out[-1].strip() == f"// {note}"))
        out.append(line)
    return "\n".join(out)


def is_int(s):
    return re.fullmatch(r"\d[\d_]*", s) is not None


def is_string(s):
    return len(s) >= 2 and s.startswith('"') and s.endswith('"') and "$" not in s


def port_arg(p):
    """A bind's port as a LocalPort or a Port."""
    if is_int(p):
        return "LocalPort.Ephemeral" if int(p.replace("_", "")) == 0 else f"Port({p})"
    return p if p.startswith(("Port(", "LocalPort.")) else f"Port({p})"


def params(args, order):
    """{parameter: text} of a call's arguments, positional ones named from `order`; None when there are more than it knows."""
    values, at = {}, 0
    for name, value in args:
        if name is None:
            if at >= len(order):
                return None
            values[order[at]] = value
            at += 1
        else:
            values[name] = value
    return values


def top_level_calls(expr):
    """[(start, end, name, args)] of each `.name(args)` that sits at the top level of `expr`."""
    found, i = [], 0
    while i < len(expr):
        c = expr[i]
        if c in "\"'":
            i = skip_string(expr, i)
            continue
        m = re.compile(r"\.(\w+)\(").match(expr, i)
        if m:
            j = close_of(expr, m.end() - 1)
            found.append((i, j + 1, m.group(1), expr[m.end() : j].strip()))
            i = j + 1
            continue
        if c in "([{":
            i = close_of(expr, i) + 1
            continue
        i += 1
    return found


# No-delay is on for every TCP socket since alpha14: it has no setting, so it migrates to nothing (drop_no_delay). Only an explicit
# "off" is said, in the tool's list (NO_DELAY_OFF).
SOCKET_OPTIONS = re.compile(r"tcpNoDelay|keepAlive|reuseAddress|withNoDelay|withKeepAlive|withReuseAddress|withReceiveBuffer|withSendBuffer")


def no_delay_off(arg):
    """True when the argument of an old `withNoDelay(..)` / `setNoDelay(..)` / `tcpNoDelay = ..` turns no-delay off or cannot be told."""
    return arg.strip() not in ("", "true", "noDelay = true", "enabled = true")


def line_start(text, at):
    """Index of the start of the line `at` is on."""
    return text.rfind("\n", 0, at) + 1


def drop_argument(text, start, end):
    """`text` without the call argument that spans [start, end): its comma goes with it, and its line when it had the line to itself."""
    after = end
    while after < len(text) and text[after] in " \t":
        after += 1
    comma = after < len(text) and text[after] == ","
    if comma:
        after += 1
    ls = line_start(text, start)
    eol = text.find("\n", after)
    rest = text[after : eol if eol >= 0 else len(text)]
    if text[ls:start].strip() == "" and rest.strip() == "":
        return text[:ls] + text[eol + 1 :] if eol >= 0 else text[:ls]
    if comma:
        while after < len(text) and text[after] in " \t":
            after += 1
        return text[:start] + text[after:]
    before = start
    while before > 0 and text[before - 1] in " \t\n":
        before -= 1
    if before > 0 and text[before - 1] == ",":
        return text[: before - 1] + text[end:]
    return text[:start] + text[end:]


OPTIONS_ARG = re.compile(r"(?<![\w.])options\s*=\s*(?:com\.ditchoom\.tcp\.)?TcpOptions\.Default$")


def drop_no_delay(text, path, manual):
    """No-delay is not a setting any more (TCP always sends at once): `.withNoDelay()` leaves a chain, `options = TcpOptions.Default`
    (what is left of an options argument that held only it) leaves a call, a statement `x.setNoDelay(true)` leaves the block.
    Turning it off (`withNoDelay(false)`, `setNoDelay(false)`) is dropped too and said in the tool's list: that no longer exists."""
    while True:
        quoted = in_strings(text)
        for m in re.finditer(r"\.\s*(withNoDelay|setNoDelay)\s*\(", text):
            at = m.start()
            if quoted(at) or "//" in text[line_start(text, at) : at] or text[line_start(text, at) : at].lstrip().startswith("*"):
                continue
            close = close_of(text, m.end() - 1)
            arg = text[m.end() : close].strip()
            line = text.count("\n", 0, at) + 1
            ls = line_start(text, at)
            if m.group(1) == "setNoDelay":
                # only a whole statement `receiver.setNoDelay(true)` goes; a call whose result is used stays
                eol = text.find("\n", close)
                eol = len(text) if eol < 0 else eol
                head = text[ls:at]
                if text[close + 1 : eol].strip() or not head.strip() or re.search(r"[=({,]|\breturn\b", head):
                    continue
                if no_delay_off(arg):
                    manual.append((path, line, NO_DELAY_OFF))
                text = text[:ls] + text[eol + 1 :]
                break
            if no_delay_off(arg):
                manual.append((path, line, NO_DELAY_OFF))
            cut = at
            while cut > 0 and text[cut - 1] in " \t\n":
                cut -= 1
            if "\n" not in text[cut:at]:
                cut = at
            text = text[:cut] + text[close + 1 :]
            # `options = TcpOptions.Default` is all that is left of the argument: the call takes the default instead
            am = OPTIONS_ARG.search(text[max(0, cut - 80) : cut])
            if am and not re.match(r"[.\w]", text[cut : cut + 1]):
                text = drop_argument(text, max(0, cut - 80) + am.start(), cut)
            break
        else:
            return text


def split_config(expr, server, used):
    """(config or None, tls or None, options or None, notes): a TransportConfig expression with what moved out of it taken out.

    TLS and the TCP options are arguments of the call now, not settings of the config, so they come out of a chain of `.withX(...)`
    on it, and out of a `TransportConfig(tls = ...)` constructor. A network seam, or socket options held in an IoTuning, are not
    moved: the notes say so, and the setting stays where it is."""
    notes, tls, options = [], None, None
    expr = expr.strip()
    base = re.match(r"^(?:com\.ditchoom\.socket\.)?TransportConfig\.(LOW_LATENCY|tlsDefault|tlsInsecure)(?![\w])", expr)
    if base:
        expr = "TransportConfig.Default" + expr[base.end() :]
        if base.group(1) != "LOW_LATENCY":
            tls = "TlsConfig.Default" if base.group(1) == "tlsDefault" else "TlsConfig.Insecure"
    cut = []
    for start, end, name, arg in top_level_calls(expr):
        if name == "withTls" and not server:
            tls, _ = arg, cut.append((start, end))
        elif name == "withServerTls" and server:
            tls, _ = arg, cut.append((start, end))
        elif name == "withoutTls":
            cut.append((start, end))
        elif name in ("withTls", "withServerTls"):
            notes.append(f"{name} is for the other side of a connection; see {GUIDE_SETTINGS} in the alpha09 migration guide")
        elif name == "withNetwork":
            cut.append((start, end))
            notes.append(f"the config's network seam is no longer a config setting; see {GUIDE_SETTINGS} in the alpha09 migration guide")
        elif name == "withIo" and re.fullmatch(r"(?:IoTuning\.Default|\w+\.io)\s*\.withNoDelay\(\)", arg.strip()):
            cut.append((start, end))
        elif name == "withIo" and SOCKET_OPTIONS.search(arg):
            notes.append(f"the socket options in IoTuning moved to the options argument; see {GUIDE_SETTINGS} in the alpha09 migration guide")
    for start, end in reversed(cut):
        expr = expr[:start] + expr[end:]
    ctor = re.match(r"^(?:com\.ditchoom\.socket\.)?TransportConfig\(", expr)
    if ctor and close_of(expr, ctor.end() - 1) == len(expr) - 1:
        kept = []
        for n, v in arguments(expr, ctor.end() - 1, len(expr) - 1):
            if n == "tls" and v != "null" and not server:
                tls = v
            elif n == "tls":
                pass
            else:
                kept.append(f"{n} = {v}" if n else v)
        expr = f"TransportConfig({', '.join(kept)})"
    if tls and tls.strip() != "null":
        used.add("tls")
    if options:
        used.add("TcpOptions")
    config = None if expr in ("TransportConfig.Default", "TransportConfig()", "") else expr
    return config, tls, options, notes


class Call:
    """One call found in the text, as its arguments and the block that follows it."""

    def __init__(self, text, m, path, manual):
        self.text, self.m, self.path, self.manual = text, m, path, manual
        self.open_at = m.end() - 1
        self.line = text.count("\n", 0, m.start()) + 1
        self.close_at = close_of(text, self.open_at)
        self.args = arguments(text, self.open_at, self.close_at)
        self.lam = trailing_lambda(text, self.close_at)
        self.used = set()

    def block_as_argument(self):
        positional = [v for n, v in self.args if n is None]
        return any(n == "lambda" for n, _ in self.args) or bool(positional and positional[-1].lstrip().startswith("{"))

    def leave(self, why):
        """The call stays as it is, with a TODO above it and a line in the tool's list."""
        self.manual.append((self.path, self.line, why))
        return None

    def result(self, call, owner_needed=False):
        end = self.close_at + 1
        if self.lam:
            call += " " + receiver_lambda(self.text, self.lam)
            end = self.lam[1] + 1
        elif owner_needed:
            call = todo(f"this call has no block, so it needs an owner: call it on a ConnectionScope; see {GUIDE_OWNER} in the alpha09 migration guide") + call
            self.manual.append((self.path, self.line, f"no block: call it on a ConnectionScope; see {GUIDE_OWNER} in the alpha09 migration guide"))
        return call, end


def refuse(call, message):
    """Leave `call` as it is: a TODO marker in front of it, and the tool's list."""
    call.manual.append((call.path, call.line, message))
    return todo(message) + call.text[call.m.start() : call.m.end()], call.m.end()


def dial_of(host, port):
    return f"Dial({host}, {port})"


def bind_to(host, port, used):
    """(BindTo expression, note) for a bind of `host` (None: every address) on `port`; the expression is None when no text decides it."""
    used.update({"BindTo"})
    if port is None:
        return None, "the bind names no port"
    p = port_arg(port)
    if p.startswith("Port(") or p.startswith("LocalPort."):
        used.add("Port" if p.startswith("Port(") else "LocalPort")
    note = None
    if not is_int(port) and not port.startswith(("Port(", "LocalPort.")):
        note = f"the port is a variable and Port(..) refuses 0: if it can be 0, say BindTo.Ephemeral; see {GUIDE_DIAL} in the alpha09 migration guide"
    if host is None or host == "null":
        if p == "LocalPort.Ephemeral":
            return "BindTo.Ephemeral", note
        return f"BindTo.anyAddress({p})", note
    if is_string(host):
        text = host[1:-1]
        if text in ("::", "*"):
            return f"BindTo.anyAddress({p})", note
        if text == "0.0.0.0":
            used.add("Stack")
            return f"BindTo.anyAddress({p}, Stack.V4Only)", note
        if text in ("127.0.0.1", "localhost"):
            return f"BindTo.loopback({p})", note
        if text == "::1":
            used.add("IpFamily")
            return f"BindTo.loopback({p}, IpFamily.V6)", note
        if re.fullmatch(r"\d{1,3}(\.\d{1,3}){3}", text) or ":" in text:
            used.add("IpAddress")
            return f"BindTo.at(IpAddress({host}), {p})", note
        return None, f"a bind to the host name {host}: choose the address with BindTo.at(IpAddress(..), port)"
    return None, f"a bind to {host}: its address is not in the text; choose BindTo.anyAddress, BindTo.loopback or BindTo.at"


def backlog_arg(value, used):
    if value is None or value == "0":
        return None
    used.add("Backlog")
    return f"Backlog.AtMost({value})" if is_int(value) else f"Backlog.AtMost({value})"


def pop(values, *names):
    for n in names:
        if n in values:
            return values.pop(n)
    return None


def rewrite_all(text, path, manual):
    """Every alpha08 and older open call in `text` in its alpha09 shape; the TODOs placed."""
    used = set()
    text = drop_no_delay(text, path, manual)
    text = rewrite_calls(text, path, manual, used)
    text = rewrite_peers(text, used)
    text = place_todos(text)
    text = mark_settings(text)
    for name in sorted(used):
        imp = IMPORTS.get(name)
        if imp and not re.search(rf"^import [\w.]*\.{name}\s*$", text, re.M) and not re.search(rf"^import {re.escape(imp.rpartition('.')[0])}\.\*\s*$", text, re.M):
            text = with_import(text, f"import {imp}")
    if OR_THROW in text:
        text = with_import(text, OUTCOME_IMPORT)
    return text


PATTERN = re.compile(
    r"(?<![\w$])(?:(?P<tcp>ClientSocket|TcpConnection)\.(?P<tk>connectTls|connect|transport)"
    r"|(?P<bind>TcpListener)\.bind"
    r"|(?P<qc>QuicConnection)\.connect"
    r"|(?P<ql>QuicListener)\.bind"
    r"|(?P<h3c>withHttp3Connection)"
    r"|(?P<h3s>withHttp3Server)"
    r"|(?:(?<=\.)|(?<![\w.]))(?P<wt>connectWebTransport))\("
)


def rewrite_calls(text, path, manual, used):
    out, last, quoted = [], 0, in_strings(text)
    for m in PATTERN.finditer(text):
        if m.start() < last or quoted(m.start()) or re.search(r"fun\s+(<[^>]*>\s*)?(\w+\.)?$", text[max(0, m.start() - 60) : m.start()]):
            continue
        if text[text.rfind("\n", 0, m.start()) + 1 : m.start()].lstrip().startswith(("//", "*", "/*")):
            continue  # a comment, a TODO this tool wrote among them
        try:
            call = Call(text, m, path, manual)
        except ValueError:
            continue
        if call.block_as_argument():
            manual.append((path, call.line, f"{m.group(0)[:-1]}: pass the block as a trailing lambda, then run again"))
            continue
        if m.group("tcp"):
            done = tcp_connect(call, m.group("tcp"), m.group("tk"), used)
        elif m.group("bind"):
            done = tcp_bind(call, used)
        elif m.group("qc"):
            done = quic_connect(call, used)
        elif m.group("ql"):
            done = quic_bind(call, used)
        elif m.group("h3c"):
            done = http3_connect(call, used)
        elif m.group("h3s"):
            done = http3_bind(call, used)
        else:
            done = web_transport(call, used)
        if done is None:
            continue
        new, end = done
        out.append(text[last : m.start()])
        out.append(new)
        last = end
    if not out:
        return text
    out.append(text[last:])
    return "".join(out)


def endpoint(call, kind):
    """(host, port, rest, extra) of an old connect's arguments, or None (left as it was) when host and port cannot be told apart."""
    positional = [v for n, v in call.args if n is None]
    named = {n: v for n, v in call.args if n is not None}
    host = pop(named, "host", "hostname")
    port = named.pop("port", None)
    if host is None and port is None and positional:
        order = old_endpoint_order(positional[0], positional[1] if len(positional) > 1 else None)
        if order is None:
            return None
        positional = list(positional)
        first, second = positional.pop(0), (positional.pop(0) if positional else None)
        host, port = (second, first) if order else (first, second)
    else:
        if port is None and positional:
            port = positional.pop(0)
        if host is None and positional:
            host = positional.pop(0)
    return host, port, positional, named


def tcp_connect(call, receiver, kind, used):
    positional = [v for n, v in call.args if n is None]
    named = {n for n, _ in call.args if n}
    if kind == "transport" and (named & {"to"} or (positional and re.match(r"^(Dial\b|[\w.]*\.dial$)", positional[0]))):
        return None  # already alpha09
    shown = f"{receiver}.{kind}"
    found = endpoint(call, kind)
    if found is None:
        return refuse(call, f"{shown}: cannot tell the host from the port here; write {'connectTcp' if kind != 'transport' else 'TcpConnection.transport'}(Dial(host, port), ..) by hand, see {GUIDE_DIAL} in the alpha09 migration guide")
    host, port, rest, extra = found
    if host is None or port is None:
        return refuse(call, f"{shown}: the host or the port is not named here; write connectTcp(Dial(host, port), ..) by hand, see {GUIDE_DIAL} in the alpha09 migration guide")
    used.add("Dial")
    tls_value = None
    if kind == "connectTls":
        tls_value = extra.pop("tls", rest.pop(0) if rest else "TlsConfig.Default")
    config_expr = extra.pop("config", rest.pop(0) if rest else None)
    notes = []
    config = tls = options = None
    if config_expr is not None:
        config, tls, options, notes = split_config(config_expr, False, used)
    tls = tls_value or tls
    args = [dial_of(host, port)]
    if config:
        args.append(config)
    if tls:
        args.append(f"tls = {tls}")
    if options:
        args.append(f"options = {options}")
    args += [f"{n} = {v}" for n, v in extra.items()]
    prefix = "".join(todo(n) for n in notes)
    if kind == "transport":
        return prefix + f"TcpConnection.transport({', '.join(args)})", call.close_at + 1
    used.add("connectTcp")
    new, end = call.result(f"connectTcp({', '.join(args)})", owner_needed=call.lam is None)
    if call.lam and receiver == "ClientSocket":
        new += OR_THROW
        call.manual.append((call.path, call.line, "the connect answers an Outcome now; .orReturn { error(..) } keeps the old throw"))
    if tls and kind == "connectTls":
        call.manual.append((call.path, call.line, "connectTls: TLS is the tls argument of connectTcp now; what the handshake settled is socket.tls"))
    for n in notes:
        call.manual.append((call.path, call.line, n))
    return prefix + new, end


def tcp_bind(call, used):
    values = params(call.args, ["port", "config", "host", "backlog"])
    if values is None:
        return refuse(call, f"TcpListener.bind: more arguments than alpha08's; write bindTcp(BindTo.., ..) by hand, see {GUIDE_DIAL} in the alpha09 migration guide")
    port, host, backlog = values.pop("port", None), values.pop("host", None), values.pop("backlog", None)
    at, note = bind_to(host, port, used)
    if at is None:
        return refuse(call, f"TcpListener.bind: {note}; write bindTcp(BindTo.., ..) by hand, see {GUIDE_DIAL} in the alpha09 migration guide")
    config, tls, options, notes = (None, None, None, [])
    if "config" in values:
        config, tls, options, notes = split_config(values.pop("config"), True, used)
    args = [at]
    if config:
        args.append(config)
    if (b := backlog_arg(backlog, used)) is not None:
        args.append(f"backlog = {b}")
    if tls:
        args.append(f"tls = {tls}")
    if options:
        args.append(f"options = {options}")
    args += [f"{n} = {v}" for n, v in values.items()]
    used.add("bindTcp")
    new, end = call.result(f"bindTcp({', '.join(args)})", owner_needed=call.lam is None)
    extra = ([note] if note else []) + notes
    for n in extra:
        call.manual.append((call.path, call.line, n))
    return "".join(todo(n) for n in extra) + new, end


def quic_connect(call, used):
    positional = [v for n, v in call.args if n is None]
    named = {n: v for n, v in call.args if n}
    if "peer" in named or (len(positional) > 1 and positional[1].startswith("QuicPeer.Named(")):
        values = params(call.args, ["engine", "peer", "alpn", "options", "config"])
        if values is None:
            return refuse(call, f"QuicConnection.connect: more arguments than alpha08's; write connectQuic(..) by hand, see {GUIDE_DIAL} in the alpha09 migration guide")
        peer = values.pop("peer", None)
        m = re.match(r"^QuicPeer\.Named\(", peer or "")
        if not m:
            return refuse(call, f"QuicConnection.connect: the QuicPeer is held in a variable; it is a Dial now, so build one with Dial(host, port), see {GUIDE_DIAL} in the alpha09 migration guide")
        inner = [v for _, v in arguments(peer, m.end() - 1, len(peer) - 1)]
        if len(inner) != 2:
            return refuse(call, f"QuicConnection.connect: the QuicPeer here has no host and port to read; see {GUIDE_DIAL} in the alpha09 migration guide")
        to = dial_of(inner[0], inner[1])
    else:
        by_host = "host" in named or "hostname" in named or "port" in named
        if by_host:
            values = params(call.args, ["engine", "host", "port", "alpn", "options", "config"])
        elif len(positional) >= 3 and (is_string(positional[1]) or old_endpoint_order(positional[1], positional[2]) is False):
            values = params(call.args, ["engine", "host", "port", "alpn", "options", "config"])
        else:
            return refuse(call, f"QuicConnection.connect: a host and port, or a QuicPeer in a variable (a Dial now); write connectQuic(engine, Dial(host, port), alpn) by hand, see {GUIDE_DIAL} in the alpha09 migration guide")
        if values is None:
            return refuse(call, f"QuicConnection.connect: more arguments than alpha08's; write connectQuic(..) by hand, see {GUIDE_DIAL} in the alpha09 migration guide")
        host, port = pop(values, "host", "hostname"), values.pop("port", None)
        if host is None or port is None:
            return refuse(call, f"QuicConnection.connect: the host or the port is not named here; write connectQuic(engine, Dial(host, port), alpn) by hand, see {GUIDE_DIAL} in the alpha09 migration guide")
        to = dial_of(host, port)
    engine, alpn = values.pop("engine", None), values.pop("alpn", None)
    if engine is None or alpn is None:
        return refuse(call, f"QuicConnection.connect: the engine or the Alpn is not named here; write connectQuic(engine, Dial(host, port), alpn) by hand, see {GUIDE_DIAL} in the alpha09 migration guide")
    used.update({"Dial", "connectQuic"})
    args = [engine, to, alpn] + [f"{n} = {v}" for n, v in values.items()]
    new, end = call.result(f"connectQuic({', '.join(args)})", owner_needed=call.lam is None)
    return new, end


def quic_bind(call, used):
    values = params(call.args, ["engine", "port", "alpn", "tls", "options", "host", "config"])
    if values is None:
        return refuse(call, f"QuicListener.bind: more arguments than alpha08's; write bindQuic(..) by hand, see {GUIDE_DIAL} in the alpha09 migration guide")
    engine, port, alpn, tls, host = (values.pop(k, None) for k in ("engine", "port", "alpn", "tls", "host"))
    if engine is None or alpn is None or tls is None:
        return refuse(call, f"QuicListener.bind: the engine, the Alpn or the tls is not named here (channel binds have no alpha09 shape yet); write bindQuic(engine, BindTo.., alpn, tls) by hand, see {GUIDE_DIAL} in the alpha09 migration guide")
    at, note = bind_to(host, port, used)
    if at is None:
        return refuse(call, f"QuicListener.bind: {note}; write bindQuic(engine, BindTo.., alpn, tls) by hand, see {GUIDE_DIAL} in the alpha09 migration guide")
    used.add("bindQuic")
    args = [engine, at, alpn, tls] + [f"{n} = {v}" for n, v in values.items()]
    new, end = call.result(f"bindQuic({', '.join(args)})", owner_needed=call.lam is None)
    if note:
        call.manual.append((call.path, call.line, note))
    return (todo(note) if note else "") + new, end


def http3_connect(call, used):
    values = params(call.args, ["engine", "hostname", "port", "quicOptions", "connectionOptions", "maxPushId", "webTransport"])
    if values is None:
        return refuse(call, f"withHttp3Connection: more arguments than alpha08's; write connectHttp3(engine, Origin.Https(host, port)) by hand, see {GUIDE_DIAL} in the alpha09 migration guide")
    engine, host, port = values.pop("engine", None), pop(values, "hostname", "host"), values.pop("port", None)
    if engine is None or host is None:
        return refuse(call, f"withHttp3Connection: the engine or the host is not named here; write connectHttp3(engine, Origin.Https(host, port)) by hand, see {GUIDE_DIAL} in the alpha09 migration guide")
    if "connectionOptions" in values:
        values["config"] = values.pop("connectionOptions")
    used.update({"Origin", "connectHttp3"})
    origin = f"Origin.Https({host}{', ' + port if port else ''})"
    args = [engine, origin] + [f"{n} = {v}" for n, v in values.items()]
    new, end = call.result(f"connectHttp3({', '.join(args)})")
    return new, end


def http3_bind(call, used):
    order = ["engine", "port", "tlsConfig", "host", "quicOptions", "connectionOptions", "qpackCapacity", "replaySafety", "webTransport", "onWebTransport", "onRequest"]
    values = params(call.args, order)
    if values is None:
        return refuse(call, f"withHttp3Server: more arguments than alpha08's; write bindHttp3(engine, tls, at = BindTo..) by hand, see {GUIDE_DIAL} in the alpha09 migration guide")
    engine, port, host = values.pop("engine", None), values.pop("port", None), values.pop("host", None)
    tls = values.pop("tlsConfig", None) or values.pop("certificate", None)
    if engine is None or tls is None:
        return refuse(call, f"withHttp3Server: the engine or the tls is not named here; write bindHttp3(engine, tls, at = BindTo..) by hand, see {GUIDE_DIAL} in the alpha09 migration guide")
    at, note = bind_to(host, port if port is not None else "0", used)
    if at is None:
        return refuse(call, f"withHttp3Server: {note}; write bindHttp3(engine, tls, at = BindTo..) by hand, see {GUIDE_DIAL} in the alpha09 migration guide")
    if "connectionOptions" in values:
        values["config"] = values.pop("connectionOptions")
    used.add("bindHttp3")
    args = [engine, tls, f"at = {at}"] + [f"{n} = {v}" for n, v in values.items()]
    new, end = call.result(f"bindHttp3({', '.join(args)})")
    if note:
        call.manual.append((call.path, call.line, note))
    return (todo(note) if note else "") + new, end


def web_transport(call, used):
    positional = [v for n, v in call.args if n is None]
    named = {n: v for n, v in call.args if n}
    url = named.get("url", positional[0] if positional else None)
    if url is None or not is_string(url):
        return None  # a Url already, or a request the member form takes: not a text this can read
    used.update({"Url", "connectWebTransport"})
    args = [f"Url.Https({url})" if n is None and v == url else (f"{n} = Url.Https({v})" if n == "url" else (f"{n} = {v}" if n else v)) for n, v in call.args]
    prefix = call.text[call.m.start() : call.open_at]
    new, end = call.result(f"{prefix}({', '.join(args)})")
    if not url.startswith('"https://'):
        call.manual.append((call.path, call.line, f"connectWebTransport({url}): WebTransport needs an https URL; Url.Https refuses any other, see {GUIDE_DIAL} in the alpha09 migration guide"))
    return new, end


def rewrite_peers(text, used):
    """`QuicPeer.Named(host, port)` is `Dial(host, port)`."""
    pattern = re.compile(r"(?<![\w.])QuicPeer\.Named\(")
    quoted = in_strings(text)
    out, last = [], 0
    for m in pattern.finditer(text):
        if m.start() < last or quoted(m.start()):
            continue
        try:
            close_at = close_of(text, m.end() - 1)
        except ValueError:
            continue
        out.append(text[last : m.start()])
        out.append("Dial(" + text[m.end() : close_at] + ")")
        last = close_at + 1
        used.add("Dial")
    if not out:
        return text
    out.append(text[last:])
    return "".join(out)


SETTINGS = re.compile(r"\.(withTls|withoutTls|withServerTls|withNetwork)\(|(?<![\w.])TransportConfig\.(tlsDefault|tlsInsecure)(?![\w])")


def mark_settings(text):
    """A TransportConfig setting that moved out of the config and was not inside a call this could rewrite: a TODO above its line."""
    quoted = in_strings(text)
    lines = text.split("\n")
    out, offset = [], 0
    for number, line in enumerate(lines, 1):
        m = SETTINGS.search(line)
        if m and not quoted(offset + m.start()) and not line.lstrip().startswith(("//", "*")):
            name = m.group(1) or m.group(2)
            note = f"{name} is not a TransportConfig setting any more: TLS and the TCP options are arguments of connectTcp and bindTcp; see {GUIDE_SETTINGS} in the alpha09 migration guide"
            if not (out and out[-1].strip() == f"// {TODO}{note}"):
                indent = re.match(r"\s*", line).group(0)
                out.append(f"{indent}// {TODO}{note}")
        out.append(line)
        offset += len(line) + 1
    return "\n".join(out)
