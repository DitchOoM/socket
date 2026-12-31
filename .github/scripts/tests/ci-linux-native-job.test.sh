#!/usr/bin/env bash
# The Linux native tests (compile, link, run of every `*:linuxX64Test`) are a job of their own, so the JVM, JS and Android tests of
# `checks-tests` start the 12 minutes of compile and link earlier. Nothing may be lost in the move: the same test tasks run, none
# stays behind in `checks-tests`, and the netns steps that read the network-monitor test binary run where it is linked.
set -u
here="$(cd "$(dirname "$0")" && pwd)"
wf="${CI_LINUX_NATIVE_WORKFLOW:-$here/../../workflows/build-linux.yaml}"
pass=0 fail=0
check() { if [ "$2" = 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; fail=$((fail + 1)); fi; }
res="$(python3 -I - "$wf" <<'PY'
import re, sys
t = open(sys.argv[1]).read()
expected = """:linuxX64Test :tcp:linuxX64Test :network-monitor:linuxX64Test :trace:linuxX64Test :transport-network:linuxX64Test :testkit:linuxX64Test
:testsuite:linuxX64Test :http3:linuxX64Test :webtransport:linuxX64Test :http-testkit:linuxX64Test :http-tunnel:linuxX64Test :io:linuxX64Test
:io-loop:linuxX64Test :udp:linuxX64Test :outcome:linuxX64Test :sans-io:linuxX64Test :sans-io-testkit:linuxX64Test :sans-io-call:linuxX64Test
:http-core:linuxX64Test :http1:linuxX64Test :http:linuxX64Test :http-json:linuxX64Test :http2:linuxX64Test""".split()
# Never run by any job before this move (found by comparing `linuxX64Test -m` with the workflow); they pass on alien.
added = """:address:linuxX64Test :file-path:linuxX64Test :file:linuxX64Test :quic:linuxX64Test :io-testkit:linuxX64Test :io-loop-testkit:linuxX64Test :tcp-testkit:linuxX64Test
:webtransport-testkit:linuxX64Test :http2-testkit:linuxX64Test :benchmark-native:linuxX64Test :websocket:linuxX64Test""".split()
def job(name):
    m = re.search(r'\n  ' + re.escape(name) + r':\n(.*?)(?=\n  [a-z0-9-]+:\n|\Z)', t, re.S)
    return m.group(1) if m else None
checks, native = job("checks-tests"), job("linux-native-tests")
bad = []
if checks is None or native is None:
    print("missing job"); sys.exit()
if re.search(r'linuxX64TestBinaries', checks.split("Compile and link the Linux checks test binaries")[1].split("- name:")[0]):
    bad.append("checks-tests still links the Linux test binaries")
left = [x for x in re.findall(r'(?<![#\w`])(:[a-z0-9-]*:?linuxX64Test)\b', "\n".join(l for l in checks.split("\n") if not l.strip().startswith("#")))]
if left:
    bad.append("checks-tests still runs " + " ".join(left))
run = re.search(r'gradle-retry.sh linuxX64TestBinaries \\\n\s+([^\n]*) \\\n', native)
got = run.group(1).split() if run else []
if sorted(set(got) - {":network-monitor:netnsJvmProbeClasspath"}) != sorted(expected + added):
    bad.append("the native job's tasks differ from the ones that ran in checks-tests plus those added since: " + " ".join(sorted(set(got) ^ set(expected + added))))
if ":network-monitor:netnsJvmProbeClasspath" not in got:
    bad.append("the netns harness needs :network-monitor:netnsJvmProbeClasspath in the native job")
for step in ("NetworkMonitor route resolution — netns integration (Linux)", "Wi-Fi link-kind classification — mac80211_hwsim (Linux, best-effort)"):
    if step not in native:
        bad.append("not in the native job: " + step)
    if step in checks:
        bad.append("still in checks-tests: " + step)
if re.search(r'^    needs:', native, re.M) or not (0 < native.find("ci-before-natives.init.gradle") < native.find("actions/linux-quiche-natives") < native.find("Compile, link and run the Linux native tests")):
    bad.append("the native job does not compile beside the natives job and wait for the natives before it links")
print("\n".join(bad) if bad else "ok")
PY
)"
check "the Linux native tests moved whole into linux-native-tests${res:+ ($res)}" "$([ "$res" = ok ] && echo 0 || echo 1)"
echo "passed=$pass failed=$fail"
[ "$fail" -eq 0 ]
