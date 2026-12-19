#!/usr/bin/env python3
"""L2: fixes the `Argument type mismatch` errors of a compile log between TransportConfig and TcpConfig at the argument the
compiler names: a TransportConfig where a TcpConfig is wanted is wrapped in TcpConfig.client(...); a TcpConfig where a
TransportConfig is wanted gets `.transport`.   usage: l2-fix-mismatch.py <compile log>"""
import re, sys, importlib.util, os
spec = importlib.util.spec_from_file_location("tp", os.path.join(os.path.dirname(__file__), "l2-typed-params.py"))
tp = importlib.util.module_from_spec(spec); spec.loader.exec_module(tp)

ERR = re.compile(r"^e: (?:file://)?(\S+\.kt):(\d+):(\d+) Argument type mismatch: actual type is '(TransportConfig|TcpConfig)', but '(TcpConfig|TransportConfig)' was expected\.")
edits = {}
for line in open(sys.argv[1]):
    m = ERR.match(line)
    if m and m.group(4) != m.group(5):
        edits.setdefault(m.group(1), set()).add((int(m.group(2)), int(m.group(3)), m.group(4)))

def arg_end(text, i):
    depth = 0
    while i < len(text):
        c = text[i]
        if c in "([{": depth += 1
        elif c in ")]}":
            if depth == 0: return i
            depth -= 1
        elif c == "," and depth == 0: return i
        elif c == '"':
            i += 1
            while text[i] != '"': i += 2 if text[i] == "\\" else 1
        i += 1
    return i

for path, items in edits.items():
    text = open(path, encoding="utf-8").read()
    starts = [0]
    for m in re.finditer("\n", text): starts.append(m.end())
    for line, col, actual in sorted(items, reverse=True):
        i = starts[line - 1] + col - 1
        j = arg_end(text, i)
        arg = text[i:j].rstrip()
        trail = text[i + len(arg):j]
        if actual == "TransportConfig":
            text = text[:i] + "TcpConfig.client(" + arg + ")" + trail + text[j:]
        else:
            text = text[:i] + arg + ".transport" + trail + text[j:]
    text = tp.ensure_imports(text, path)
    open(path, "w", encoding="utf-8").write(text)
    print("fixed", path, len(items))
