#!/usr/bin/env python3
"""A10a: the mechanical call-site rewrite of the failure-facts step.

The transport's exception classes (SocketClosedException and its leaves, SocketConnectionException, SocketTimeoutException,
SocketUnknownHostException, SocketIOException, SocketResourceException, the SSLSocketException leaves, LinkLost,
PlatformIOException) became `TransportException(failure)` over the sealed `TransportFailure` tree. This rewrites, in every
tracked Kotlin file that names one of them as the transport's own (an import of it, or the transport package itself):

  * constructions: `SocketClosedException.ConnectionReset(p, c)` -> `TransportException(TransportFailure.Closed.ConnectionReset(p), c)`;
  * `catch (e: Leaf)` -> `catch (e: TransportException)` with a first-line guard that rethrows what is not the leaf's family;
  * `x is Leaf` / `x !is Leaf` -> the same test on `x.failure`;
  * `assertIs<Leaf>(expr)` -> `assertIs<Family>(assertIs<TransportException>(expr).failure)`;
  * `assertFailsWith<Leaf>` -> `assertFailsWithFailure<Family>`;
  * `SocketException` and `PlatformIOException` -> `TransportException` (the same set of throwables);
  * `Unreachable(ConnectionFailureReason.Refused, dialed)` (and the unreachable / out-of-memory / Tls identity reasons) -> the leaf;
  * the imports, sorted.

What it cannot decide is printed as `TODO` with file:line and left in place for the hand commits that follow
(`when (e) { is Leaf -> }` branches, reasons that need a deadline or an offer list, tries with two rewritten catches).

  a10a-failure-facts.py [--dry] [FILE...]      (no files: every tracked .kt)
"""
import re
import subprocess
import sys

DRY = "--dry" in sys.argv
ARGS = [a for a in sys.argv[1:] if not a.startswith("--")]
TODO = []

# class -> (family test in failure-land, or None for "any TransportException")
FAMILY = {
    "SocketException": None,
    "PlatformIOException": None,
    "SocketClosedException": "TransportFailure.Closed",
    "SocketClosedException.General": "ClosedFault",
    "SocketClosedException.ConnectionReset": "TransportFailure.Closed.ConnectionReset",
    "SocketClosedException.BrokenPipe": "TransportFailure.Closed.BrokenPipe",
    "SocketClosedException.EndOfStream": "TransportFailure.Closed.EndOfStream",
    "SocketClosedException.EndUnconfirmed": "TransportFailure.Closed.EndUnconfirmed",
    "SocketConnectionException": "TransportFailure.Connect",
    "SocketConnectionException.Refused": "TransportFailure.Connect.Refused",
    "SocketConnectionException.NetworkUnreachable": "TransportFailure.Connect.NetworkUnreachable",
    "SocketConnectionException.HostUnreachable": "TransportFailure.Connect.HostUnreachable",
    "SocketConnectionException.Other": "TransportFailure.Connect",
    "SocketUnknownHostException": "TransportFailure.UnknownHost",
    "SocketTimeoutException": "TransportFailure.Timeout",
    "SocketIOException": "TransportFailure.Io",
    "SocketResourceException": "TransportFailure.Resource",
    "SSLSocketException": "TransportFailure.Tls",
    "SSLHandshakeFailedException": "TransportFailure.Tls",
    "SSLProtocolException": "TlsFault",
    "NoApplicationProtocolException": "TransportFailure.Tls.NoApplicationProtocol",
    "CertificateHashPinningException": "TransportFailure.Tls.CertificateHashPinning",
    "ServerCertificateRejectedException": "TransportFailure.Tls.ServerCertificateRejected",
    "ClientCertificateRejectedException": "TransportFailure.Tls.ClientCertificateRejected",
    "TlsIdentityException": "TransportFailure.Tls.IdentityUnusable",
}
# the top-level names that are classes of the old tree
TOP = sorted({k.split(".")[0] for k in FAMILY}, key=len, reverse=True)
LEAF_NAMES = sorted(FAMILY, key=len, reverse=True)
# names that resolve to ours only if imported from / in the transport package
CLS_RE = "|".join(re.escape(k) for k in LEAF_NAMES)


