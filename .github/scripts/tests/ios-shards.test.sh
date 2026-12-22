#!/usr/bin/env bash
# The iOS simulator tests are three shards and the macosArm64 binaries two parts; nothing may fall between them. The shard with an unqualified
# task leaves out exactly what the other two name, in its test tasks and in the binaries it links first; the macOS part without names runs what
# the other does not.
set -u
here="$(cd "$(dirname "$0")" && pwd)"
out="$(python3 -I - "$here/../../workflows/build-apple.yaml" <<'PY'
import re, sys
t = open(sys.argv[1]).read(); bad = []
kn = re.search(r"\n  kn-tests:\n(.*?)(?=\n  [a-z0-9-]+:\n)", t, re.S)[1]
sh = {m[0]: m[1] for m in re.findall(r'          - name: "(iOS simulator[^"]*)"\n((?:            [^\n]*\n)+)', kn)}
if set(sh) != {"iOS simulator", "iOS simulator (quiche)", "iOS simulator (http)"}: bad.append(f"shards: {sorted(sh)}")
else:
    f = lambda n, k: re.search(r'%s: "([^"]*)"' % k, sh[n])[1].split()
    for key, task in (("tasks", "iosSimulatorArm64Test"), ("linkFirst", "linkDebugTestIosSimulatorArm64")):
        w = f("iOS simulator", key); left = [w[i + 1] for i, x in enumerate(w) if x == "-x"]
        named = f("iOS simulator (quiche)", key) + f("iOS simulator (http)", key)
        if w[0] != task or sorted(left) != sorted(named) or len(set(named)) != len(named): bad.append(f"{key}: left out and named differ: {sorted(set(left) ^ set(named))}")
        if any(not x.endswith(":" + task) for x in named): bad.append(f"{key}: a task of another kind")
mac = re.search(r"\n  integration-macos-arm64:\n(.*)", t, re.S)[1]
only = re.findall(r'^            only: "([^"]*)"$', mac, re.M); named = re.search(r'named="([^"]*)"', mac)
if sorted(only) != sorted(["", named[1] if named else "?"]): bad.append(f"macOS parts {only} against {named and named[1]}")
print("; ".join(bad) or "ok")
PY
)"
[ "$out" = ok ] && { echo "ok: every iOS and macOS test binary runs in one shard"; echo "passed=1 failed=0"; } || { echo "FAIL: $out"; exit 1; }
