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

# The producer the job waits for ends red without the artifact: the wait must end red at once (not hang, not pass). Driven by the real
# await-artifact.sh with a fake gh, under the producer name build-linux.yaml gives it and the display name a reusable workflow's
# caller prefixes ("build-linux / ").
await="${LINUX_AWAIT_SCRIPT:-$here/../await-artifact.sh}"
producer="$(sed -n 's/^ *await-natives-producer: "\(quiche natives[^"]*\)"$/\1/p' "$wf" | sort -u | head -1)"
natives_name="$(python3 -I - "$wf" <<'PY'
import re, sys
m = re.search(r"\n  natives:\n    name: \"([^\"]+)\"", open(sys.argv[1]).read())
print(m.group(1) if m else "")
PY
)"
check "the producer the wait names is the natives job's own name" "$([ -n "$producer" ] && [ "$producer" = "$natives_name" ] && echo 0 || echo 1)"
tmp="$(mktemp -d)"
printf '%s' '{"artifacts":[],"total_count":0}' >"$tmp/artifacts.json"
printf '{"jobs":[{"name":"build-linux / %s","status":"completed","conclusion":"failure"}]}' "$natives_name" >"$tmp/jobs.json"
cat >"$tmp/gh" <<'GH'
#!/usr/bin/env bash
path=""; expr=""
while [ $# -gt 0 ]; do case "$1" in --jq) expr="$2"; shift ;; repos/*) path="$1" ;; esac; shift; done
case "$path" in
  *"/artifacts"*) jq -r "$expr" "$FAKE_DIR/artifacts.json" ;;
  *"/jobs"*) jq -r "$expr" "$FAKE_DIR/jobs.json" ;;
esac
GH
chmod +x "$tmp/gh"
out="$(PATH="$tmp:$PATH" FAKE_DIR="$tmp" GITHUB_RUN_ID=1 GITHUB_REPOSITORY=o/r GH_TOKEN=x timeout 60 bash "$await" quiche-linux-natives-full "$producer" 0 1 2>&1)"
rc=$?
rm -rf "$tmp"
check "a natives job that failed ends the wait red, naming the missing artifact (exit $rc)" "$([ "$rc" = 1 ] && grep -qF "without uploading quiche-linux-natives-full" <<<"$out" && echo 0 || echo 1)"
echo "passed=$pass failed=$fail"
[ "$fail" -eq 0 ]