def find_close(s, i):
    """Index of the ')' matching the '(' at s[i], skipping strings and comments."""
    depth = 0
    n = len(s)
    j = i
    while j < n:
        c = s[j]
        if s.startswith('"""', j):
            j = s.index('"""', j + 3) + 3
            continue
        if c == '"':
            j += 1
            while s[j] != '"':
                if s[j] == "\\":
                    j += 1
                j += 1
            j += 1
            continue
        if c == "'":
            j += 1
            while s[j] != "'":
                if s[j] == "\\":
                    j += 1
                j += 1
            j += 1
            continue
        if s.startswith("//", j):
            j = s.index("\n", j)
            continue
        if s.startswith("/*", j):
            j = s.index("*/", j) + 2
            continue
        if c in "([{":
            depth += 1
        elif c in ")]}":
            depth -= 1
            if depth == 0:
                return j
        j += 1
    raise ValueError("unbalanced")


def split_args(inner):
    args = []
    depth = 0
    cur = []
    j = 0
    n = len(inner)
    while j < n:
        c = inner[j]
        if inner.startswith('"""', j):
            k = inner.index('"""', j + 3) + 3
            cur.append(inner[j:k])
            j = k
            continue
        if c == '"':
            k = j + 1
            while inner[k] != '"':
                if inner[k] == "\\":
                    k += 1
                k += 1
            cur.append(inner[j:k + 1])
            j = k + 1
            continue
        if c in "([{":
            depth += 1
        elif c in ")]}":
            depth -= 1
        if c == "," and depth == 0:
            args.append("".join(cur).strip())
            cur = []
        else:
            cur.append(c)
        j += 1
    tail = "".join(cur).strip()
    if tail:
        args.append(tail)
    return args


def bind(args, params):
    """Positional then named args -> dict param -> expr."""
    out = {}
    pos = 0
    for a in args:
        m = re.match(r"^(\w+)\s*=\s*(?!=)(.*)$", a, re.S)
        if m and m.group(1) in params:
            out[m.group(1)] = m.group(2).strip()
        else:
            if pos < len(params):
                out[params[pos]] = a
            pos += 1
    return out


def call(name, args):
    return f"{name}({', '.join(args)})" if args else name


def ctor_text(leaf, cause, indent):
    parts = [leaf] + ([cause] if cause else [])
    one = f"TransportException({', '.join(parts)})"
    if "\n" not in one and len(one) + len(indent) < 110:
        return one
    pad = indent + "    "
    body = "".join(f"\n{pad}{p}," for p in parts)
    return f"TransportException({body}\n{indent})"


def parse_reason(expr):
    """A literal ConnectionFailureReason expression -> (name, arg or None) or None."""
    m = re.match(r"^(?:com\.ditchoom\.transport\.)?ConnectionFailureReason\.(\w+)(?:\((.*)\))?$", expr.strip(), re.S)
    if not m:
        return None
    return m.group(1), m.group(2)


