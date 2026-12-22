#!/usr/bin/env bash
# apple-quiche-natives (called by apple-quiche-env) waits (await-natives-producer) for the natives a job starts beside, then downloads them. Every same-run artifact it
# downloads is awaited by name first: build-apple.yaml uploads quiche-apple-natives BEFORE the simulation and diagnostic natives are
# built, so waiting for the first alone lets a consumer reach the others before they exist ("Artifact not found for name:
# quiche-sim-macos-natives", run 50959331362, all three Apple JVM quiche jobs).
set -u
here="$(cd "$(dirname "$0")" && pwd)"
act="${APPLE_ENV_ACTION:-$here/../../actions/apple-quiche-natives/action.yml}"
pass=0 fail=0
check() { if [ "$2" = 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; fail=$((fail + 1)); fi; }
res="$(python3 -I - "$act" <<'PY'
import re, sys
t = open(sys.argv[1]).read()
down = set(re.findall(r"download-artifact@[^\n]*\n\s*with:\n\s*name: (quiche-[a-z-]+-macos-natives|quiche-apple-natives)\b", t))
waited = set(re.findall(r"uses: \./\.github/actions/await-artifact\n\s*with:\n\s*name: ([a-z-]+)", t))
missing = sorted(down - waited)
print("ok" if not missing else "downloaded without an await: " + ", ".join(missing))
PY
)"
check "every same-run natives artifact the action downloads is awaited first (${res})" "$([ "$res" = ok ] && echo 0 || echo 1)"
echo "passed=$pass failed=$fail"
[ "$fail" -eq 0 ]
