# shellcheck shell=bash
# Sourced by scripts/android-emulator-tests.sh. What each module's instrumented-test run came to, and
# which adb commands ended abnormally.

# One line for a module (a directory with src/androidInstrumentedTest; "." is the root project), from
# its result XML and the Gradle output of the connected-test run:
#   PASSED <tests>             ran tests, none failed
#   FAILED <failed>/<tests>    ran tests and some failed or errored
#   NOT_STARTED                Gradle stopped before the module's connectedDebugAndroidTest task began
#   RAN_NONE <tests>           the task began (or Gradle succeeded) and no test was reported;
#                              <tests> is 0 or "no result file"
# Arguments: <module> <gradle-output-file> <gradle-exit-status>.
module_outcome() {
  local module="$1" gradle_out="$2" gradle_exit="$3"
  local xml header tests="" failed=0 task_path=""
  for xml in "$module"/build/outputs/androidTest-results/connected/debug/TEST-*.xml; do
    [ -e "$xml" ] || continue
    header=$(grep -m1 -o '<testsuites [^>]*>' "$xml" || true)
    tests=$(grep -o ' tests="[0-9]*"' <<<"$header" | grep -o '[0-9][0-9]*' || true)
    failed=$(($(grep -o ' failures="[0-9]*"' <<<"$header" | grep -o '[0-9][0-9]*' || echo 0) +
      $(grep -o ' errors="[0-9]*"' <<<"$header" | grep -o '[0-9][0-9]*' || echo 0)))
  done
  if [ -n "$tests" ] && [ "$tests" != "0" ]; then
    if [ "$failed" -gt 0 ]; then echo "FAILED $failed/$tests"; else echo "PASSED $tests"; fi
    return
  fi
  [ "$module" = "." ] || task_path=":${module//\//:}"
  if [ "$gradle_exit" != "0" ] && ! grep -qE "^> Task ${task_path}:connectedDebugAndroidTest( |$)" "$gradle_out" 2>/dev/null; then
    echo "NOT_STARTED"
  else
    echo "RAN_NONE ${tests:-no result file}"
  fi
}

# The modules whose instrumented tests must report at least one test: each directory ("." is the root
# project) with a Kotlin or Java source under src/androidInstrumentedTest, from the tracked paths on
# stdin. A test set holding only resources compiles to nothing, so AGP runs it and reports no result.
modules_with_instrumented_tests() {
  grep -E '(^|/)src/androidInstrumentedTest/.*\.(kt|java)$' |
    sed -E 's#src/androidInstrumentedTest/.*##; s#/$##; s#^$#.#' | sort -u
}

# The quiche module's instrumented tests are one module with far more tests than one emulator runs inside the step's budget, so
# they run as the shards below, each on an emulator of its own; `rest` is every other module's and `quic` (a developer's run) is
# all of the quiche module's. A shard is a module set plus the instrumentation arguments that pick its tests, and the shards
# cover the module BY CONSTRUCTION, not by a list of classes someone has to extend:
#   quic-device  every class outside `com.ditchoom.quic.quiche.core` (the Android* device classes)
#   quic-core    every class under `com.ditchoom.quic.quiche.core` outside `...core.edge`
#   quic-edge-0 .. quic-edge-7  `...core.edge`, divided by the runner's own numShards/shardIndex (a hash of each test), so the
#                eight parts are every edge test between them and no new class can fall outside all eight
# `rest` (every other module's tests) is run as three shards, divided by module name (`rest_shard_of_module`): a lane costs about three
# minutes of emulator boot and build and a fixed time per module besides its tests, and one lane for every other module took 18.6 minutes
# of a 19-minute step on API 29 (CI run 51832308839); the heavy HTTP modules are two of the three.
# `quic_shard_of_class` is the same partition for one class name; .github/scripts/tests/android-test-outcomes.test.sh holds it
# against every test class in the tree and against the workflow's matrix, so a shard missing from either side fails CI.
ANDROID_QUIC_SHARD_MODULE="quic-quiche"
ANDROID_QUIC_SHARDS="quic-device quic-core quic-edge-0 quic-edge-1 quic-edge-2 quic-edge-3 quic-edge-4 quic-edge-5 quic-edge-6 quic-edge-7"
ANDROID_EDGE_SHARD_COUNT=8
ANDROID_REST_SHARDS="rest-http rest-wire rest-websocket rest-other"
ANDROID_QUIC_CORE_PACKAGE="com.ditchoom.quic.quiche.core"
ANDROID_QUIC_EDGE_PACKAGE="com.ditchoom.quic.quiche.core.edge"

# Whether $1 is one of the quiche module's shards.
is_quic_shard() {
  case " $ANDROID_QUIC_SHARDS " in *" $1 "*) return 0 ;; *) return 1 ;; esac
}

# The shard of the quiche module that runs the test class $1 (a fully qualified name); an edge class is in either half, by hash.
quic_shard_of_class() {
  case "$1" in
    "$ANDROID_QUIC_EDGE_PACKAGE".*) echo "quic-edge-*" ;;
    "$ANDROID_QUIC_CORE_PACKAGE".*) echo "quic-core" ;;
    *) echo "quic-device" ;;
  esac
}

# Whether $1 is one of the shards `rest` is run as.
is_rest_shard() {
  case " $ANDROID_REST_SHARDS " in *" $1 "*) return 0 ;; *) return 1 ;; esac
}