def build(cls, args, indent):
    """-> (leaf, cause) or None when it needs a hand."""
    g = cls
    if g == "SocketClosedException.General":
        b = bind(args, ["fault", "cause"])
        return b.get("fault", "ClosedFault.Closed"), b.get("cause")
    if g in ("SocketClosedException.ConnectionReset", "SocketClosedException.BrokenPipe"):
        b = bind(args, ["platform", "cause"])
        leaf = "TransportFailure.Closed." + g.split(".")[1]
        return (f"{leaf}({b['platform']})" if "platform" in b else f"{leaf}()"), b.get("cause")
    if g == "SocketClosedException.EndOfStream":
        b = bind(args, ["cause"])
        return "TransportFailure.Closed.EndOfStream", b.get("cause")
    if g == "SocketClosedException.EndUnconfirmed":
        return "TransportFailure.Closed.EndUnconfirmed", None
    if g in ("SocketConnectionException.Refused", "SocketConnectionException.NetworkUnreachable", "SocketConnectionException.HostUnreachable"):
        b = bind(args, ["dialed", "platform", "cause"])
        a = [b["dialed"]] + ([b["platform"]] if "platform" in b else [])
        return f"TransportFailure.Connect.{g.split('.')[1]}({', '.join(a)})", b.get("cause")
    if g == "SocketConnectionException.Other":
        b = bind(args, ["reason", "dialed", "platform", "cause"])
        r = parse_reason(b.get("reason", ""))
        if not r or "dialed" not in b:
            return None
        name, ra = r
        plat = [b["platform"]] if "platform" in b else []
        d = b["dialed"]
        if name == "OutOfMemory":
            return f"TransportFailure.Connect.OutOfMemory({', '.join([d] + plat)})", b.get("cause")
        if name == "AccessDenied":
            return f"TransportFailure.Connect.AccessDenied({', '.join([d, ra] + plat)})", b.get("cause")
        if name == "DescriptorsExhausted":
            return f"TransportFailure.Connect.DescriptorsExhausted({', '.join([d, ra] + plat)})", b.get("cause")
        if name == "Unknown":
            return f"TransportFailure.Connect.Unclassified({d}, PlatformDetail.Text({ra}))", b.get("cause")
        return None
    if g == "SocketUnknownHostException":
        b = bind(args, ["name", "answer", "cause"])
        ans = b.get("answer", "")
        if ans.strip() == "Unresolved.NoAddress":
            return f"TransportFailure.UnknownHost.NoAddress({b['name']})", b.get("cause")
        m = re.match(r"^Unresolved\.Failed\((.*)\)$", ans.strip(), re.S)
        if m:
            return f"TransportFailure.UnknownHost.ResolveFailed({b['name']}, {m.group(1)})", b.get("cause")
        return None
    if g == "SocketTimeoutException":
        b = bind(args, ["context", "localStall", "cause"])
        m = re.match(r"^TimeoutContext\.(Connect|Read|Write|StreamOpen|Platform)\((.*)\)$", b.get("context", "").strip(), re.S)
        if not m or "localStall" not in b:
            return None
        inner = split_args(m.group(2))
        return f"TransportFailure.Timeout.{m.group(1)}({', '.join(inner + [b['localStall']])})", b.get("cause")
    if g == "SocketIOException":
        b = bind(args, ["fault", "cause"])
        return b["fault"], b.get("cause")
    if g == "SocketResourceException":
        b = bind(args, ["reason", "platform", "cause"])
        r = parse_reason(b.get("reason", ""))
        if not r:
            return None
        name, ra = r
        plat = [b["platform"]] if "platform" in b else []
        if name == "OutOfMemory":
            return f"TransportFailure.Resource.OutOfMemory({', '.join(plat)})", b.get("cause")
        if name == "DescriptorsExhausted":
            return f"TransportFailure.Resource.DescriptorsExhausted({', '.join([ra] + plat)})", b.get("cause")
        return None
    if g == "SSLHandshakeFailedException":
        b = bind(args, ["fault", "cause", "reason"])
        fault = b.get("fault", "")
        if not fault.startswith("TlsFault.") and "cause" not in b and "reason" not in b:
            # the secondary constructor: SSLHandshakeFailedException(source: Exception)
            return f"TlsFault.HandshakeFailed(PlatformDetail.of({fault}.message))", fault
        m = re.match(r"^TlsFault\.Platform\((.*)\)$", fault.strip(), re.S)
        reason = b.get("reason")
        r = parse_reason(reason) if reason else ("TlsHandshake", None)
        if m and r:
            if r[0] == "TlsHandshake":
                return f"TlsFault.HandshakeFailed({m.group(1)})", b.get("cause")
            if r[0] == "TlsBadCertificate":
                return f"TlsFault.CertificateInvalid({m.group(1)})", b.get("cause")
        if not reason:
            return fault, b.get("cause")
        return None
    if g == "SSLProtocolException":
        b = bind(args, ["fault", "cause", "reason"])
        if "reason" in b:
            return None
        return b["fault"], b.get("cause")
    if g == "NoApplicationProtocolException":
        b = bind(args, ["offered", "cause"])
        return f"TransportFailure.Tls.NoApplicationProtocol({b['offered']})", b.get("cause")
    if g == "CertificateHashPinningException":
        b = bind(args, ["failure", "cause"])
        return f"TransportFailure.Tls.CertificateHashPinning({b['failure']})", b.get("cause")
    if g == "ServerCertificateRejectedException":
        b = bind(args, ["rejection"])
        return f"TransportFailure.Tls.ServerCertificateRejected({b['rejection']})", None
    if g == "ClientCertificateRejectedException":
        b = bind(args, ["rejection", "cause"])
        return f"TransportFailure.Tls.ClientCertificateRejected({b['rejection']})", b.get("cause")
    if g == "TlsIdentityException":
        b = bind(args, ["fault", "cause"])
        return f"TransportFailure.Tls.IdentityUnusable({b['fault']})", b.get("cause")
    return None


