#!/usr/bin/env bash
# The iOS simulator tests are five shards (the HTTP modules two, the quiche module three, as slices) and the macosArm64 binaries two parts; nothing may fall between them. The shard with an unqualified
# task leaves out exactly what the other two name, in its test tasks and in the binaries it links first; the macOS part without names runs what
# the other does not.
set -u
here="$(cd "$(dirname "$0")" && pwd)"
out="$(python3 -I - "$here/../../workflows/build-apple.yaml" <<'PY'
import re, sys
t = open(sys.argv[1]).read(); bad = []
kn = re.search(r"\n  kn-tests:\n(.*?)(?=\n  [a-z0-9-]+:\n)", t, re.S)[1]
sh = {m[0]: m[1] for m in re.findall(r'          - name: "(iOS simulator[^"]*)"\n((?:            [^\n]*\n)+)', kn)}
qs = ["iOS simulator (quiche)", "iOS simulator (quiche 2)", "iOS simulator (quiche 3)"]
if set(sh) != {"iOS simulator", "iOS simulator (http)", "iOS simulator (http 2)", *qs}: bad.append(f"shards: {sorted(sh)}")
else:
    f = lambda n, k: re.search(r'%s: "([^"]*)"' % k, sh[n])[1].split()
    # The quiche module runs in three slices (quic-quiche/test-slices.txt): the same tasks, each slice once; only the first hands the binary on and saves.
    got = [re.search(r"-PnativeTestSlice=(\d)", sh[n])[1] if re.search(r"-PnativeTestSlice=(\d)", sh[n]) else "" for n in qs]
    if got != ["1", "2", "3"]: bad.append(f"quiche slices {got}")
    for key in ("tasks", "linkFirst", "storeLane", "libs"):
        if len({f(n, key)[0] if f(n, key) else "" for n in qs}) != 1 or len({tuple(f(n, key)) for n in qs}) != 1: bad.append(f"quiche slices differ in {key}")
    if [bool(re.search(r'noStoreSave: "1"', sh[n])) for n in qs] != [False, True, True]: bad.append("only the first quiche slice saves the store")
    if [bool(re.search(r"binaryArtifact:", sh[n])) for n in qs] != [True, False, False]: bad.append("only the first quiche slice hands the binary on")
    for key, task in (("tasks", "iosSimulatorArm64Test"), ("linkFirst", "linkDebugTestIosSimulatorArm64")):
        w = f("iOS simulator", key); left = [w[i + 1] for i, x in enumerate(w) if x == "-x"]
        named = f("iOS simulator (quiche)", key) + f("iOS simulator (http)", key) + f("iOS simulator (http 2)", key)  # the other two quiche slices repeat the first's
        if w[0] != task or sorted(left) != sorted(named) or len(set(named)) != len(named): bad.append(f"{key}: left out and named differ: {sorted(set(left) ^ set(named))}")
        if any(not x.endswith(":" + task) for x in named): bad.append(f"{key}: a task of another kind")
    for n in ("iOS simulator (http)", "iOS simulator (http 2)"):  # a shard links the binaries of the modules it runs
        if [x.split(":iosSimulatorArm64Test")[0] for x in f(n, "tasks")] != [x.split(":linkDebugTestIosSimulatorArm64")[0] for x in f(n, "linkFirst")]: bad.append(f"{n}: links other modules than it runs")
# The macOS binaries are linked in two parts (the job `link`): the part `quic` names its tasks, the part `rest` is unqualified minus those names.
lk = re.search(r"\n  link:\n(.*?)(?=\n  [a-z0-9-]+:\n)", t, re.S)[1]
parts = {m[0]: m[1] for m in re.findall(r'          - name: "([a-z]+)"\n((?:            [^\n]*\n)+)', lk.split("matrix:")[1].split("steps:")[0])}
if set(parts) != {"quic", "rest"}: bad.append(f"link parts: {sorted(parts)}")
else:
    g = lambda n, k: re.search(r'%s: "([^"]*)"' % k, parts[n])[1].split()
    named, w = g("quic", "tasks"), g("rest", "tasks")
    left = [w[i + 1] for i, x in enumerate(w) if x == "-x"]
    if w[0] != "linkDebugTestMacosArm64" or sorted(left) != sorted(named) or len(set(named)) != len(named): bad.append(f"link parts: left out {left} against named {named}")
    if any(not x.endswith(":linkDebugTestMacosArm64") for x in named): bad.append("link parts: a task of another kind")
    if g("quic", "storeLane") == g("rest", "storeLane"): bad.append("link parts share one store lane")
    if g("quic", "certs") != [":quic-quiche:verifyGeneratedTestCerts"] or g("rest", "certs"): bad.append("only the quic part mints the generated TLS fixtures")
    if ":quic-quiche:linkDebugTestMacosArm64" not in named: bad.append("link parts: quic-quiche is not in the quic part")
