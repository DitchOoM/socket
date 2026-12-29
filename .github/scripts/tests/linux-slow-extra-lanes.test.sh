#!/usr/bin/env bash
# The four lanes added to slow-jvm-modules on 2026-12-23 (each a runner of its own, beside the others, left out of a quick run):
#   jdk17 udp                      :udp:jvmTest on a JDK 17 launcher, in a network namespace (.github/scripts/netns-run.sh)
#   jdk17 file and network-monitor :file:jvmTest :network-monitor:jvmTest :http-okhttp:jvmTest on a JDK 17 launcher
#   retained tcp / retained quic   :tcp:retainedMemoryTest and :quic-quiche:retainedMemoryTest
#   network walk                   :quic-quiche:networkWalkTest, the walk of a device's network readings past the depth a pull request runs
# Each must be able to fail: the Run step may not hide a red (no continue-on-error, no `|| true`), the launcher it asks for must be
# installed, the namespace wrap must be there where tests count datagrams, and no leg's tasks may run twice. The last part of this test
# plants one fault of each kind in a copy of the workflow and expects this check to go red on it.
set -u
here="$(cd "$(dirname "$0")" && pwd)"
wf="${LINUX_WORKFLOW:-$here/../../workflows/build-linux.yaml}"
pass=0 fail=0

