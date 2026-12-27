#!/usr/bin/env bash
# The big Linux job is four shards (JVM | JVM / HTTP and conformance | JS / Wasm | Android / static checks). Together they run what its one Gradle call ran before the
# split (2026-12-22, commit aaae68bd22), each task in exactly one shard. A task added later goes into a shard; one taken out of the list below
# needs a reason here. Left out on purpose: the 31 ktlintCheck tasks, which the `lint` job runs for
# every module in the same run, and the 7 allocation gates that were named here, which the `allocation-gates` job runs (allocation-gates.test.sh).
# The last line of the list: six modules' jvmTest that no lane ran until 2026-12-22 (test-coverage.py); the line after it, tasks found
# the same way on 2026-12-23 (extended to the `test` and `testC1` tasks).
set -u
here="$(cd "$(dirname "$0")" && pwd)"
wf="${LINUX_WORKFLOW:-$here/../../workflows/build-linux.yaml}"
before="
:jvmTest :tcp:jvmTest :jsTest :tcp:jsTest :js-check-esm:runCheck
:js-check-cjs:runCheck :java-probe:runProbe :wasmJsNodeTest :tcp:wasmJsNodeTest :testDebugUnitTest :tcp:testDebugUnitTest
:network-monitor:jvmTest :network-monitor:jsNodeTest :network-monitor:wasmJsNodeTest :network-monitor:testDebugUnitTest
:network-monitor:netnsJvmProbeClasspath :quic-quiche:testDebugUnitTest :quic-quiche:jsNodeTest :quic-quiche:wasmJsNodeTest
:quic-quiche:jvmProcessResources :trace:jvmTest :trace:testDebugUnitTest :trace:jsNodeTest :trace:wasmJsNodeTest :transport-network:jvmTest
:transport-network:testDebugUnitTest :transport-network:jsNodeTest :transport-network:wasmJsNodeTest :testkit:jvmTest
:testkit:testDebugUnitTest :testkit:jsNodeTest :testkit:wasmJsNodeTest :testsuite:jvmTest :testsuite:mainThreadSafetyTest
:testsuite:testDebugUnitTest :http3:jsNodeTest :http3:wasmJsNodeTest :http3:testDebugUnitTest :webtransport:jvmTest
:webtransport:testDebugUnitTest :webtransport:jsNodeTest :webtransport:wasmJsNodeTest :webtransport-testkit:jvmTest :tcp-testkit:jvmTest
:http1-testkit:jvmTest :http-testkit:jvmTest :http-testkit:jsNodeTest :http-testkit:wasmJsNodeTest :http-tunnel:jsNodeTest
:http-tunnel:wasmJsNodeTest :io:jvmTest :io:testDebugUnitTest :io:jsNodeTest :io:wasmJsNodeTest :io-loop:jvmTest
:io-loop:testDebugUnitTest :udp:jvmTest :udp:testDebugUnitTest :udp:jsNodeTest :udp:wasmJsNodeTest :udp-natives:jvmTest
:udp-natives:testDebugUnitTest :udp-natives:verifyRuntimeGraph :outcome:jvmTest :outcome:testDebugUnitTest
:outcome:jsNodeTest :outcome:wasmJsNodeTest :outcome:verifyRuntimeGraph :outcome:pinReturnValueChecker :sans-io:jvmTest
:sans-io:testDebugUnitTest :sans-io:jsNodeTest :sans-io:wasmJsNodeTest :sans-io:verifyNoCoroutines :sans-io-testkit:jvmTest
:sans-io-testkit:testDebugUnitTest :sans-io-testkit:jsNodeTest :sans-io-testkit:wasmJsNodeTest :sans-io-call:jvmTest
:sans-io-call:testDebugUnitTest :sans-io-call:jsNodeTest :sans-io-call:wasmJsNodeTest :http-core:jvmTest
:http-core:testDebugUnitTest :http-core:jsNodeTest :http-core:wasmJsNodeTest :http1:jvmTest :http1:testDebugUnitTest :http1:jsNodeTest
:http1:wasmJsNodeTest :http:jvmTest :http:testDebugUnitTest :http:jsNodeTest :http:wasmJsNodeTest :http-json:jvmTest :http-okhttp:jvmTest
:http-json:testDebugUnitTest :http-okhttp:testDebugUnitTest :http-json:jsNodeTest :http-json:wasmJsNodeTest :http-ksp:test :http2:jvmTest
:http2:testDebugUnitTest :http2:jsNodeTest :http2:wasmJsNodeTest :address:wasmJsNodeTest :file-path:wasmJsNodeTest :file:wasmJsNodeTest
:io-testkit:wasmJsNodeTest :http2-testkit:wasmJsNodeTest :quic:wasmJsNodeTest :tcp-testkit:wasmJsNodeTest :address:jsNodeTest
:file-path:jsNodeTest :file:jsNodeTest :http2-testkit:jsNodeTest :io-testkit:jsNodeTest :quic:jsNodeTest :tcp-testkit:jsNodeTest :address:testDebugUnitTest
:file-path:testDebugUnitTest :file:testDebugUnitTest :http-testkit:testDebugUnitTest :http-tunnel:testDebugUnitTest :http2-testkit:testDebugUnitTest
:io-testkit:testDebugUnitTest :quic:testDebugUnitTest :tcp-testkit:testDebugUnitTest :docs-samples:checkDocSamples
:address:jvmTest :file-path:jvmTest :file:jvmTest :quic:jvmTest :io-testkit:jvmTest :http2-testkit:jvmTest :io-loop-testkit:jvmTest
:api-ksp:test :api-ksp:testC1 :quic-trace-tools:test :hprof-suspended:test :benchmark-soak:test
"
out="$(BEFORE="$before" python3 -I - "$wf" <<'PY'
import collections, os, re, sys
t = open(sys.argv[1]).read()
job = re.search(r"\n  checks-tests:\n(.*?)(?=\n  [a-z0-9-]+:\n)", t, re.S)[1]
shards = dict(re.findall(r'slug: "([\w-]+)"\n            compile: "[^"]*"\n            tasks: >-\n((?:              [^\n]*\n)+)', job))
bad = []
if sorted(shards) != ["android", "js", "jvm", "jvm-http"]:
    bad.append("shards: " + " ".join(shards))
count = collections.Counter(x for v in shards.values() for x in v.split())
bad += [f"{x} runs in no shard" for x in os.environ["BEFORE"].split() if not count[x]]
bad += [f"{x} runs in {n} shards" for x, n in count.items() if n > 1]
if "exclude:" in job or "mode ==" in job or "mode !=" in job:
    bad.append("a shard depends on the run mode")
if job.count("gradle-retry.sh ${{ matrix.shard.tasks }}") != 1:
    bad.append("the shard's tasks are not run by the one test call")
# Every step that only one shard runs still names a shard that exists.
for s in set(re.findall(r"matrix\.shard\.slug == '([\w-]+)'", job)) - set(shards):
    bad.append(f"a step waits for shard {s}, which does not exist")
lint = re.search(r"\n  lint:\n(.*?)(?=\n  [a-z0-9-]+:\n)", t, re.S)[1]
if not re.search(r"gradle-retry\.sh ktlintCheck ktlintKotlinScriptCheck ", lint):
    bad.append("the lint job does not run ktlintCheck for every module")
print("; ".join(bad) if bad else f"ok {len(count)} tasks")
PY
)"
case "$out" in ok*) echo "ok: the shards run every task of the old job once ($out)"; echo "passed=1 failed=0" ;; *) echo "FAIL: $out"; echo "passed=0 failed=1"; exit 1 ;; esac
