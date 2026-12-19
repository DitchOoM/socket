#!/usr/bin/env python3
"""Layering step L2 (Option B, step 2): the TCP machinery, the TCP config and the trace model leave the root module.

  l2-layers.py apply      run move-packages.py step L2.1 over l2-packages.tsv, then git mv every file whose new package
                          belongs to another module into that module's source tree (same source set, package directory)

Targets (package -> module): com.ditchoom.tcp -> tcp, com.ditchoom.trace[.net|.osnet] -> trace,
com.ditchoom.transport.network -> transport-network. The shared TLS vocabulary (Tls, ApplicationProtocol, CertificateCheck,
TlsIdentity, ClientAuth, ClientTrust, PeerCertificates, MinimumTlsVersion) stays in root, as package com.ditchoom.transport.tls.
SocketReads and SocketSends stay in the root: QUIC's streams use their ScopedReads / ScopedSends factories. Run it from a clean checkout of the base; what the new modules cannot compile is hand work (the hub cuts, scripts/reorg/l2-typed-params.py, l2-wrap-chains.py, l2-fix-mismatch.py).
"""
import os, re, subprocess, sys

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = subprocess.check_output(["git", "rev-parse", "--show-toplevel"], cwd=HERE, text=True).strip()
TSV = os.path.join(HERE, "l2-packages.tsv")
TARGETS = [("com.ditchoom.tcp", "tcp"), ("com.ditchoom.trace", "trace"), ("com.ditchoom.transport.network", "transport-network")]
AGREED_START = "/** The answer to this config's offer when the server picked none. */"
SRC = "src/commonMain/kotlin/com/ditchoom/transport/"


def sh(*a, **k):
    return subprocess.check_call(list(a), cwd=ROOT, **k)


def split_agreed():
    """TlsConfig.noneAgreed / agreedOn name the TCP config: they leave Tls.kt for a file of their own, which moves with it."""
    path = os.path.join(ROOT, SRC + "Tls.kt")
    text = open(path).read()
    at = text.index(AGREED_START)
    open(path, "w").write(text[:at].rstrip("\n") + "\n")
    open(os.path.join(ROOT, SRC + "TlsAgreed.kt"), "w").write("package com.ditchoom.transport\n\n" + text[at:])
    sh("git", "add", SRC + "TlsAgreed.kt")


def relocate():
    n = 0
    files = subprocess.check_output(["git", "ls-files", "src/"], cwd=ROOT, text=True).split("\n")
    for p in files:
        m = re.match(r"^src/([^/]+)/kotlin/(.*)/([^/]+\.kt)$", p)
        if not m or not os.path.exists(os.path.join(ROOT, p)):
            continue
        sset, _, base = m.groups()
        pkg = re.search(r"^package\s+([\w.]+)", open(os.path.join(ROOT, p)).read(), re.M).group(1)
        for prefix, module in TARGETS:
            if pkg == prefix or pkg.startswith(prefix + "."):
                dest = f"{module}/src/{sset}/kotlin/{pkg.replace('.', '/')}/{base}"
                os.makedirs(os.path.dirname(os.path.join(ROOT, dest)), exist_ok=True)
                sh("git", "mv", p, dest)
                n += 1
    print(f"{n} files moved to their modules")


if sys.argv[1:2] == ["apply"]:
    split_agreed()
    for step in ("L2.1",):
        sh(sys.executable, os.path.join(HERE, "move-packages.py"), step, env=dict(os.environ, PACKAGES_TSV=TSV))
        relocate()
elif sys.argv[1:2] == ["relocate"]:
    relocate()
else:
    sys.exit(__doc__)