REASON_LEAF = {
    "Refused": "TransportFailure.Connect.Refused",
    "NetworkUnreachable": "TransportFailure.Connect.NetworkUnreachable",
    "HostUnreachable": "TransportFailure.Connect.HostUnreachable",
    "UnknownHost": "TransportFailure.UnknownHost",
    "Timeout": "TransportFailure.Timeout",
    "OutOfMemory": "TransportFailure.Connect.OutOfMemory",
    "TlsHandshake": "TlsFault.HandshakeFailed",
    "TlsProtocolMismatch": "TlsFault.Platform",
    "TlsNoApplicationProtocol": "TransportFailure.Tls.NoApplicationProtocol",
}


def reason_asserts(s):
    """assertEquals(ConnectionFailureReason.R, X) -> assertIs<Leaf>(X); `X == ConnectionFailureReason.R` -> `X is Leaf`."""
    out = []
    i = 0
    p = re.compile(r"\bassert(Equals|Same)(?:<[\w.]+>)?\(")
    while True:
        m = p.search(s, i)
        if not m:
            out.append(s[i:])
            break
        op = m.end() - 1
        close = find_close(s, op)
        args = split_args(s[op + 1:close])
        r = parse_reason(args[0]) if len(args) >= 2 else None
        if r and (r[0] in REASON_LEAF or r[0] == "TlsBadCertificate"):
            x = args[1]
            x = re.sub(r"\.reason$", "", x)
            rest = args[2:]
            if r[0] == "TlsBadCertificate":
                new = f"assertEquals(FailureFacts.Cause.Trust, {x}.cause{''.join(', ' + a for a in rest)})"
            else:
                new = f"assertIs<{REASON_LEAF[r[0]]}>({x}{''.join(', ' + a for a in rest)})"
            out.append(s[i:m.start()])
            out.append(new)
            i = close + 1
        else:
            out.append(s[i:m.end()])
            i = m.end()
    s = "".join(out)

    def cmp(m):
        x, op, name = m.group(1), m.group(2), m.group(3)
        neg = "!" if op == "!=" else ""
        if name in ("TlsBadCertificate", "TlsHandshake", "TlsProtocolMismatch", "TlsNoApplicationProtocol"):
            leaf = "TransportFailure.Tls"
        else:
            leaf = REASON_LEAF.get(name)
        if not leaf:
            return m.group(0)
        return f"{x} {neg}is {leaf}"
    s = re.sub(r"([\w.()]+?)\s*(==|!=|is)\s*ConnectionFailureReason\.(\w+)\b(?!\()", lambda m: cmp(m) if m.group(2) != "is" else (m.group(1) + " is " + (REASON_LEAF.get(m.group(3)) or ("TransportFailure.Tls" if m.group(3).startswith("Tls") else m.group(0)))), s)
    return s


