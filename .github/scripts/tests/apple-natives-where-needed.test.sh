#!/usr/bin/env bash
# build-apple.yaml's Kotlin/Native shards wait for the `natives` job only for what they read, and only after the compile that needs none of
# it. Run 50980862770: every shard sat 7.1 minutes at the wait before its first Gradle call, tvOS, watchOS and ktlint included although
# their task graphs name no prebuilt library; the iOS shards then lost 6 to 11 minutes more to a simulator booting beside Gradle's start.
# The graph half is pinned by fixtures that scripts/apple-natives-graphs.sh writes on a Mac (refresh them with it).
set -u
here="$(cd "$(dirname "$0")" && pwd)"
gh="$here/../.."
wf="${APPLE_WORKFLOW:-$gh/workflows/build-apple.yaml}"
fx="$here/fixtures/apple-natives"
chk="$gh/scripts/apple-natives-check.py"
pass=0 fail=0
check() { if [ "$2" = 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; fail=$((fail + 1)); fi; }
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

python3 -I "$chk" --workflow "$wf" --graphs "$fx" >"$tmp/out" 2>&1
rc=$?
check "every shard's natives/libs agree with its task graph ($(tail -1 "$tmp/out"))" "$rc"

# Red cases: each one is a way the declaration and the graph drift apart.
mut() { # <name> <sed expr on the workflow> -> workflow copy
  sed -e "$2" "$wf" >"$tmp/$1.yaml"
}
mut tvos-later 's/natives: "none"/natives: "later"/'
python3 -I "$chk" --workflow "$tmp/tvos-later.yaml" --graphs "$fx" >"$tmp/o" 2>&1
check "a shard that reads no natives but says 'later' without libs is refused" "$([ $? -ne 0 ] && grep -q "libs is \[\] but the graph builds \[\]\|nothing to compile" "$tmp/o" && echo 0 || echo 1)"

mut wronglibs 's/libs: "ios-simulator-arm64"/libs: "macos-arm64"/'
python3 -I "$chk" --workflow "$tmp/wronglibs.yaml" --graphs "$fx" >"$tmp/o" 2>&1
check "libs that name a library the graph does not build are refused" "$([ $? -ne 0 ] && grep -q "ios-simulator" "$tmp/o" && echo 0 || echo 1)"

mkdir -p "$tmp/g"
cp "$fx"/*.txt "$tmp/g/"
echo "needs :quic-quiche:cinteropQuicheTvosSimulatorArm64" >"$tmp/g/tvos-simulator.txt"
python3 -I "$chk" --workflow "$wf" --graphs "$tmp/g" >"$tmp/o" 2>&1
check "a 'none' shard whose graph reaches a prebuilt library is refused" "$([ $? -ne 0 ] && grep -q "tvos-simulator: declares natives: none" "$tmp/o" && echo 0 || echo 1)"

cp "$fx"/*.txt "$tmp/g/"
echo "needs :quic-quiche:buildQuicheStaticIosArm64" >>"$tmp/g/ios-simulator.txt"
python3 -I "$chk" --workflow "$wf" --graphs "$tmp/g" >"$tmp/o" 2>&1
check "a shard that starts reading one more library than it declares is refused" "$([ $? -ne 0 ] && grep -q "ios-simulator: libs is" "$tmp/o" && echo 0 || echo 1)"

# The measurement job waited 16 minutes for natives that :tcp's gate and most of its compile do not read, and its limit ended it (run 51959899485).
mut early 's/^          \.github\/scripts\/gradle-retry\.sh :quic-quiche:macosArm64AllocationGateTest :http3/          .github\/scripts\/gradle-retry.sh :quic-quiche:macosArm64AllocationGateTest :tcp:macosArm64AllocationGateTest :http3/'
python3 -I "$chk" --workflow "$tmp/early.yaml" --graphs "$fx" >"$tmp/o" 2>&1
check "a job task that reads no natives and runs after the wait is refused" "$([ $? -ne 0 ] && grep -q "measure-macos-arm64: :tcp:macosArm64AllocationGateTest reads no prebuilt library" "$tmp/o" && echo 0 || echo 1)"

cp "$fx"/*.txt "$tmp/g/"
echo "needs :tcp:macosArm64AllocationGateTest" >>"$tmp/g/job-measure.txt"
python3 -I "$chk" --workflow "$wf" --graphs "$tmp/g" >"$tmp/o" 2>&1
check "a job task that starts reading a prebuilt library and runs before the wait is refused" "$([ $? -ne 0 ] && grep -q "measure-macos-arm64: :tcp:macosArm64AllocationGateTest reads a prebuilt library" "$tmp/o" && echo 0 || echo 1)"

# The workflow's own order: compile first, then the wait, then the capture window's marker, then the link; the simulator boots after the link.
res="$(python3 -I - "$wf" <<'PY'
import re, sys
t = open(sys.argv[1]).read()
body = t[t.index("\n  kn-tests:\n"):]
body = body[:body.index("\n  jvm-compile:\n")]
def pos(s):
    i = body.find(s)
    return i if i >= 0 else None
order = [("pre-compile", "- name: Compile what needs no quiche natives, while they build"),
         ("wait", "- name: Wait for the quiche natives of this run"),
         ("capture", "mode: start"),
         ("link", "- name: Compile and link the ${{ matrix.shard.name }} test binaries"),
         ("boot", "- name: Start booting an iOS simulator")]
ps = [(n, pos(s)) for n, s in order]
bad = [n for n, p in ps if p is None]
if not bad:
    vals = [p for _, p in ps]
    if vals != sorted(vals):
        bad = ["order is " + " < ".join(n for n, _ in sorted(ps, key=lambda x: x[1]))]
env = re.search(r"- uses: \./\.github/actions/apple-quiche-env\n\s*id: quiche_env\n\s*with:\n((?:\s+[^\n]*\n)+?)\s*#|- uses: \./\.github/actions/apple-quiche-env\n\s*id: quiche_env\n\s*with:\n((?:          [^\n]*\n)+)", body)
if "natives: ${{ matrix.shard.natives }}" not in body:
    bad.append("the env step does not take the shard's natives")
if "await-natives-producer" in body.split("- name: Wait for the quiche natives of this run")[0]:
    bad.append("something waits for natives before the pre-compile")
if "--init-script scripts/ci-before-natives.init.gradle" not in body:
    bad.append("the pre-compile does not use the init script")
print("ok" if not bad else "; ".join(bad))
PY
)"
check "kn-tests order: pre-compile < wait < capture marker < link < simulator boot (${res})" "$([ "$res" = ok ] && echo 0 || echo 1)"

# The env hands the natives to the apple-quiche-natives action and keeps none of them itself.
env="$gh/actions/apple-quiche-env/action.yml"
nat="$gh/actions/apple-quiche-natives/action.yml"
{ grep -q "uses: ./.github/actions/apple-quiche-natives" "$env" && ! grep -q "download-artifact" "$env" && grep -q "download-artifact" "$nat"; }
check "apple-quiche-env delegates every natives download to apple-quiche-natives" "$?"
{ grep -q 'now|later|none' "$env" && grep -q "inputs.natives == 'now'" "$env"; }
check "apple-quiche-env: natives is now (default), later or none" "$?"
echo "passed=$pass failed=$fail"
[ "$fail" -eq 0 ]
