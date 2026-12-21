#!/usr/bin/env python3
"""Emits http1/src/commonTest/.../LlhttpVectors.kt: the request and response cases of llhttp's own test corpus.

Usage: python3 -I scripts/conformance/llhttp_vectors.py <llhttp checkout> <out file> [<cases.json for llhttp_crosscheck.js>]
The checkout is github.com/nodejs/llhttp (the commit is recorded in the output header). Each case of test/request/*.md and
test/response/*.md is its input (the escapes the llhttp test runner applies, applied here: \\r \\n \\t \\f \\xNN \\NNN, a
backslash-newline joins lines) and what llhttp's own log says it did (messages with start line, fields and body, then
complete / incomplete / error code). Re-run to re-pin.
"""
import glob
import json
import os
import re
import subprocess
import sys

root, out = sys.argv[1], sys.argv[2]
json_out = sys.argv[3] if len(sys.argv) > 3 else None  # optional: the same cases as JSON, for llhttp_crosscheck.js
commit = subprocess.run(["git", "-C", root, "rev-parse", "HEAD"], capture_output=True, text=True).stdout.strip()
FS, RS = "\x1f", "\x1e"


def unescape(text):
    text = re.sub(r"\n\Z", "", text)
    text = re.sub(r"\\(\r\n|\r|\n)", "", text)
    text = re.sub(r"\r\n|\r|\n", "\r\n", text)
    text = text.replace("\\r", "\r").replace("\\n", "\n").replace("\\t", "\t").replace("\\f", "\f")
    text = re.sub(r"\\x([0-9a-fA-F]+)", lambda m: chr(int(m.group(1), 16)), text)
    text = re.sub(r"\\([0-7]{1,3})", lambda m: chr(int(m.group(1), 8)), text)
    text = text.replace('\\"', '"')  # the markdown source writes a quote as \\" inside a code block; llhttp's own log shows it as a bare quote
    assert "${" not in text
    # llhttp's runner hands the string to its binary as UTF-8: the bytes sent are those, each shown here as one char
    return text.encode("utf-8").decode("latin-1")


def span(line):
    m = re.match(r'off=\d+ len=\d+ span\[(\w+)\]=(?:(lf|cr)|"(.*)")$', line)
    if not m:
        return None
    if m.group(2):
        return m.group(1), "\n" if m.group(2) == "lf" else "\r"
    return m.group(1), re.sub(r'\\(["\\tf])', lambda e: {"t": "\t", "f": "\f"}.get(e.group(1), e.group(1)), m.group(3))


def expectation(log):
    msgs, cur, field, error = [], None, None, None
    complete = False
    for line in log.split("\n"):
        if line.endswith("message begin"):
            cur = {"start": {}, "headers": [], "body": "", "head": False}
            msgs.append(cur)
            complete = False
            continue
        s = span(line)
        if s and cur is not None:
            k, v = s
            if k in ("method", "url", "version", "status", "protocol"):
                cur["start"][k] = cur["start"].get(k, "") + v
            elif k == "header_field":
                field = (field or "") + v
            elif k == "header_value":
                cur["headers"].append((field or "", v))
                field = None
            elif k == "body":
                cur["body"] += v
            continue
        if "headers complete" in line and cur is not None:
            cur["head"] = True
            m2 = re.search(r"status=(\d+)", line)
            if m2:
                cur["start"]["code"] = m2.group(1)
        if line.endswith("message complete"):
            cur["done"] = True
            complete = True
        m = re.search(r"error code=(\d+)", line)
        if m and int(m.group(1)) not in (21, 22, 23):  # 21-23: llhttp paused for an Upgrade / CONNECT it hands over: not a refusal
            error = int(m.group(1))
    return msgs, error


def lit(text):
    o = []
    for c in text:
        if c in '"\\$':
            o.append("\\" + c)
        elif 0x20 <= ord(c) < 0x7F:
            o.append(c)
        elif ord(c) <= 0xFFFF:
            o.append("\\u%04x" % ord(c))
        else:
            raise SystemExit("wide char")
    return "".join(o)


def hexs(text):
    return text.encode("utf-8").hex()


cases = []
for kind in ("request", "response"):
    for path in sorted(glob.glob(f"{root}/test/{kind}/*.md")):
        name = f"{kind}/{os.path.basename(path)[:-3]}"
        src = open(path).read()
        n = 0
        for m in re.finditer(r'<!-- meta=(\{.*?\})\s*-->\s*```http\n(.*?)```\n(?:(?!```).)*?```log\n(.*?)```', src, re.S):
            n += 1
            meta = json.loads(m.group(1))
            title = ""
            before = src[: m.start()].rstrip().split("\n")
            for l in reversed(before):
                if l.startswith("#"):
                    title = l.lstrip("# ").strip()
                    break
            msgs, error = expectation(m.group(3))
            parts = []
            for g in msgs:
                if not g["head"]:
                    continue  # llhttp saw a start of a message; no head ever completed, so no machine of ours reports one
                st = g["start"]
                if kind == "request":
                    parts.append(FS.join(["M", st.get("method", ""), st.get("url", ""), st.get("version", "")]))
                else:
                    parts.append(FS.join(["R", st.get("version", ""), st.get("code", ""), st.get("status", "")]))
                for f, v in g["headers"]:
                    assert FS not in f + v and RS not in f + v
                    parts.append(FS.join(["H", hexs(f), hexs(v)]))
                parts.append(FS.join(["B", hexs(g["body"])]))
                parts.append("C" if g.get("done") else "I")
            if error is not None:
                parts.append("E")
            kind_ = meta["type"] + "".join("-" + k.lower() for k in ("pause", "skipBody") if k in meta)
            cases.append((name, n, title, kind_, unescape(m.group(2)), RS.join(parts)))

with open(out, "w") as w:
    w.write("// GENERATED by scripts/conformance/llhttp_vectors.py from github.com/nodejs/llhttp at %s. Do not edit; re-run.\n" % commit)
    w.write("// Third-party notice: THIRD_PARTY_NOTICES/llhttp.md\n")
    w.write("package com.ditchoom.http.h1\n\nimport com.ditchoom.sansio.testkit.conformance.CaseId\n\n")
    w.write("/**\n * One llhttp case: [file] and [number] name it (its n-th case of that markdown file), [kind] is the llhttp test type (`request`,\n")
    w.write(" * `response`, or a lenient / finish variant), [input] the bytes it sends and [expected] what llhttp's log says it did.\n */\n")
    w.write("internal class LlhttpVector(\n    val file: String,\n    val number: Int,\n    val title: String,\n    val kind: String,\n    val input: String,\n    val expected: String,\n) {\n")
    w.write("    val id: CaseId.Llhttp get() = CaseId.Llhttp(file, number)\n}\n\n")
    w.write("internal val llhttpVectors: List<LlhttpVector> =\n    listOf(\n")
    for name, n, title, kind, inp, exp in cases:
        w.write('        LlhttpVector("%s", %d, "%s", "%s", "%s", "%s"),\n' % (name, n, lit(title), kind, lit(inp), lit(exp).replace("\\u001f", "\\u001f")))
    w.write("    )\n")
if json_out:
    with open(json_out, "w") as j:
        json.dump([{"file": c[0], "number": c[1], "kind": c[3], "input": c[4].encode("latin-1").hex(), "expected": c[5]} for c in cases], j)
print(len(cases), "cases", sum(1 for c in cases if c[3] in ("request", "response")), "plain")