verdict() { # <workflow file>: prints "ok" or what is wrong
python3 -I - "$1" <<'PY'
import re, sys
t = open(sys.argv[1]).read()
m = re.search(r"\n  slow-jvm-modules:\n(.*?)(?=\n  [a-z0-9-]+:\n)", t, re.S)
if not m:
    print("no job slow-jvm-modules"); sys.exit()
job = m[1]
code = "\n".join(l for l in job.split("\n") if not l.lstrip().startswith("#"))
bad = []
legs = {}
for blk in re.finditer(r'          - name: "([^"]+)"\n((?:            [a-z]+: "[^"]*"\n)+)', code):
    legs[blk[1]] = dict(re.findall(r'([a-z]+): "([^"]*)"', blk[2]))
want = {
    "jdk17 udp": ":udp:jvmTest", "jdk17 file and network-monitor": ":file:jvmTest :network-monitor:jvmTest :http-okhttp:jvmTest",
    "retained tcp": ":tcp:retainedMemoryTest", "retained quic": ":quic-quiche:retainedMemoryTest",
    "network walk": ":quic-quiche:networkWalkTest",
    "http3": ":http3:jvmTest", "http-tunnel": ":http-tunnel:jvmTest",
}
for name, tasks in want.items():
    if name not in legs:
        bad.append(f"no leg '{name}'"); continue
    if legs[name].get("tasks") != tasks:
        bad.append(f"leg '{name}' runs {legs[name].get('tasks')!r}, not {tasks!r}")
    for f in ("slug", "compile", "launcher", "args", "wrap", "netns"):
        if f not in legs[name]:
            bad.append(f"leg '{name}' has no {f}")
seen = [x for l in legs.values() for x in l.get("tasks", "").split()]
bad += [f"{x} runs in two legs" for x in set(seen) if seen.count(x) > 1]
for name in ("jdk17 udp", "jdk17 file and network-monitor"):
    l = legs.get(name, {})
    if l.get("launcher") != "17" or "-PjvmTestLauncher=17" not in l.get("args", "") or "JAVA_HOME_17_X64" not in l.get("args", ""):
        bad.append(f"leg '{name}': the JDK 17 launcher is not asked for, found and installed together")
u = legs.get("jdk17 udp", {})
if u.get("wrap") != ".github/scripts/netns-run.sh" or u.get("netns") != "true" or "--offline" not in u.get("args", ""):
    bad.append("leg 'jdk17 udp' does not run under netns-run.sh, offline")
for name, l in legs.items():
    if name != "jdk17 udp" and (l.get("wrap") or l.get("netns") != "false"):
        bad.append(f"leg '{name}' runs in a namespace: only the one that counts datagrams does")
for name in ("retained tcp", "retained quic"):
    a = legs.get(name, {}).get("args", "")
    if "jfrEvidence" in a or "--max-workers=1" not in a:
        bad.append(f"leg '{name}' must run alone and without JFR (it measures the heap)")
    if "-Pretained.report=build/jvm-logs/" not in a:
        bad.append(f"leg '{name}' keeps no report where a red run's upload finds it: its number would name nobody")
if "jfrEvidence" in legs.get("network walk", {}).get("args", "-PjfrEvidence"):
    bad.append("leg 'network walk' runs beside JFR (the walk is minutes of CPU, and JFR slows it)")
for name in ("http3", "http-tunnel"):
    if "-PquicEchoAllArches=true -PjfrEvidence" != legs.get(name, {}).get("args"):
        bad.append(f"leg '{name}' lost its flags")
run = re.search(r"      - name: Run \$\{\{ matrix\.leg\.tasks \}\}\n((?:        [^\n]*\n)*)", code + "\n")
if not run:
    bad.append("no Run step")
else:
    r = run[1]
    if "continue-on-error" in r or "|| true" in r or "|| :" in r:
        bad.append("the Run step hides a red")
    if not re.search(r"\$\{WRAP\} \.github/scripts/gradle-retry\.sh \$\{TASKS\}\n\s+\$\{ARGS\}", r) or "WRAP: ${{ matrix.leg.wrap }}" not in r or "ARGS: ${{ matrix.leg.args }}" not in r:
        bad.append("the Run step does not take the leg's wrap and args")
    if "SOCKET_REQUIRE_ALL_TESTS" not in r:
        bad.append("the Run step lets a skipped test pass")
if not re.search(r"allow-user-namespaces\n\s+if: \$\{\{ matrix\.leg\.netns == 'true' \}\}", code):
    bad.append("the runner is not told to allow user namespaces for a netns leg")
if "UDP_NETNS_EXPECTED: ${{ matrix.leg.netns == 'true' && '1' || '' }}" not in code:
    bad.append("a netns leg does not turn a refused namespace into a failure of the small-MTU tests")
if not re.search(r"linux-quiche-env\n\s+with:\n(?:\s+[a-z-]+: [^\n]*\n)*?\s+test-launcher-jdk: \$\{\{ matrix\.leg\.launcher \}\}", code):
    bad.append("the environment is not given the leg's launcher")
for name in ("jdk17 udp", "jdk17 file and network-monitor", "retained tcp", "retained quic", "network walk"):
    if f"inputs.mode == 'quick' && '{name}' || 'none'" not in code:
        bad.append(f"leg '{name}' is not left out of a quick run")
print("; ".join(bad) if bad else "ok")
PY
}

