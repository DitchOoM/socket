#!/usr/bin/env bash
# The quick run leaves lanes out; the full run must hold every one of them. Every line of .github/ci-quick-skips.txt is gated by the
# quick mode and by nothing else, no job runs ONLY in the full run by a positive test, and the full run's conditions are all true.
set -u
here="$(cd "$(dirname "$0")" && pwd)"
root="${QUICK_ROOT:-$here/../../..}"
out="$(python3 -I - "$root" <<'PY' 2>&1
import re, sys
root = sys.argv[1]
w = root + "/.github/workflows/"
bad = []
def block(text, job):
    m = re.search(r"\n  " + re.escape(job) + r":\n((?:    [^\n]*\n|\s*\n)*)", text)
    return m.group(1) if m else None
# 1. every listed lane is gated by the mode
n = 0
for line in open(root + "/.github/ci-quick-skips.txt"):
    line = line.rstrip("\n")
    if not line.strip() or line.startswith("#"):
        continue
    f, job, lane, _ = line.split("|", 3)
    n += 1
    t = open(w + f).read()
    b = block(t, job)
    if b is None:
        bad.append(f"{f}: no job {job}"); continue
    if lane == "* unless wide":
        if job == "kn-tests":
            if "inputs.mode == 'quick' && inputs.wide != 'true' && 'ABI (binary compatibility)' || 'none'" not in b:
                bad.append(f"{f}/{job}: the ABI leg is not excluded only by a quick run that is not wide")
            continue
        m = re.search(r"^    if: \$\{\{ (.*) \}\}$", b, re.M)
        if not m or not re.search(r"\(?(inputs|needs\.mode\.outputs)\.mode != 'quick' \|\| (inputs|needs\.mode\.outputs)\.wide == 'true'\)?", m.group(1)):
            bad.append(f"{f}/{job}: not gated by mode != 'quick' || wide == 'true'")
        continue
    if lane == "*":
        m = re.search(r"^    if: \$\{\{ (.*) \}\}$", b, re.M)
        if not m or not re.search(r"(inputs|needs\.mode\.outputs)\.mode != 'quick'", m.group(1)):
            bad.append(f"{f}/{job}: not gated by mode != 'quick'")
    elif job == "quic-interop":
        if "peers: ${{ needs.mode.outputs.mode == 'quick' && 'quic-go' || '' }}" not in b:
            bad.append(f"{f}/{job}: quick does not run quic-go only, or full does not run every peer")
    elif job == "build-windows":
        if "needs.mode.outputs.mode == 'quick' && '" not in b or lane not in "JFR ring JDK 21":
            bad.append(f"{f}/{job}: legs not chosen by mode")
        full = re.search(r"\|\| '(\[.*?\])'\) \}\}", b)
        quick = re.search(r"'quick' && '(\[.*?\])' \|\|", b)
        import json
        fl = json.loads(full.group(1)) if full else []
        ql = json.loads(quick.group(1)) if quick else []
        if len(fl) != 12 or len(ql) != 4 or any(x not in fl for x in ql):
            bad.append(f"{f}/{job}: full run must hold 3 legs of 4 jobs and quick 1 leg of them (full {len(fl)}, quick {len(ql)})")
        # A leg's step has 2400 s before the hang watchdog stops its worker (run 51832315917: the JDK 21 leg ran the whole of
        # :quic-quiche:jvmTest and its three gates in one job, 40 minutes on a slow runner). Every leg is four jobs: the rest, :tcp,
        # the :quic-quiche gates and :quic-quiche:jvmTest, and no leg runs the whole suite in one.
        groups = {}
        for e in fl:
            groups.setdefault((e["jfr"], e["launcher"]), []).append(e)
        for k, es in groups.items():
            if sorted(e["part"] for e in es) != ["gates", "quic", "rest", "tcp"]:
                bad.append(f"{f}/{job}: leg {k} is not one 'rest', 'tcp', 'gates' and 'quic' job each")
            else:
                rest = next(e for e in es if e["part"] == "rest")["tasks"].split()
                quic = next(e for e in es if e["part"] == "quic")["tasks"].split()
                gates = next(e for e in es if e["part"] == "gates")["tasks"].split()
                for gate in (":quic-quiche:coreAllocationTest", ":quic-quiche:jvmAllocationC1Test", ":quic-quiche:timingSensitiveTest"):
                    if gate not in gates or gate in rest or "-x" not in quic or quic[quic.index("-x") + 1:].count(gate) != 1:
                        bad.append(f"{f}/{job}: leg {k}: {gate} must run in the gates job alone and be excluded from the quic job")
    else:
        if not re.search(r"inputs\.mode == 'quick' && '" + re.escape(lane) + r"' \|\| 'none'", b):
            bad.append(f"{f}/{job}: leg '{lane}' is not excluded only by the quick mode")
