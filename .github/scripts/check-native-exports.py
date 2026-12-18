#!/usr/bin/env python3
"""Fail if a built native library lacks an entry point the Kotlin side binds by name.

The JVM binds every JNI `external fun` and every FFM downcall by symbol name, at the first call, so a library
that compiled and loaded but lacks one entry point passes every test that does not reach it and fails the one
that does with UnsatisfiedLinkError (Windows' quiche_jni.dll carried no qnet, and a test reached
JniNetShim.nSpecLayout; qnet has since moved into a library of its own, libditchoom_qnet, now :udp-natives'). This reads
the names from the Kotlin sources and the export table from the binary:

  jni-quiche   Java_<JniQuicheApi>_<name> for each `external fun` in JniQuicheApi.kt
  jni-qnet     JNI_OnLoad: qnet binds its natives with RegisterNatives, so no Java_* name is exported; the names it binds are
               compared with the Kotlin class by check-jni-signatures.py --registered, and checked again by the load
  ffm-quiche   each "quiche_*" name FfmDowncalls.kt binds
  ffm-qnet     each "qn_*" name FfmQnet.kt binds
  jni-tcpnat   JNI_OnLoad: libditchoom_tcpnat (:tcp-natives') binds its natives with RegisterNatives too
  ffm-tcpnat   each "tn_*" name FfmTcpNat.kt binds

Which sets a library carries is the caller's statement about that platform: Windows' DLL carries jni-quiche and
ffm-quiche (qnet is #ifndef _WIN32, so Windows runs the JDK stack); a Linux or macOS libquiche_jni carries
jni-quiche, its sibling libquiche carries ffm-quiche, and libditchoom_qnet (Android's too) carries jni-qnet and
ffm-qnet and nothing of quiche.

  check-native-exports.py --library <file> --carries <set>[,<set>...] [--tool <nm|objdump>] [--exports <listing>]

--exports reads a saved nm/objdump listing instead of running a tool (the script's own tests use it).
"""
import argparse
import importlib.util
import os
import re
import subprocess
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.normpath(os.path.join(HERE, "..", ".."))
QUIC = os.path.join(ROOT, "quic-quiche/src")
JNI_QUICHE = os.path.join(QUIC, "commonJvmMain/kotlin/com/ditchoom/quic/quiche/JniQuicheApi.kt")
FFM_QUICHE = os.path.join(QUIC, "jvm21Main/kotlin/com/ditchoom/quic/quiche/FfmDowncalls.kt")
FFM_QNET = os.path.join(ROOT, "udp-natives/src/jvm21Main/kotlin/com/ditchoom/udp/natives/FfmQnet.kt")
FFM_TCPNAT = os.path.join(ROOT, "tcp-natives/src/jvm21Main/kotlin/com/ditchoom/tcp/natives/FfmTcpNat.kt")


def signatures():
    spec = importlib.util.spec_from_file_location("check_jni_signatures", os.path.join(HERE, "check-jni-signatures.py"))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def jni_names(path):
    sig = signatures()
    package, cls, funs, problems = sig.parse_kotlin(path)
    if problems or not funs:
        sys.exit(f"{path}: {problems or 'no external fun found'}: the parser needs updating")
    prefix = "Java_" + sig.mangle(package + "." + cls) + "_"
    return [prefix + sig.mangle(name) for name in sorted(funs)]


def ffm_names(path, prefix):
    names = sorted(set(re.findall(r'"(' + prefix + r'[a-z0-9_]+)"', open(path, encoding="utf-8").read())))
    if not names:
        sys.exit(f"{path}: no \"{prefix}*\" name found: the parser needs updating")
    return names


SETS = {
    "jni-quiche": lambda: jni_names(JNI_QUICHE),
    "jni-qnet": lambda: ["JNI_OnLoad"],
    "ffm-quiche": lambda: ffm_names(FFM_QUICHE, "quiche_"),
    "ffm-qnet": lambda: ffm_names(FFM_QNET, "qn_"),
    "jni-tcpnat": lambda: ["JNI_OnLoad"],
    "ffm-tcpnat": lambda: ffm_names(FFM_TCPNAT, "tn_"),
}


def listing(library, tool):
    with open(library, "rb") as f:
        magic = f.read(4)
    if magic[:2] == b"MZ":
        cmd = [tool or "objdump", "-p", library]
    elif magic == b"\x7fELF":
        cmd = [tool or "nm", "-D", "--defined-only", library]
    else:  # Mach-O, thin or universal
        cmd = [tool or "nm", "-gU", library]
    return subprocess.run(cmd, check=True, capture_output=True, text=True).stdout


def exported(text):
    """Every word of the listing, with Mach-O's leading underscore also stripped: membership is all this needs."""
    words = set(re.findall(r"[A-Za-z_][A-Za-z0-9_]*", text))
    return words | {w[1:] for w in words if w.startswith("_")}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--library", required=True)
    ap.add_argument("--carries", required=True)
    ap.add_argument("--tool")
    ap.add_argument("--exports")
    args = ap.parse_args()

    carries = [s for s in args.carries.split(",") if s]
    unknown = [s for s in carries if s not in SETS]
    if unknown or not carries:
        sys.exit(f"unknown set(s) {unknown}; the sets are {sorted(SETS)}")
    text = open(args.exports, encoding="utf-8").read() if args.exports else listing(args.library, args.tool)
    have = exported(text)

    missing = {s: [n for n in SETS[s]() if n not in have] for s in carries}
    lost = sum(len(m) for m in missing.values())
    name = os.path.basename(args.library)
    if lost:
        print(f"::error title=native exports::{name} lacks {lost} entry point(s) the Kotlin side binds by name")
        for s, names in missing.items():
            for n in names:
                print(f"  {s}: {n}")
        return 1
    counts = ", ".join(f"{s} {len(SETS[s]())}" for s in carries)
    print(f"ok: {name} exports every entry point it carries ({counts})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