check() { if [ "$2" = 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1 ($3)"; fail=$((fail + 1)); fi; }
v="$(verdict "$wf")"
check "the four lanes are in slow-jvm-modules and each can fail" "$([ "$v" = ok ] && echo 0 || echo 1)" "$v"

# One planted fault each: the check above must go red on every one of them.
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
plant() { # <what> <python expression on t>
  python3 -I - "$wf" "$tmp/p.yaml" "$2" <<'PY'
import sys
t = open(sys.argv[1]).read()
u = eval(sys.argv[3])
assert u != t, "the planted fault changed nothing"
open(sys.argv[2], "w").write(u)
PY
  [ "$?" = 0 ] || { check "planted: $1" 1 "the plant did not apply"; return; }
  v="$(verdict "$tmp/p.yaml")"
  check "planted fault is caught: $1 -> ${v:0:100}" "$([ "$v" != ok ] && echo 0 || echo 1)" "still green"
}
plant "the Run step ends in || true" 't.replace("          --continue --no-configuration-cache ${{ inputs.gradle-args }}\n\n      - name: Stop HTTP/3 QPACK", "          --continue --no-configuration-cache ${{ inputs.gradle-args }} || true\n\n      - name: Stop HTTP/3 QPACK")'
plant "the Run step continues on error" 't.replace("        id: checks\n        timeout-minutes: 55\n        env:\n          SOCKET_REQUIRE_ALL_TESTS: \"1\"\n          TASKS: ${{ matrix.leg.tasks }}\n          ARGS", "        id: checks\n        continue-on-error: true\n        timeout-minutes: 55\n        env:\n          SOCKET_REQUIRE_ALL_TESTS: \"1\"\n          TASKS: ${{ matrix.leg.tasks }}\n          ARGS")'
plant "the udp leg loses its namespace wrap" 't.replace("wrap: \".github/scripts/netns-run.sh\"", "wrap: \"\"")'
plant "the udp leg may touch the network" 't.replace(" --offline\"", "\"")'
plant "the JDK 17 launcher is asked for and not installed" 't.replace("          test-launcher-jdk: ${{ matrix.leg.launcher }}\n", "")'
plant "a leg asks for 17 and names no launcher" 't.replace("            launcher: \"17\"\n            args: \"-PjfrEvidence -PjvmTestLauncher=17 -Porg.gradle.java.installations.fromEnv=JAVA_HOME_17_X64 --offline\"", "            launcher: \"\"\n            args: \"-PjfrEvidence -PjvmTestLauncher=17 -Porg.gradle.java.installations.fromEnv=JAVA_HOME_17_X64 --offline\"")'
plant "the TCP retained task is renamed away" 't.replace("tasks: \":tcp:retainedMemoryTest\"", "tasks: \":tcp:jvmTest\"")'
plant "a retained leg keeps no report" 't.replace(" -Pretained.report=build/jvm-logs/retained", "", 1)'
plant "the QUIC retained leg runs beside JFR" 't.replace("            slug: \"retained-quic\"\n            tasks: \":quic-quiche:retainedMemoryTest\"\n            compile: \":quic-quiche:compileTestKotlinJvm\"\n            interop: \"false\"\n            launcher: \"\"\n            args: \"--max-workers=1 -Pretained.report=build/jvm-logs/retained\"", "            slug: \"retained-quic\"\n            tasks: \":quic-quiche:retainedMemoryTest\"\n            compile: \":quic-quiche:compileTestKotlinJvm\"\n            interop: \"false\"\n            launcher: \"\"\n            args: \"-PjfrEvidence\"")'
plant "the network walk task is renamed away" 't.replace("tasks: \":quic-quiche:networkWalkTest\"", "tasks: \":quic-quiche:jvmTest\"")'
plant "the network walk leg runs beside JFR" 't.replace("            slug: \"network-walk\"\n            tasks: \":quic-quiche:networkWalkTest\"\n            compile: \":quic-quiche:compileTestKotlinJvm\"\n            interop: \"false\"\n            launcher: \"\"\n            args: \"--max-workers=1\"", "            slug: \"network-walk\"\n            tasks: \":quic-quiche:networkWalkTest\"\n            compile: \":quic-quiche:compileTestKotlinJvm\"\n            interop: \"false\"\n            launcher: \"\"\n            args: \"-PjfrEvidence\"")'
plant "the network walk leg is no longer left out of a quick run" 't.replace("\x27network walk\x27 || \x27none\x27", "\x27nothing\x27 || \x27none\x27")'
plant "a lane is no longer left out of a quick run" 't.replace("\x27retained tcp\x27 || \x27none\x27", "\x27nothing\x27 || \x27none\x27")'
plant "the runner is not asked for user namespaces" 't.replace("        if: ${{ matrix.leg.netns == \x27true\x27 }}", "        if: ${{ false }}")'

echo "passed=$pass failed=$fail"
[ "$fail" -eq 0 ]
