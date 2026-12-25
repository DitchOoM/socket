#!/usr/bin/env python3
"""L2: a TransportConfig chain that still carries TCP's settings (withTls, withServerTls, withIo(<tcp>), ...) becomes
a TcpConfig: `TransportConfig.Default.leaked().withTls(x)` -> `TcpConfig.client(TransportConfig.Default.leaked(), tls = x)`.
Run after l2-typed-params.py, which handles the chains written inside a connect/bind call."""
import os, re, sys
sys.path.insert(0, os.path.dirname(__file__))
import importlib.util
spec = importlib.util.spec_from_file_location("tp", os.path.join(os.path.dirname(__file__), "l2-typed-params.py"))
tp = importlib.util.module_from_spec(spec); spec.loader.exec_module(tp)

ROOT = re.compile(r"(?<![\w.])(TransportConfig\.Default|config\(\)|clock\.config\(\)|base|plain)(?=\s*\.)")

def chain_end(text, i):
    """End index of the `.name(args)` chain that starts at i (whitespace and newlines allowed between elements)."""
    end = i
    while True:
        m = re.compile(r"\s*\.\s*(\w+)\s*\(").match(text, end)
        if not m:
            return end
        close = tp.match_paren(text, m.end() - 1)
        if close < 0:
            return end
        end = close + 1

def process(text):
    out, pos = [], 0
    for m in ROOT.finditer(text):
        if m.start() < pos:
            continue
        end = chain_end(text, m.end())
        chain = text[m.end():end]
        names = [e[2] for e in tp.chain_elements(chain)]
        if not any(n in ("withTls", "withServerTls", "withNoDelay", "withKeepAlive", "withReuseAddress", "withReceiveBuffer", "withSendBuffer", "withIo") for n in names):
            continue
        server = "withServerTls" in names
        rewritten, named = tp.rewrite_config(chain, server)
        named = [n for n in named if not n.startswith("reach")]
        if not named and rewritten != chain:
            # only no-delay was on it: nothing to move, the chain just loses it
            out.append(text[pos:m.end()])
            out.append(rewritten)
            pos = end
            continue
        if not named:
            continue
        # a withNetwork stays for the hand edit
        out.append(text[pos:m.start()])
        kind = "server" if server else "client"
        out.append(f"TcpConfig.{kind}({m.group(1)}{rewritten}, {', '.join(named)})")
        pos = end
    out.append(text[pos:])
    return "".join(out)

def main(paths):
    for root in paths:
        files = [root] if os.path.isfile(root) else [os.path.join(r, f) for r, _, fs in os.walk(root) for f in fs if f.endswith(".kt")]
        for path in files:
            if "/build/" in path:
                continue
            text = open(path, encoding="utf-8").read()
            new = process(text)
            if new != text:
                new = tp.ensure_imports(new, path)
                open(path, "w", encoding="utf-8").write(new)
                print("rewrote", path)

main(sys.argv[1:])