def indent_of(s, pos):
    ls = s.rfind("\n", 0, pos) + 1
    m = re.match(r"[ \t]*", s[ls:])
    return m.group(0)


def lineno(s, pos):
    return s.count("\n", 0, pos) + 1


def eligible(src, path):
    """Which old top-level names this file means as the transport's own."""
    own_pkg = re.search(r"^package com\.ditchoom\.transport\s*$", src, re.M) is not None
    star = "import com.ditchoom.transport.*" in src
    out = set()
    for n in TOP:
        imported = re.search(rf"^import com\.ditchoom\.transport\.{n}\s*$", src, re.M) is not None
        jdk = re.search(rf"^import java\.net\.{n}\s*$", src, re.M) is not None
        if jdk:
            continue
        if imported or star or own_pkg:
            out.add(n)
    return out


def rewrite(path, src):
    names = eligible(src, path)
    if not names:
        # still the ConnectionFailureReason constructions
        if "ConnectionFailureReason" not in src:
            return src
    s = src
    # --- constructions ---------------------------------------------------------------------------------------------
    cls_alt = "|".join(re.escape(k) for k in LEAF_NAMES if k.split(".")[0] in names)
    if cls_alt:
        pat = re.compile(rf"(?<![\w.])(?:com\.ditchoom\.transport\.)?({cls_alt})\(")
        out = []
        i = 0
        while True:
            m = pat.search(s, i)
            if not m:
                out.append(s[i:])
                break
            cls = m.group(1)
            op = m.end() - 1
            # a class declaration or a catch/is test is not a construction
            before = s[max(0, m.start() - 12):m.start()]
            if re.search(r"(class|object|is|as|<)\s*$", before):
                out.append(s[i:m.end()])
                i = m.end()
                continue
            close = find_close(s, op)
            args = split_args(s[op + 1:close])
            ind = indent_of(s, m.start())
            built = build(cls, args, ind)
            if built is None:
                TODO.append(f"{path}:{lineno(s, m.start())}: construction {cls}(...) needs a hand")
                out.append(s[i:m.end()])
                i = m.end()
                continue
            leaf, cause = built
            out.append(s[i:m.start()])
            out.append(ctor_text(leaf, cause, ind))
            i = close + 1
        s = "".join(out)
    # LinkLost(kind) of the transport package
    if re.search(r"^import com\.ditchoom\.transport\.LinkLost\s*$", s, re.M) or re.search(r"^package com\.ditchoom\.transport\s*$", s, re.M):
        s = re.sub(r"(?<![\w.])LinkLost\((\w[\w.]*)\)", r"TransportException(TransportFailure.Closed.LinkLost(\1))", s)
        s = re.sub(r"\bis LinkLost\b", "is TransportException", s)
    # --- Unreachable(ConnectionFailureReason.X, dialed) ------------------------------------------------------------------
    pat = re.compile(r"(?<![\w.])Unreachable\(")
    out = []
    i = 0
    while True:
        m = pat.search(s, i)
        if not m:
            out.append(s[i:])
            break
        op = m.end() - 1
        close = find_close(s, op)
        args = split_args(s[op + 1:close])
        r = parse_reason(args[0]) if len(args) == 2 else None
        leaf = None
        if r:
            name, ra = r
            d = args[1]
            leaf = {
                "Refused": f"TransportFailure.Connect.Refused({d})",
                "NetworkUnreachable": f"TransportFailure.Connect.NetworkUnreachable({d})",
                "HostUnreachable": f"TransportFailure.Connect.HostUnreachable({d})",
                "OutOfMemory": f"TransportFailure.Connect.OutOfMemory({d})",
                "AccessDenied": f"TransportFailure.Connect.AccessDenied({d}, {ra})" if ra else None,
                "DescriptorsExhausted": f"TransportFailure.Connect.DescriptorsExhausted({d}, {ra})" if ra else None,
                "Unknown": f"TransportFailure.Connect.Unclassified({d}, PlatformDetail.Text({ra}))" if ra else None,
                "TlsHandshake": "TlsFault.HandshakeFailed(PlatformDetail.None)",
                "TlsBadCertificate": "TlsFault.CertificateInvalid(PlatformDetail.None)",
                "TlsProtocolMismatch": "TlsFault.Platform(PlatformDetail.None)",
            }.get(name)
        if leaf:
            out.append(s[i:op + 1])
            out.append(f"{leaf}, {args[1]}")
            i = close
        else:
            out.append(s[i:m.end()])
            i = m.end()
            if "ConnectionFailureReason" in s[op:close]:
                TODO.append(f"{path}:{lineno(s, m.start())}: Unreachable(...) reason needs a hand")
    s = "".join(out)
    s = reason_asserts(s)
    # NotBound(at, reason) / NotAccepted(reason) with an identity reason
    s = re.sub(r"ConnectionFailureReason\.TlsIdentityUnusable\(", "TransportFailure.Tls.IdentityUnusable(", s)
    # --- catches ---------------------------------------------------------------------------------------------------
    def catch_rewrite(m):
        var, cls = m.group(1), m.group(2)
        if cls.split(".")[0] not in names or cls not in FAMILY:
            return m.group(0)
        fam = FAMILY[cls]
        if fam is None:
            return f"catch ({var}: TransportException) {{"
        name = "thrown" if var == "_" else var
        ind = indent_of(s_holder[0], m.start())
        return f"catch ({name}: TransportException) {{\n{ind}    if ({name}.failure !is {fam}) throw {name}"
    s_holder = [s]
    s = re.sub(rf"catch \((\w+): ({CLS_RE})\) \{{", catch_rewrite, s)
    # --- is / !is ---------------------------------------------------------------------------------------------------
    def is_rewrite(m):
        subj, neg, cls = m.group(1), m.group(2) or "", m.group(3)
        if cls.split(".")[0] not in names or cls not in FAMILY:
            return m.group(0)
        fam = FAMILY[cls]
        if fam is None:
            return f"{subj} {neg}is TransportException"
        if neg:
            return f"({subj} !is TransportException || {subj}.failure !is {fam})"
        return f"({subj} is TransportException && {subj}.failure is {fam})"
    s = re.sub(rf"(?<![\w.])([a-z][\w.]*(?:\(\))?) (!)?is ({CLS_RE})\b(?!\.)", is_rewrite, s)
    # --- assertIs / assertFailsWith ---------------------------------------------------------------------------------
    def assert_rewrite(src_):
        out_ = []
        k = 0
        p = re.compile(rf"\bassertIs<({CLS_RE})>\(")
        while True:
            m = p.search(src_, k)
            if not m:
                out_.append(src_[k:])
                break
            cls = m.group(1)
            if cls.split(".")[0] not in names:
                out_.append(src_[k:m.end()])
                k = m.end()
                continue
            op = m.end() - 1
            close = find_close(src_, op)
            args = split_args(src_[op + 1:close])
            fam = FAMILY[cls]
            if fam is None:
                out_.append(src_[k:m.start()])
                out_.append(f"assertIs<TransportException>({', '.join(args)})")
            else:
                first = args[0]
                rest = args[1:]
                out_.append(src_[k:m.start()])
                out_.append(f"assertIs<{fam}>(assertIs<TransportException>({first}).failure{''.join(', ' + r for r in rest)})")
            k = close + 1
        return "".join(out_)
    s = assert_rewrite(s)
    def fails_rewrite(m):
        cls = m.group(1)
        if cls.split(".")[0] not in names:
            return m.group(0)
        fam = FAMILY[cls]
        return "assertFailsWith<TransportException>" if fam is None else f"assertFailsWithFailure<{fam}>"
    s = re.sub(rf"\bassertFailsWith<({CLS_RE})>", fails_rewrite, s)
    # --- remaining bare names ---------------------------------------------------------------------------------------
    s = re.sub(r"@Throws\(PlatformIOException::class\)", "@Throws(TransportException::class)", s)
    for n in ("SocketException", "PlatformIOException"):
        if n in names:
            s = re.sub(rf"(?<![\w.]){n}\b(?!\()", "TransportException", s)
            s = re.sub(rf"(?<![\w.]){n}\(", "TransportException(", s)
    # --- imports ----------------------------------------------------------------------------------------------------
    drop = set(TOP) | {"ConnectionFailureReason", "ConnectionFailure", "TimeoutContext", "Unresolved", "LinkLost"}
    body_wo_imports = re.sub(r"^import .*$", "", s, flags=re.M)
    lines = s.split("\n")
    kept = []
    for l in lines:
        m = re.match(r"^import com\.ditchoom\.transport\.(\w+)\s*$", l)
        if m and m.group(1) in drop:
            if m.group(1) in names or m.group(1) in ("ConnectionFailureReason", "ConnectionFailure", "TimeoutContext", "Unresolved", "LinkLost"):
                continue
        kept.append(l)
    s = "\n".join(kept)
    need = []
    own_pkg = re.search(r"^package com\.ditchoom\.transport\s*$", s, re.M) is not None
    if not own_pkg:
        for sym in ("TransportException", "TransportFailure", "ClosedFault", "IoFault", "TlsFault", "PlatformDetail", "assertFailsWithFailure"):
            if re.search(rf"(?<![\w.]){sym}\b", re.sub(r"^import .*$", "", s, flags=re.M)) and not re.search(rf"^import com\.ditchoom\.transport\.{sym}\s*$", s, re.M):
                if sym in ("TlsFault",) and re.search(r"^import com\.ditchoom\.transport\.\*", s, re.M):
                    continue
                need.append(sym)
    if need:
        m = re.search(r"^import .*$", s, re.M)
        add = "".join(f"import com.ditchoom.transport.{n}\n" for n in need)
        if m:
            s = s[: m.start()] + add + s[m.start():]
        else:
            pm = re.search(r"^package .*$", s, re.M)
            s = s[: pm.end()] + "\n\n" + add.rstrip("\n") + s[pm.end():]
    for n, line in enumerate(s.split("\n"), 1):
        t = line.strip()
        if t.startswith(("import ", "*", "/*", "//")):
            continue
        for m2 in re.finditer(rf"(?<![\w.]){'|'.join(TOP + ['ConnectionFailureReason', 'ConnectionFailure', 'TimeoutContext', 'Unresolved'])}\b", line):
            if m2.group(0) in names or m2.group(0) in ("ConnectionFailureReason", "ConnectionFailure", "TimeoutContext", "Unresolved"):
                TODO.append(f"{path}:{n}: leftover {m2.group(0)}: {t[:100]}")
                break
    return s


def main():
    files = ARGS or [p for p in subprocess.check_output(["git", "ls-files", "*.kt"], text=True).split("\n") if p]
    changed = []
    for f in files:
        if f.endswith(("TransportFailure.kt", "TransportStates.kt", "TrustDetails.kt", "SocketFaults.kt")) and "/transport/" in f and f.startswith("src/commonMain"):
            continue
        try:
            src = open(f, encoding="utf-8").read()
        except FileNotFoundError:
            continue
        if not re.search(r"SocketClosed|SocketConnection|SocketException|SocketIOException|SocketResource|SocketTimeout|SocketUnknown|SSLSocket|SSLHandshake|SSLProtocol|NoApplicationProtocolException|CertificateHashPinningException|CertificateRejectedException|TlsIdentityException|PlatformIOException|ConnectionFailure|LinkLost", src):
            continue
        new = rewrite(f, src)
        if new != src:
            changed.append(f)
            if not DRY:
                open(f, "w", encoding="utf-8").write(new)
    print(f"rewrote {len(changed)} files")
    if changed and not DRY:
        subprocess.call([sys.executable, "scripts/reorg/sort-imports.py"] + changed)
    for t in TODO:
        print("TODO", t)


main()
