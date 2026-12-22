#!/usr/bin/env bash
# gradle/failure-evidence.gradle.kts, the no-progress watchdog: a Node test process that will not exit after its tests leaves its own diagnostic
# report, without the process environment; it is ended; its task is RED; and the other task of the same call still runs. The red is what this
# test is for: Gradle calls a Node test task whose process was ended after its last test a success (found by hand 2026-12-22).
# A real Gradle build of a throwaway project that applies the real script, with a test task that waits for a Node process as Kotlin's does.
set -u
here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../../.." && pwd)"
command -v node >/dev/null || { echo "FAIL: no node on PATH"; exit 1; }
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
tmp="$(cd "$tmp" && pwd -P)"
mkdir -p "$tmp/gradle" "$tmp/build/js/packages/hang-test" "$tmp/build/core-flight/hang"
cp "$root/gradle/failure-evidence.gradle.kts" "$tmp/gradle/"
echo 'rootProject.name = "hang"' >"$tmp/settings.gradle.kts"
echo 'setInterval(() => {}, 1000)' >"$tmp/build/js/packages/hang-test/leaves-an-interval.js"
cat >"$tmp/build.gradle.kts" <<'K'
import org.gradle.api.internal.tasks.testing.TestExecuter
import org.gradle.api.internal.tasks.testing.TestExecutionSpec
import org.gradle.api.internal.tasks.testing.TestResultProcessor

apply(from = "gradle/failure-evidence.gradle.kts")

/** As Kotlin's Node test task: starts Node, waits for it, and does not mind how it ended when no test failed. */
abstract class NodeLike : AbstractTestTask() {
    @get:Input var script = ""

    override fun createTestExecutionSpec(): TestExecutionSpec = object : TestExecutionSpec {}

    override fun createTestExecuter(): TestExecuter<out TestExecutionSpec> =
        object : TestExecuter<TestExecutionSpec> {
            override fun execute(spec: TestExecutionSpec, processor: TestResultProcessor) {
                val hang = project.layout.buildDirectory.dir("core-flight/hang").get().asFile.also { it.mkdirs() }
                val node = ProcessBuilder("node", script)
                node.environment()["A_TOKEN"] = "must-not-be-kept"
                node.environment()["NODE_OPTIONS"] = "--report-on-signal --report-signal=SIGUSR2 " + System.getProperty("exclude") + " \"--report-directory=$hang\""
                node.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor()
            }

            override fun stopNow() = Unit
        }
}

tasks.register<NodeLike>("jsNodeTest") {
    script = file("build/js/packages/hang-test/leaves-an-interval.js").path
    failOnNoDiscoveredTests.set(false) // the red must come from the watchdog, not from a fake that reports no test
    binaryResultsDirectory.set(layout.buildDirectory.dir("r"))
    reports.html.required.set(false)
    reports.junitXml.required.set(false)
    reports.junitXml.outputLocation.set(layout.buildDirectory.dir("x"))
    reports.html.outputLocation.set(layout.buildDirectory.dir("h"))
}
tasks.register("other") { mustRunAfter("jsNodeTest"); doLast { println("THE OTHER TASK RAN") } }
K
pass=0 fail=0
check() { if [ "$2" = 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; tail -40 "$tmp/out"; fail=$((fail + 1)); fi; }
build() { rm -rf "$tmp/build/core-flight" "$tmp/build/core-flight-runs"; ( cd "$root" && env -u GITHUB_ACTIONS timeout 240 ./gradlew -p "$tmp" jsNodeTest other --continue --no-scan --no-daemon --no-configuration-cache --console=plain -PtestNoProgressSeconds=3 -PtestNoProgressSpacing=2 "$@" ) >"$tmp/out" 2>&1; }
hang="$tmp/build/core-flight/hang"
build -PtestHangEnds=true "-Dexclude=--report-exclude-env --report-exclude-network"; rc=$?
check "a task whose process was ended is red and says why" "$([ $rc = 1 ] && grep -q 'Task :jsNodeTest FAILED' "$tmp/out" && grep -q '> HANG: :jsNodeTest was quiet' "$tmp/out" && echo 0 || echo 1)"
check "the other task of the call still ran" "$(grep -q 'THE OTHER TASK RAN' "$tmp/out" && echo 0 || echo 1)"
report="$(ls "$hang"/report.*.json 2>/dev/null | head -1)"
check "Node's own report is kept, with its open handles and without the environment" "$([ -n "$report" ] && python3 -I -c '
import json, sys
t = open(sys.argv[1]).read(); r = json.loads(t)
sys.exit(0 if any(h["type"] == "timer" for h in r["libuv"]) and "environmentVariables" not in r and "must-not-be-kept" not in t else 1)' "$report" && echo 0 || echo 1)"
build -PtestHangEnds=true "-Dexclude="
check "a report that holds the environment is deleted, and the note says so" "$(! ls "$hang"/report.*.json >/dev/null 2>&1 && grep -q 'was deleted' "$hang"/*.threads.txt && ! grep -rq must-not-be-kept "$tmp/build/core-flight" && echo 0 || echo 1)"
echo "passed=$pass failed=$fail"; [ "$fail" -eq 0 ]
