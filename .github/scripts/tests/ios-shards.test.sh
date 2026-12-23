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
for m in tcp http3 http udp quic-quiche; do mkdir -p "$work/tree/$m/build/bin/macosArm64/debugTest"; : >"$work/tree/$m/build/bin/macosArm64/debugTest/test.kexe"; done
printf '#!/bin/bash\necho "RAN $2"\ncase "$2" in *"${FAILS:-none}"*) exit 1 ;; esac\n' >"$work/tree/.github/scripts/native-test-launcher.sh"
printf '#!/bin/bash\necho "*"\n' >"$work/tree/scripts/measure-test-filter.sh"
chmod +x "$work/tree/.github/scripts/native-test-launcher.sh" "$work/tree/scripts/measure-test-filter.sh"
ran() { (cd "$work/tree" && ONLY="$1" /bin/bash "$work/step.sh" 2>&1 | sed -n 's|^RAN \./\([^/]*\)/.*|\1|p' | sort | tr '\n' ' '); }
a="$(ran "tcp http3")"; b="$(ran "")"
[ "$a" = "http3 tcp " ] && [ "$b" = "http quic-quiche udp " ] || { echo "FAIL: the named part ran '$a', the rest '$b'"; exit 1; }
(cd "$work/tree" && FAILS=/tcp/ ONLY="tcp http3" /bin/bash "$work/step.sh" >/dev/null 2>&1) && { echo "FAIL: a red binary leaves the step green"; exit 1; }
echo "ok: the macOS step runs each binary in one part, and a red one turns it red"
echo "passed=2 failed=0"
