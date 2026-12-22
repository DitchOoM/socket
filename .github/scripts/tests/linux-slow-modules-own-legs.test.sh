#!/usr/bin/env bash
# :http3:jvmTest and :http-tunnel:jvmTest run in their own parallel job (slow-jvm-modules), not inside the one Gradle call of
# checks-tests: run 51030633430 measured 1671 s and 1325 s of suite time for 110 s and 4.8 s of test cases (the leak kit's
# 60 s settle per finding), which held the job for 24 of its 43 test minutes. Every suite still runs exactly once.
set -u
here="$(cd "$(dirname "$0")" && pwd)"
wf="${LINUX_WORKFLOW:-$here/../../workflows/build-linux.yaml}"
red="${CI_RED:-$here/../ci-red.py}"
pass=0 fail=0
check() { if [ "$2" = 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; fail=$((fail + 1)); fi; }
res="$(python3 -I - "$wf" "$red" <<'PY'
import re, sys
wf = open(sys.argv[1]).read()
red = open(sys.argv[2]).read()
def job(name):
    m = re.search(r"\n  %s:\n(.*?)(?=\n  [a-z0-9-]+:\n)" % re.escape(name), wf, re.S)
    return m.group(1) if m else ""
def code(s):
    return "\n".join(l for l in s.split("\n") if not l.lstrip().startswith("#"))
main, slow = code(job("checks-tests")), code(job("slow-jvm-modules"))
for task in (":http3:jvmTest", ":http-tunnel:jvmTest"):
    key = task.strip(":").replace(":", "_").replace("-", "_")
    in_main = len(re.findall(re.escape(task) + r"(?=[\s\\\"]|$)", main))
    in_slow = len(re.findall(r'tasks: "%s"' % re.escape(task), slow))
    print("%s=%s" % (key, "yes" if in_main == 0 and in_slow == 1 else "no main=%d slow=%d" % (in_main, in_slow)))
print("interop-with-http3=" + ("yes" if "matrix.leg.interop == 'true'" in slow and slow.count("run-server.sh start") == 1 and "run-server.sh start" not in main else "no"))
print("main-no-interop=" + ("yes" if "qpack-diff/run-qpack-diff.sh" not in main else "no"))
print("leakkit-upload=" + ("yes" if "leakkit-linux-slow-${{ matrix.leg.slug }}" in slow else "no"))
print("needs-nothing=" + ("yes" if not re.search(r"^    needs:", slow, re.M) and "await-natives-producer" in slow else "no"))
print("red-lane=" + ("yes" if "slow modules" in red and "leakkit-linux-slow-" in red else "no"))
PY
)"
get() { printf '%s\n' "$res" | sed -n "s/^$1=//p"; }
check ":http3:jvmTest runs once, in slow-jvm-modules ($(get http3_jvmTest))" "$([ "$(get http3_jvmTest)" = yes ] && echo 0 || echo 1)"
check ":http-tunnel:jvmTest runs once, in slow-jvm-modules ($(get http_tunnel_jvmTest))" "$([ "$(get http_tunnel_jvmTest)" = yes ] && echo 0 || echo 1)"
check "the interop containers start only in the http3 leg" "$([ "$(get interop-with-http3)" = yes ] && echo 0 || echo 1)"
check "checks-tests no longer starts the QPACK oracle" "$([ "$(get main-no-interop)" = yes ] && echo 0 || echo 1)"
check "each leg uploads its leak kit report" "$([ "$(get leakkit-upload)" = yes ] && echo 0 || echo 1)"
check "the legs start beside natives and wait inside the env" "$([ "$(get needs-nothing)" = yes ] && echo 0 || echo 1)"
check "ci-red.py knows the lane and its artifacts" "$([ "$(get red-lane)" = yes ] && echo 0 || echo 1)"
echo "passed=$pass failed=$fail"
[ "$fail" -eq 0 ]
