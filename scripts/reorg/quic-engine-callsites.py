#!/usr/bin/env python3
"""Passes the QUIC engine at every call site: the calls that connect or bind a QUIC endpoint take the engine first.

  quic-engine-callsites.py             rewrite the checkout (Kotlin, docs, scripts); prints the files it changed

  QuicConnection.connect(host, port, alpn)   ->  QuicConnection.connect(Quiche, host, port, alpn)
  QuicListener.bind(port, alpn, tls)         ->  QuicListener.bind(Quiche, port, alpn, tls)
  withHttp3Connection(host) { }              ->  withHttp3Connection(Quiche, host) { }
  withHttp3Server(port, tls) { }             ->  withHttp3Server(Quiche, port, tls) { }

(rename list 2026-12-09, C1, rule 3: the engine is passed at the call site, nothing is found on the class path.) A Kotlin
file whose code changed gets `import com.ditchoom.quic.quiche.Quiche` unless it is in that package; a call in a comment or a
doc changes with the rest and adds no import. A caller that takes the engine itself (a protocol module over `:quic`)
declares an `engine: QuicEngine` parameter by hand and calls with it: the rewrite only touches a call whose first
argument is not already an engine. Run ktlintFormat after it: import order is its job. Idempotent.
"""
import os, re, subprocess, sys

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = subprocess.check_output(["git", "rev-parse", "--show-toplevel"], cwd=HERE, text=True).strip()
FROZEN = re.compile(r"^docs/(reorg|migration|rfc)/|^docs/perf-log|^scripts/reorg/|\.api$|^\.github/scripts/tests/migrate-consumer|/build/")
# withHttp3Connection and withHttp3Server are named only by this API, so a qualified call (`h3.client\n.withHttp3Connection(`) is one too
CALL = re.compile(r"(?:(?<![\w`\[.])(?P<recv>(?:QuicConnection|QuicListener)\s*\.\s*(?:connect|bind))|(?<![\w`\[])(?P<fn>withHttp3Connection|withHttp3Server))\(")
# the first argument is already an engine
ENGINE_FIRST = re.compile(r"\s*(Quiche|engine|quic[A-Za-z]*Engine)\b")
IMPORT = "import com.ditchoom.quic.quiche.Quiche"


def rewrite_calls(text):
    # A class that extends the loopback harness calls the harness's own withHttp3Connection / withHttp3Server, which pass the engine.
    harness_subclass = re.search(r":\s*Http3LoopbackHarness\(\)", text) is not None
    changed_code = False
    out, pos = [], 0
    for m in CALL.finditer(text):
        line_start = text.rfind("\n", 0, m.start()) + 1
        line = text[line_start:text.find("\n", m.start())]
        if re.search(r"\bfun\b|^\s*import\b", line) or re.search(r"\bfun\b", text[max(0, m.start() - 40):m.start()]):
            continue
        if m.group("fn") and harness_subclass:
            continue
        if line[:m.start() - line_start].count('"') % 2 == 1:
            continue  # inside a string literal: a message, not a call
        rest = text[m.end():]
        if ENGINE_FIRST.match(rest):
            continue
        nl = re.match(r"[ \t]*\n([ \t]*)", rest)
        if nl:
            # arguments start on the next line: the engine is the first of them
            arg = f"\n{nl.group(1)}Quiche,"
            out.append(text[pos:m.end()] + arg)
        else:
            out.append(text[pos:m.end()] + "Quiche, ")
        pos = m.end()
        if not re.match(r"\s*(\*|//|/\*)", line):
            changed_code = True
    out.append(text[pos:])
    return "".join(out), changed_code


PEER_CERTS = re.compile(r"(?<![\w.`\"\[])peerCertificates\b(?!=)")


def rewrite_peer_certificates(text):
    """`peerCertificates` was a top-level property of the one engine; it is a member of the engine now."""
    out, code = [], False
    for line in text.split("\n"):
        if re.match(r"\s*import com\.ditchoom\.quic(\.quiche)?\.peerCertificates$", line):
            code = True
            continue
        if re.match(r"\s*(\*|//|/\*)", line) or '"' in line.split("peerCertificates")[0]:
            out.append(line)
            continue
        new = PEER_CERTS.sub("Quiche.peerCertificates", line)
        code |= new != line
        out.append(new)
    return "\n".join(out), code


def main():
    changed = []
    for path in subprocess.check_output(["git", "ls-files"], cwd=ROOT, text=True).split("\n"):
        full = os.path.join(ROOT, path)
        if not path or FROZEN.search(path) or not os.path.isfile(full) or os.path.islink(full):
            continue
        if not path.endswith((".kt", ".kts", ".md", ".sh", ".py", ".java", ".yaml", ".yml")):
            continue
        try:
            text = open(full, encoding="utf-8").read()
        except UnicodeDecodeError:
            continue
        if "QuicConnection" not in text and "QuicListener" not in text and "withHttp3" not in text and "peerCertificates" not in text:
            continue
        new, code = rewrite_calls(text)
        if "peerCertificates" in new:
            new, more = rewrite_peer_certificates(new)
            code |= more
        if new == text:
            continue
        if path.endswith(".kt") and code:
            pkg = re.search(r"^package\s+([\w.]+)", new, re.M)
            if not (pkg and pkg.group(1) == "com.ditchoom.quic.quiche") and IMPORT not in new:
                imports = list(re.finditer(r"^import .*$", new, re.M))
                if imports:
                    new = new[:imports[0].start()] + IMPORT + "\n" + new[imports[0].start():]
                elif pkg:
                    new = new[:pkg.end()] + "\n\n" + IMPORT + new[pkg.end():]
        open(full, "w", encoding="utf-8").write(new)
        changed.append(path)
    print("\n".join(changed))
    print(f"{len(changed)} files", file=sys.stderr)


if __name__ == "__main__":
    main()
