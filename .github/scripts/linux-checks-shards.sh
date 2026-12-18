#!/usr/bin/env bash
# The Gradle tasks of build-linux.yaml's checks-tests job, split into shards that run as parallel matrix legs.
#
#   linux-checks-shards.sh shards            the shard names, one per line
#   linux-checks-shards.sh modules <shard>   the projects the shard tests (":" is the root project)
#   linux-checks-shards.sh tasks   <shard>   the test + lint tasks the shard runs (one line)
#   linux-checks-shards.sh compile <shard>   the tasks that compile and link what `tasks` runs (one line)
#   linux-checks-shards.sh all               every task of every shard, sorted and unique (the self-test compares it)
#
# One list, two uses: the workflow runs `compile` before the tests (so the PR build cache is saved first) and `tasks`
# for the tests. A module that gains a test task is added HERE, to exactly one shard; the self-test
# (tests/linux-checks-shards.test.sh) fails when a module's tasks are in none or in two.
set -euo pipefail

# shard -> module paths (":" = the root project). Each module's tasks are the same in every shard it could sit in.
modules_of() {
  case "$1" in
    core) echo ": :tcp :network-monitor :trace :transport-network :io :io-loop :udp :udp-natives :outcome" ;;
    quic) echo ":quic-quiche :testkit :testsuite :sans-io :sans-io-testkit :sans-io-call :docs-samples" ;;
    http) echo ":http3 :webtransport :http-core :http1 :http :http-json :http-ksp :http2" ;;
    *) echo "unknown shard '$1'" >&2; return 2 ;;
  esac
}

# A module's test and lint tasks, without the project prefix.
tasks_of() {
  case "$1" in
    :|:tcp) echo "jvmTest jsTest wasmJsNodeTest linuxX64Test testDebugUnitTest ktlintCheck" ;;
    :network-monitor) echo "jvmTest jsNodeTest wasmJsNodeTest testDebugUnitTest linuxX64Test ktlintCheck netnsJvmProbeClasspath" ;;
    :trace|:transport-network|:testkit|:udp|:http3|:webtransport|:sans-io-testkit|:http) echo "jvmTest testDebugUnitTest jsNodeTest wasmJsNodeTest linuxX64Test ktlintCheck" ;;
    :io|:sans-io-call|:http-json) echo "jvmTest jvmAllocationC1Test testDebugUnitTest jsNodeTest wasmJsNodeTest linuxX64Test ktlintCheck" ;;
    :io-loop) echo "jvmTest testDebugUnitTest linuxX64Test ktlintCheck" ;;
    :udp-natives) echo "jvmTest testDebugUnitTest ktlintCheck verifyRuntimeGraph" ;;
    :outcome) echo "jvmTest jvmAllocationC1Test testDebugUnitTest jsNodeTest wasmJsNodeTest linuxX64Test ktlintCheck verifyRuntimeGraph pinReturnValueChecker" ;;
    :quic-quiche) echo "testDebugUnitTest jsNodeTest wasmJsNodeTest jvmProcessResources ktlintCheck" ;;
    :testsuite) echo "jvmTest mainThreadSafetyTest testDebugUnitTest linuxX64Test ktlintCheck" ;;
    :sans-io) echo "jvmTest testDebugUnitTest jsNodeTest wasmJsNodeTest linuxX64Test ktlintCheck verifyNoCoroutines" ;;
    :docs-samples) echo "checkDocSamples ktlintCheck" ;;
    :http-core|:http1) echo "jvmTest testDebugUnitTest jsNodeTest wasmJsNodeTest linuxX64Test ktlintCheck verifyNoCoroutines" ;;
    :http-ksp) echo "test ktlintCheck" ;;
    :http2) echo "jvmTest jvmAllocationC1Test testDebugUnitTest jsNodeTest wasmJsNodeTest linuxX64Test ktlintCheck verifyNoCoroutines" ;;
    *) echo "unknown module '$1'" >&2; return 2 ;;
  esac
}

qualify() { if [ "$1" = ":" ]; then echo ":$2"; else echo "$1:$2"; fi; }

cmd="${1:-}"
case "$cmd" in
  shards) printf '%s\n' core quic http ;;
  modules) modules_of "$2" ;;
  tasks)
    out=()
    for m in $(modules_of "$2"); do for t in $(tasks_of "$m"); do out+=("$(qualify "$m" "$t")"); done; done
    echo "${out[*]}" ;;
  compile)
    # Only names that exist wherever the matching test task does: <target>TestBinaries beside linuxX64Test, jvmTestClasses
    # beside jvmTest, testClasses beside the plain JVM project's `test`. Kotlin/JS and Android unit tests compile inside
    # their own test task.
    out=()
    for m in $(modules_of "$2"); do
      ts=" $(tasks_of "$m") "
      case "$ts" in *" linuxX64Test "*) out+=("$(qualify "$m" linuxX64TestBinaries)") ;; esac
      case "$ts" in *" jvmTest "*) out+=("$(qualify "$m" jvmTestClasses)") ;; esac
      case "$ts" in *" test "*) out+=("$(qualify "$m" testClasses)") ;; esac
    done
    # The benchmark modules sit outside `check`: compiled with the core shard so an API change cannot leave them broken.
    if [ "$2" = core ]; then out+=(:benchmark-android:compileReleaseAndroidTestKotlin :benchmark-android-app:compileReleaseKotlin); fi
    echo "${out[*]}" ;;
  all)
    for s in $("$0" shards); do "$0" tasks "$s"; done | tr ' ' '\n' | sort -u ;;
  *) echo "usage: $0 shards|tasks <shard>|compile <shard>|all" >&2; exit 2 ;;
esac
