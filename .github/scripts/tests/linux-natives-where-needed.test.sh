#!/usr/bin/env bash
# The Linux JVM/JS/Android job starts with the run and waits for the quiche natives only where its build first reads them
# (linux-quiche-natives), after the compile that needs none (scripts/ci-before-natives.init.gradle). Measured on run
# 51030633430: the natives job ended 10.7 minutes into the run and every job that needed it started then.
set -u
here="$(cd "$(dirname "$0")" && pwd)"
wf="${LINUX_WORKFLOW:-$here/../../workflows/build-linux.yaml}"
env_action="${LINUX_ENV_ACTION:-$here/../../actions/linux-quiche-env/action.yml}"
nat_action="${LINUX_NATIVES_ACTION:-$here/../../actions/linux-quiche-natives/action.yml}"
init="${LINUX_INIT_SCRIPT:-$here/../../../scripts/ci-before-natives.init.gradle}"
pass=0 fail=0
check() { if [ "$2" = 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; fail=$((fail + 1)); fi; }
res="$(python3 -I - "$wf" "$env_action" "$nat_action" "$init" <<'PY'
import re, sys, os
wf, envf, natf, init = (open(p).read() if os.path.exists(p) else "" for p in sys.argv[1:5])
job = re.search(r"\n  checks-tests:\n(.*?)(?=\n  [a-z0-9-]+:\n)", wf, re.S)
job = job.group(1) if job else ""
print("needs-natives=" + ("yes" if re.search(r"^    needs:.*\bnatives\b", job, re.M) else "no"))
print("env-later=" + ("yes" if re.search(r"linux-quiche-env\n\s*with:\n\s*natives: later", job) else "no"))
pre = job.find("ci-before-natives.init.gradle")
wait = job.find("./.github/actions/linux-quiche-natives")
comp = job.find("name: Compile and link the Linux checks test binaries")
tests = job.find("name: Run checks and tests")
print("precompile-then-wait-then-compile=" + ("yes" if 0 <= pre < wait < comp < tests else "no"))
print("wait-names-producer=" + ("yes" if 'await-natives-producer: "quiche natives (Linux/Android/Windows)"' in job else "no"))
print("action-awaits-before-download=" + ("yes" if natf.find("await-artifact") != -1 and natf.find("await-artifact") < natf.find("download-artifact") else "no"))
print("env-delegates=" + ("yes" if "uses: ./.github/actions/linux-quiche-natives" in envf and "download-artifact" not in envf else "no"))
print("init-covers-android-natives=" + ("yes" if "buildAndroid" in init else "no"))
PY
)"
get() { printf '%s\n' "$res" | sed -n "s/^$1=//p"; }
check "checks-tests does not need the natives job" "$([ "$(get needs-natives)" = no ] && echo 0 || echo 1)"
check "checks-tests calls the env with natives: later" "$([ "$(get env-later)" = yes ] && echo 0 || echo 1)"
check "pre-compile, then the wait, then the compile that reads the natives, then the tests" "$([ "$(get precompile-then-wait-then-compile)" = yes ] && echo 0 || echo 1)"
check "the wait names the natives producer job" "$([ "$(get wait-names-producer)" = yes ] && echo 0 || echo 1)"
check "the natives action awaits the artifact before it downloads" "$([ "$(get action-awaits-before-download)" = yes ] && echo 0 || echo 1)"
check "the env holds no download of its own" "$([ "$(get env-delegates)" = yes ] && echo 0 || echo 1)"
check "the init script switches off the Android cargo builds" "$([ "$(get init-covers-android-natives)" = yes ] && echo 0 || echo 1)"
echo "passed=$pass failed=$fail"
[ "$fail" -eq 0 ]
