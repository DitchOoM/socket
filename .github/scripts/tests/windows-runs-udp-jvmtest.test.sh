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
grep -E '^\s+run: \./gradlew :jvmTest .*:udp:jvmTest ' <<<"$job" >/dev/null; check "the Windows test step runs :udp:jvmTest" $?
grep -E '^\s+run: \./gradlew :compileTestKotlinJvm .*:udp:compileTestKotlinJvm ' <<<"$job" >/dev/null; check "the compile step builds :udp's tests while the DLL is built" $?
grep -q "continue-on-error: true" <<<"$job"; check "the job stays continue-on-error" $?
echo "passed=$pass failed=$fail"
[ "$fail" -eq 0 ]