# 2. no condition anywhere gates a job INTO the full run only
for f in ("build-linux.yaml", "build-apple.yaml", "review.yaml", "alpha.yaml", "quic-interop-gate.yaml", "quic-interop-native.yaml"):
    t = open(w + f).read()
    for m in re.finditer(r"mode\s*==\s*'full'|mode\s*!=\s*'full'", t):
        bad.append(f"{f}: a condition tests mode against 'full' (the full run is whatever the quick run is not)")
# 3. the callers that must stay full leave the mode at its default
t = open(w + "alpha.yaml").read()
if re.search(r"^\s+mode:", t, re.M):
    bad.append("alpha.yaml passes a mode: the alpha's own runs stay full")
for f in ("build-linux.yaml", "build-apple.yaml"):
    t = open(w + f).read()
    if not re.search(r'      wide:\n(?:        [^\n]*\n)*?        default: "true"', t):
        bad.append(f + ": wide input does not default to true")
    if not re.search(r'      mode:\n(?:        [^\n]*\n)*?        default: "full"', t):
        bad.append(f + ": mode input does not default to full")
print("\n".join(bad) if bad else f"ok {n}")
PY
)"
# The rules that decide: what can move the published shape runs those lanes, test and common code alone do not, and doubt runs them.
scope="$root/.github/scripts/quick-scope.py"
w() { printf '%s\n' "$@" | python3 -I "$scope" | sed -n 's/^wide=//p'; }
for f in tcp/api/linux/tcp.klib.api api/macos/x.api build.gradle.kts gradle/libs.versions.toml build-logic/conventions/src/main/kotlin/A.kt \
  .github/workflows/build-apple.yaml .ci/consumer-smoke/build.gradle.kts udp-natives/src/jni/a.c quic-quiche/cargo/Cargo.lock \
  src/appleNativeImpl/kotlin/A.kt tcp/src/appleMain/kotlin/A.kt quic-quiche/src/quicheNativeMain/kotlin/A.kt udp/src/nativeInterop/a.def; do
  [ "$(w README.kt "$f")" = true ] || out="$f does not run the lanes of the published shape"
done
for f in http2/src/commonMain/kotlin/A.kt tcp/src/commonTest/kotlin/A.kt tcp/src/appleTest/kotlin/A.kt tcp/src/commonJvmMain/kotlin/A.kt docs/a.txt .github/scripts/tests/x.test.sh; do
  [ "$(w "$f")" = false ] || out="$f runs the lanes of the published shape for nothing"
done
[ "$(w "")" = true ] && [ "$(python3 -I "$scope" --unknown x | head -1)" = wide=true ] || out="an unknown change must run every lane"
[ "$(seq 300 | sed 's/^/a/' | python3 -I "$scope" | head -1)" = wide=true ] || out="a list GitHub may have cut must run every lane"
case "$out" in ok*) echo "ok: every quick-run skip is held by the full run ($out)"; echo "passed=1 failed=0" ;; *) echo "FAIL: $out"; echo "passed=0 failed=1"; exit 1 ;; esac
