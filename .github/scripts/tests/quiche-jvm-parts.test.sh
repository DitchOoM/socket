#!/usr/bin/env bash
# :quic-quiche's JVM legs may run in two jobs, `tests` and `gates`. Together they run what the one call ran: jvmTest, the sweep, and each task
# that jvmTest's `finalizedBy` in build.gradle.kts names, once. A finalizer added to the build and not to the gates is red. A workflow whose legs
# are one call names jvmTest and leaves nothing out.
set -u
here="$(cd "$(dirname "$0")" && pwd)"
out="$(python3 -I - "$here/../../.." <<'PY'
import re, sys
r = sys.argv[1]
b = open(r + "/build.gradle.kts").read()
fin = {f":quic-quiche:{x}" for m in re.findall(r'finalizedBy\(("coreAllocationTest"[^)]*)\)', b) for x in re.findall(r'"(\w+)"', m)}
bad = [] if len(fin) >= 5 else ["jvmTest's finalizers were not found in build.gradle.kts"]
for f, job, key in (("build-linux.yaml", "quiche-jvm", "leg"), ("build-apple.yaml", "jvm-tests", "backend")):
    j = re.search(r"\n  %s:\n(.*?)(?=\n  [a-z0-9-]+:\n)" % job, open(f"{r}/.github/workflows/{f}").read(), re.S)[1]
    m = re.search(r"matrix\.%s\.part == 'tests'\s*&& '([^']*)'\s*\|\| '([^']*)' \}\}" % key, j)
    if not m:
        call = re.search(r"gradle-retry\.sh :quic-quiche:jvmTest [^\n]*", j)
        if not call or " -x " in call[0] or "part:" in j: bad.append(f"{f}: neither one whole call nor a split one")
        continue
    w = m[1].split(); left = {w[i + 1] for i, x in enumerate(w) if x == "-x"}
    tests = [x for i, x in enumerate(w) if x != "-x" and (i == 0 or w[i - 1] != "-x")]; gates = m[2].split()
    if tests != [":quic-quiche:jvmTest", ":quic-quiche:handshakeSweepTest"]: bad.append(f"{f}: the tests job runs {tests}")
    if left != fin: bad.append(f"{f}: the tests job leaves out {sorted(left)}, the build finalizes with {sorted(fin)}")
    if not fin <= set(gates) or len(set(gates)) != len(gates): bad.append(f"{f}: the gates job lacks {sorted(fin - set(gates))} or runs a task twice")
    legs = re.findall(r'          - name: "([^"]+)"\n            part: "(\w+)"', j)
    t, g = [n for n, p in legs if p == "tests"], [n for n, p in legs if p == "gates"]
    if not t or g != [n + " / gates" for n in t] or len(re.findall(r'^            slug: "', j, re.M)) != len(legs): bad.append(f"{f}: legs without their other half: {legs}")
print("; ".join(bad) or "ok")
PY
)"
[ "$out" = ok ] && { echo "ok: the quic JVM legs run every task once"; echo "passed=1 failed=0"; } || { echo "FAIL: $out"; exit 1; }