# The modules the named parts of `rest` run: the application layer of HTTP, the wire formats (HTTP/1.1, 2 and 3), and WebSocket. They are
# the heavy ones: about half of `rest`'s test time on the emulator. rest-other is every module that is in none, so a new module is in some
# part without anyone adding it to a list.
ANDROID_REST_HTTP_MODULES="http http-core http-json http-quic http-testkit http-tunnel http-tunnel-testkit"
ANDROID_REST_WIRE_MODULES="http1 http1-testkit http2 http2-testkit http3"
# Alone: its conformance tables take 5.5 of a 16-minute limit on API 29, and rest-wire with them missed it by 3 s (CI run 53007376118).
ANDROID_REST_WEBSOCKET_MODULES="websocket"

# The shard of `rest` that runs module $1 ("." is the root project).
rest_shard_of_module() {
  case " $ANDROID_REST_HTTP_MODULES " in *" $1 "*) echo rest-http; return ;; esac
  case " $ANDROID_REST_WIRE_MODULES " in *" $1 "*) echo rest-wire; return ;; esac
  case " $ANDROID_REST_WEBSOCKET_MODULES " in *" $1 "*) echo rest-websocket; return ;; esac
  echo rest-other
}

# The Gradle -P arguments, one word each, that pick shard $1's tests within its module; none for a shard that runs a whole module.
shard_runner_args() {
  local p="-Pandroid.testInstrumentationRunnerArguments"
  case "$1" in
    quic-device) echo "$p.notPackage=$ANDROID_QUIC_CORE_PACKAGE" ;;
    quic-core) echo "$p.package=$ANDROID_QUIC_CORE_PACKAGE $p.notPackage=$ANDROID_QUIC_EDGE_PACKAGE" ;;
    quic-edge-[0-9])
      [ "${1#quic-edge-}" -lt "$ANDROID_EDGE_SHARD_COUNT" ] || { echo "unknown shard '$1'" >&2; return 2; }
      echo "$p.package=$ANDROID_QUIC_EDGE_PACKAGE $p.numShards=$ANDROID_EDGE_SHARD_COUNT $p.shardIndex=${1#quic-edge-}" ;;
    quic | rest | rest-* | all) is_rest_shard "$1" || [ "$1" = quic ] || [ "$1" = rest ] || [ "$1" = all ] || { echo "unknown shard '$1'" >&2; return 2; } ;;
    *) echo "unknown shard '$1'" >&2; return 2 ;;
  esac
}

# The modules on stdin that shard $1 runs: a quiche shard the quiche module alone, `rest` every other, `all` every one.
modules_of_shard() {
  case "$1" in
    quic | quic-*) is_quic_shard "$1" || [ "$1" = quic ] || { echo "unknown shard '$1'" >&2; return 2; }
      grep -Fx "$ANDROID_QUIC_SHARD_MODULE" || true ;;
    rest) grep -Fxv "$ANDROID_QUIC_SHARD_MODULE" || true ;;
    rest-*) is_rest_shard "$1" || { echo "unknown shard '$1'" >&2; return 2; }
      local module
      while IFS= read -r module; do
        [ "$module" = "$ANDROID_QUIC_SHARD_MODULE" ] || [ "$(rest_shard_of_module "$module")" != "$1" ] || echo "$module"
      done ;;
    all) cat ;;
    *) echo "unknown shard '$1'" >&2; return 2 ;;
  esac
}

# The Gradle tasks shard $1 runs, one word each: its connected-test tasks, less the quiche module's for `rest`. The named parts of `rest`
# run the connected task of each of their modules; rest-other is the aggregate task less theirs and the quiche module's, so it is every other
# module's, those a later commit adds included.
shard_gradle_tasks() {
  local module
  case "$1" in
    quic | quic-*) is_quic_shard "$1" || [ "$1" = quic ] || { echo "unknown shard '$1'" >&2; return 2; }
      echo ":quic-quiche:connectedAndroidTest" ;;
    rest-http) for module in $ANDROID_REST_HTTP_MODULES; do echo ":${module}:connectedAndroidTest"; done ;;
    rest-wire) for module in $ANDROID_REST_WIRE_MODULES; do echo ":${module}:connectedAndroidTest"; done ;;
    rest-websocket) for module in $ANDROID_REST_WEBSOCKET_MODULES; do echo ":${module}:connectedAndroidTest"; done ;;
    rest-other)
      echo "connectedAndroidTest -x :quic-quiche:connectedAndroidTest -x :quic-quiche:connectedDebugAndroidTest"
      for module in $ANDROID_REST_HTTP_MODULES $ANDROID_REST_WIRE_MODULES $ANDROID_REST_WEBSOCKET_MODULES; do
        echo "-x :${module}:connectedAndroidTest -x :${module}:connectedDebugAndroidTest"
      done ;;
    rest) echo "connectedAndroidTest -x :quic-quiche:connectedAndroidTest -x :quic-quiche:connectedDebugAndroidTest" ;;
    all) echo "connectedAndroidTest :quic-quiche:connectedAndroidTest" ;;
    *) echo "unknown shard '$1'" >&2; return 2 ;;
  esac
}

# The journal's failed adb commands, less the two that end non-zero when nothing is wrong: the test
# engine's `test -d` probe for an additional-test-output directory that does not exist (exit 1), and a
# `logcat` capture the engine ends itself (exit 143, SIGTERM).
failed_adb_commands() {
  local journal="$1"
  grep -F ' FAILED ' "$journal" 2>/dev/null |
    grep -vE ' rc=1 .* shell test -d [^ ]*/additional_test_output( |$)| rc=143 .* adb -s [^ ]+ logcat ' || true
}
