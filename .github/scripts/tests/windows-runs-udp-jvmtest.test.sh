#!/usr/bin/env bash
# The Windows JVM job runs :udp:jvmTest (Windows always uses the JDK's UDP, and no lane ran its tests there), and compiles it beside
# the other modules' tests while the DLL is built.
set -u
here="$(cd "$(dirname "$0")" && pwd)"
wf="${REVIEW_WORKFLOW:-$here/../../workflows/review.yaml}"
pass=0 fail=0
check() { if [ "$2" = 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; fail=$((fail + 1)); fi; }
job="$(python3 -I - "$wf" <<'PY'
import re, sys
m = re.search(r"\n  build-windows:\n(.*?)(?=\n  [a-z0-9-]+:\n)", open(sys.argv[1]).read(), re.S)
print("\n".join(l for l in (m.group(1) if m else "").split("\n") if not l.lstrip().startswith("#")))
PY
)"
grep -qF 'run: ./gradlew ${{ matrix.tasks }} --continue' <<<"$job"; check "the Windows test step runs its leg's tasks" $?
# Every leg is two jobs in the full run, the plain leg in the quick one too: together they run what the one call ran, :quic-quiche's finalizers named or left out by name.
said="$(python3 -I - "$wf" <<'PY'
import json, re, sys
t = open(sys.argv[1]).read()
m = re.search(r"include: \$\{\{ fromJSON\(needs\.mode\.outputs\.mode == 'quick' && '(\[.*?\])' \|\| '(\[.*?\])'\) \}\}", t)
gates = {":quic-quiche:" + g for g in ("coreAllocationTest", "jvmAllocationC1Test", "timingSensitiveTest")}
want = {":jvmTest", ":tcp:jvmTest", ":udp:jvmTest", ":quic-quiche:jvmTest"} | gates
bad = []
for name, legs in (("quick", json.loads(m[1])), ("full", json.loads(m[2]))):
    # Every leg (the plain one, the JFR ring, the JDK 21 one) is two jobs; together they run what one call ran, :quic-quiche's
    # finalizers named in one job and left out by name in the other.
    groups = {}
    for l in legs: groups.setdefault((l["jfr"], l["launcher"]), []).append(l)
    for key, group in groups.items():
        ran = []
        for l in group:
            w = l["tasks"].split()
            x = {w[i + 1] for i, a in enumerate(w) if a == "-x"}
            ran += [a for i, a in enumerate(w) if a != "-x" and (i == 0 or w[i - 1] != "-x")]
            if ":quic-quiche:jvmTest" in w and not gates <= x: bad.append(f"{name} {key}: the quic job would run the gates again")
        if sorted(ran) != sorted(want): bad.append(f"{name} {key}: " + " ".join(sorted(set(ran) ^ want)))
print("; ".join(bad) or "ok")
PY
)"; [ "$said" = ok ]; check "the plain leg's two jobs run every task once, :udp:jvmTest among them ($said)" $?
grep -E '^\s+run: \./gradlew :compileTestKotlinJvm .*:udp:compileTestKotlinJvm ' <<<"$job" >/dev/null; check "the compile step builds :udp's tests while the DLL is built" $?
grep -q "continue-on-error: true" <<<"$job"; check "the job stays continue-on-error" $?
echo "passed=$pass failed=$fail"
[ "$fail" -eq 0 ]