integ = re.search(r"\n  integration-macos-arm64:\n(.*)", t, re.S)[1]
if "pattern: macos-arm64-test-binaries-*" not in integ or "merge-multiple: true" not in integ: bad.append("the integration jobs do not take both link parts")
for part in ("quic", "rest"):
    if f"macos-arm64-test-binaries-{part}" in integ: bad.append("the integration jobs name a part")
mac = re.search(r"\n  integration-macos-arm64:\n(.*)", t, re.S)[1]
only = re.findall(r'^            only: "([^"]*)"$', mac, re.M); named = re.search(r'named="([^"]*)"', mac)
slices = re.findall(r'^            slice: "([^"]*)"$', mac, re.M)
words = [w for o in only for w in o.split() if w != "quic-quiche"]
if not named or sorted(words) != sorted(named[1].split()) or len(set(words)) != len(words): bad.append(f"macOS parts {only} against {named and named[1]}")
if only.count("") != 1 or sorted(slices) != ["", "", "1", "2", "3"] or len(only) != len(slices): bad.append(f"macOS parts: one part without names, quic-quiche slices 1 2 3: {only} {slices}")
arm = re.search(r"\n  linux-arm64-tests:\n(.*?)(?=\n  [a-z0-9-]+:\n)", open(sys.argv[1].replace("build-apple", "build-linux")).read(), re.S)[1]
aonly = re.findall(r'^            only: "([^"]*)"$', arm, re.M); anamed = re.search(r'PART_NAMED: "([^"]*)"', arm)
if not anamed or sorted(aonly) != sorted(["", anamed[1]]): bad.append(f"Linux ARM64 parts {aonly} against {anamed and anamed[1]}")
print("; ".join(bad) or "ok")
PY
)"
[ "$out" = ok ] || { echo "FAIL: $out"; exit 1; }
echo "ok: every iOS and macOS test binary runs in one shard"

# The step itself, run with the system's bash (3.2 on a Mac, where run 51155129811 could not parse it): each binary runs in exactly one part.
work="$(mktemp -d)"; trap 'rm -rf "$work"' EXIT
python3 -I - "$here/../../workflows/build-apple.yaml" "$work/step.sh" <<'PY'
import re, sys, textwrap
t = open(sys.argv[1]).read()
b = re.search(r"- name: Run macosArm64 tests \(all modules\)\n.*?        run: \|\n((?:          [^\n]*\n|\n)+)", t, re.S)[1]
open(sys.argv[2], "w").write(textwrap.dedent(b).replace("/tmp/macos-arm64.log", "step.log"))
PY
mkdir -p "$work/tree/.github/scripts" "$work/tree/scripts"
for m in tcp http3 http http2 io-testkit http-tunnel http1 udp quic-quiche; do mkdir -p "$work/tree/$m/build/bin/macosArm64/debugTest"; : >"$work/tree/$m/build/bin/macosArm64/debugTest/test.kexe"; done
printf '#!/bin/bash\necho "RAN $2"\ncase "$2" in *"${FAILS:-none}"*) exit 1 ;; esac\n' >"$work/tree/.github/scripts/native-test-launcher.sh"
printf '#!/bin/bash\necho "*"\n' >"$work/tree/scripts/measure-test-filter.sh"
printf 'import sys\nprint("slice" if sys.argv[1] == "filter" else "ok")\n' >"$work/tree/scripts/native-slices.py"
chmod +x "$work/tree/.github/scripts/native-test-launcher.sh" "$work/tree/scripts/measure-test-filter.sh"
ran() { (cd "$work/tree" && ONLY="$1" SLICE="$2" /bin/bash "$work/step.sh" 2>&1 | sed -n 's|^RAN \./\([^/]*\)/.*|\1|p' | sort | tr '\n' ' '); }
a="$(ran "tcp http3" "")"; b="$(ran "http http2 io-testkit http-tunnel" "")"; c="$(ran "quic-quiche" 1)"; d="$(ran "quic-quiche" 2)"; e="$(ran "" 3)"
[ "$a" = "http3 tcp " ] && [ "$b" = "http http-tunnel http2 io-testkit " ] && [ "$c" = "quic-quiche " ] && [ "$d" = "quic-quiche " ] && [ "$e" = "http1 quic-quiche udp " ] \
  || { echo "FAIL: the parts ran '$a' | '$b' | '$c' | '$d' | '$e'"; exit 1; }
(cd "$work/tree" && FAILS=/tcp/ ONLY="tcp http3" SLICE="" /bin/bash "$work/step.sh" >/dev/null 2>&1) && { echo "FAIL: a red binary leaves the step green"; exit 1; }
echo "ok: the macOS step runs each binary in one part (quic-quiche in three slices), and a red one turns it red"
echo "passed=2 failed=0"
