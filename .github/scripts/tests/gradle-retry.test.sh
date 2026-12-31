#!/usr/bin/env bash
#
# Tests for gradle-retry.sh, driven by a fake ./gradlew replaying real failure text.
#
# A Central 403 or 429 is retried; a 403 from any other host and a genuine build failure fail on the
# FIRST attempt with their output intact.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
script="$here/../gradle-retry.sh"
pass=0
fail=0

indent() { while IFS= read -r line; do printf '    %s\n' "$line"; done <<<"$1"; }

check() { # <name> <expected-exit> <expected-attempts> <actual-exit> <actual-attempts> <output> <must-contain>
  local name="$1" want="$2" want_n="$3" got="$4" got_n="$5" out="$6" needle="$7"
  if [ "$want" != "$got" ] || [ "$want_n" != "$got_n" ]; then
    echo "FAIL: $name — expected exit $want after $want_n attempt(s), got exit $got after $got_n"
    indent "$out"; fail=$((fail + 1)); return
  fi
  if ! grep -qF "$needle" <<<"$out"; then
    echo "FAIL: $name — output missing '$needle'"; indent "$out"; fail=$((fail + 1)); return
  fi
  echo "ok: $name"; pass=$((pass + 1))
}

run() { # <failure-text-file> <attempts-that-fail> -> sets OUT/RC/N
  local text="$1" failing="$2"
  local tmp; tmp="$(mktemp -d)"
  cat >"$tmp/gradlew" <<EOF
#!/usr/bin/env bash
n=\$(cat "$tmp/n" 2>/dev/null || echo 0); n=\$((n + 1)); echo "\$n" >"$tmp/n"
if [ "\$n" -le $failing ]; then cat "$text"; exit 1; fi
echo "BUILD SUCCESSFUL"
EOF
  chmod +x "$tmp/gradlew"
  OUT="$(cd "$tmp" && RUNNER_TEMP="$tmp" GRADLE_RETRY_BACKOFF_SECONDS=0 bash "$script" help 2>&1)"
  RC=$?
  N="$(cat "$tmp/n")"
  rm -rf "$tmp"
}

fixtures="$(mktemp -d)"
trap 'rm -rf "$fixtures"' EXIT

# Verbatim from run 36266351401 (job 108472720292), timestamps stripped.
cat >"$fixtures/central-403" <<'EOF'
* What went wrong:
Execution failed for task ':http3:kspCommonMainKotlinMetadata' (registered by plugin 'org.jetbrains.kotlin.multiplatform').
> Could not resolve all files for configuration ':http3:detachedConfiguration23'.
   > Could not resolve com.google.devtools.ksp:symbol-processing-common-deps:2.3.9.
     Required by:
         project ':http3'
      > Could not resolve com.google.devtools.ksp:symbol-processing-common-deps:2.3.9.
         > Could not get resource 'https://repo.maven.apache.org/maven2/com/google/devtools/ksp/symbol-processing-common-deps/2.3.9/symbol-processing-common-deps-2.3.9.pom'.
            > Could not HEAD 'https://repo.maven.apache.org/maven2/com/google/devtools/ksp/symbol-processing-common-deps/2.3.9/symbol-processing-common-deps-2.3.9.pom'. Received status code 403 from server: Forbidden
   > Could not resolve org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.10.2.
     Required by:
         project ':http3'
      > Could not resolve org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.10.2.
         > Could not get resource 'https://repo.maven.apache.org/maven2/org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/1.10.2/kotlinx-coroutines-core-jvm-1.10.2.pom'.
            > Could not GET 'https://repo.maven.apache.org/maven2/org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/1.10.2/kotlinx-coroutines-core-jvm-1.10.2.pom'. Received status code 403 from server: Forbidden
BUILD FAILED in 4m 6s
EOF

# The same failure from a repository that is not Central: a real answer.
sed 's#https://repo\.maven\.apache\.org/maven2#https://maven.pkg.github.com/o/r#g' \
  "$fixtures/central-403" >"$fixtures/other-403"

# Verbatim from run 47905181593 (job 146927886356), timestamps stripped: no route to dl.google.com.
cat >"$fixtures/no-route" <<'EOF'
A problem occurred configuring project ':http-json'.
> Could not resolve all artifacts for configuration 'classpath'.
   > Could not resolve org.jetbrains.kotlin:kotlin-serialization:2.4.21.
      > Could not resolve org.jetbrains.kotlin:kotlin-serialization:2.4.21.
         > Could not get resource 'https://dl.google.com/dl/android/maven2/org/jetbrains/kotlin/kotlin-serialization/2.4.21/kotlin-serialization-2.4.21.pom'.
            > Could not GET 'https://dl.google.com/dl/android/maven2/org/jetbrains/kotlin/kotlin-serialization/2.4.21/kotlin-serialization-2.4.21.pom'.
               > Got socket exception during request. It might be caused by SSL misconfiguration
                  > No route to host
BUILD FAILED in 45s
EOF

# Verbatim from run 51545221725 (job 159303863971), timestamps stripped: Maven Central hung up in the TLS handshake.
cat >"$fixtures/handshake-cut" <<'EOF'
Execution failed for task ':quic-quiche:kspDebugKotlinAndroid' (registered in build file 'quic-quiche/build.gradle.kts').
> Could not resolve all files for configuration ':quic-quiche:detachedConfiguration18'.
   > Could not resolve com.google.devtools.ksp:symbol-processing-api:2.3.13.
      > Repository MavenRepo is disabled due to earlier error below:
         > Could not resolve org.jetbrains.kotlinx:kotlinx-coroutines-core-js:1.11.0.
            > Could not get resource 'https://repo.maven.apache.org/maven2/org/jetbrains/kotlinx/kotlinx-coroutines-core-js/1.11.0/kotlinx-coroutines-core-js-1.11.0.pom'.
               > Could not GET 'https://repo.maven.apache.org/maven2/org/jetbrains/kotlinx/kotlinx-coroutines-core-js/1.11.0/kotlinx-coroutines-core-js-1.11.0.pom'.
                  > The server may not support the client's requested TLS protocol versions: (TLSv1.2, TLSv1.3). You may need to configure the client to allow other protocols to be used.
                     > Remote host terminated the handshake
BUILD FAILED in 4m 10s
EOF
# A TLS test of ours with the same cause under its own failure: a real red.
cat >"$fixtures/handshake-cut-in-a-test" <<'EOF'
TlsErrorTests[jvm] > aServerThatHangsUp[jvm] FAILED
    javax.net.ssl.SSLHandshakeException: Remote host terminated the handshake
EOF

cat >"$fixtures/jar-missing" <<'EOF'
FAILURE: Build failed with an exception.
* What went wrong:
Error resolving plugin [id: 'org.gradle.toolchains.foojay-resolver-convention', version: '1.0.0', artifact: 'org.gradle.toolchains:foojay-resolver:1.0.0']
> A problem occurred configuring project ':conventions'.
   > Could not resolve all artifacts for configuration 'classpath'.
      > Could not find kotlinx-coroutines-core-jvm-1.8.0.jar (org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.8.0).
        Searched in the following locations:
            https://plugins.gradle.org/m2/org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/1.8.0/kotlinx-coroutines-core-jvm-1.8.0.jar
EOF
cat >"$fixtures/version-missing" <<'EOF'
FAILURE: Build failed with an exception.
* What went wrong:
> Could not find org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.8.99.
  Searched in the following locations:
    - https://repo.maven.apache.org/maven2/org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/1.8.99/kotlinx-coroutines-core-jvm-1.8.99.pom
EOF
cat >"$fixtures/central-429" <<'EOF'
            > Could not HEAD 'https://repo.maven.apache.org/maven2/org/jetbrains/kotlin/kotlin-stdlib/2.4.0/kotlin-stdlib-2.4.0.pom'. Received status code 429 from server: Too Many Requests
EOF

# Verbatim from run 36274263792 (job 108494179660), timestamps stripped: a macOS DNS failure.
cat >"$fixtures/central-dns-macos" <<'EOF'
* What went wrong:
Execution failed for task ':network-monitor:cinteropNetworkHelpersWatchosSimulatorArm64'.
> Could not resolve all files for configuration ':network-monitor:watchosSimulatorArm64CInterop'.
   > Could not download atomicfu-watchosSimulatorArm64Main-0.32.1.klib (org.jetbrains.kotlinx:atomicfu-watchossimulatorarm64:0.32.1)
      > Could not get resource 'https://repo.maven.apache.org/maven2/org/jetbrains/kotlinx/atomicfu-watchossimulatorarm64/0.32.1/atomicfu-watchossimulatorarm64-0.32.1.klib'.
         > Could not GET 'https://repo.maven.apache.org/maven2/org/jetbrains/kotlinx/atomicfu-watchossimulatorarm64/0.32.1/atomicfu-watchossimulatorarm64-0.32.1.klib'.
            > repo.maven.apache.org: nodename nor servname provided, or not known
BUILD FAILED in 7m 22s
EOF

# The same failure as glibc words it, for the plugin portal.
sed -e 's#repo\.maven\.apache\.org: nodename nor servname provided, or not known#plugins.gradle.org: Temporary failure in name resolution#' \
  "$fixtures/central-dns-macos" >"$fixtures/portal-dns-linux"

# A test asserting on a DNS failure of its own host, failing: a real answer.
cat >"$fixtures/test-dns-failure" <<'EOF'
com.ditchoom.tcp.ExceptionIntegrationTests > dnsFailure_producesSocketUnknownHostException FAILED
    java.net.UnknownHostException: this-host-does-not-exist.invalid: nodename nor servname provided, or not known
FAILURE: Build failed with an exception.
* What went wrong:
Execution failed for task ':jvmTest'.
> There were failing tests.
EOF

# Verbatim from job 110651316487 (Gradle 9.8.0, validate-artifacts), timestamps stripped: an artifact
# download whose 403 Gradle prints on the line BELOW its request.
cat >"$fixtures/central-403-split" <<'EOF'
FAILURE: Build failed with an exception.

* What went wrong:
A problem occurred configuring root project 'validate-resolution'.
> Could not resolve all artifacts for configuration 'classpath'.
   > Could not download kotlinx-coroutines-core-jvm-1.8.0.jar (org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.8.0)
      > Could not get resource 'https://plugins.gradle.org/m2/org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/1.8.0/kotlinx-coroutines-core-jvm-1.8.0.jar'.
         > Could not HEAD 'https://repo.maven.apache.org/maven2/org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/1.8.0/kotlinx-coroutines-core-jvm-1.8.0.jar'.
            > Received status code 403 from server: Forbidden
   > Could not download error_prone_annotations-2.27.0.jar (com.google.errorprone:error_prone_annotations:2.27.0)
      > Could not get resource 'https://plugins.gradle.org/m2/com/google/errorprone/error_prone_annotations/2.27.0/error_prone_annotations-2.27.0.jar'.
         > Could not GET 'https://repo.maven.apache.org/maven2/com/google/errorprone/error_prone_annotations/2.27.0/error_prone_annotations-2.27.0.jar'.
            > Received status code 403 from server: Forbidden
EOF

# The same split form from a repository that is not Central: a real answer.
sed 's#https://repo\.maven\.apache\.org/maven2#https://maven.pkg.github.com/o/r#g' \
  "$fixtures/central-403-split" >"$fixtures/other-403-split"

# Verbatim from run 36266351401 (job 108472720254): a genuine test failure.
cat >"$fixtures/test-failure" <<'EOF'
14 tests completed, 1 failed
FAILURE: Build failed with an exception.
* What went wrong:
Execution failed for task ':webtransport:wasmJsBrowserTest'.
> There were failing tests. See the report at: file:///home/runner/work/socket/socket/webtransport/build/reports/tests/wasmJsBrowserTest/index.html
BUILD FAILED in 40s
EOF

run "$fixtures/central-403" 1
check "a Central 403 that clears is retried to success" 0 2 "$RC" "$N" "$OUT" "transient repository failure"

run "$fixtures/central-403" 99
check "a Central 403 that never clears exhausts the attempts" 1 3 "$RC" "$N" "$OUT" "after 3 attempts"

run "$fixtures/central-429" 1
check "a Central 429 on a HEAD is retried" 0 2 "$RC" "$N" "$OUT" "transient repository failure"

run "$fixtures/no-route" 1
check "a repository the runner has no route to is retried" 0 2 "$RC" "$N" "$OUT" "transient repository failure"

run "$fixtures/handshake-cut" 1
check "a repository that hangs up in the TLS handshake is retried" 0 2 "$RC" "$N" "$OUT" "transient repository failure"

run "$fixtures/handshake-cut-in-a-test" 1
check "a TLS test's own cut handshake is not retried" 1 1 "$RC" "$N" "$OUT" "non-transient"

run "$fixtures/other-403" 1
check "a 403 from another repository is not retried" 1 1 "$RC" "$N" "$OUT" "non-transient"

run "$fixtures/test-failure" 1
check "a failing test is not retried and keeps its output" 1 1 "$RC" "$N" "$OUT" "There were failing tests"

run "$fixtures/central-403-split" 1
check "a Central 403 printed beneath its request is retried" 0 2 "$RC" "$N" "$OUT" "transient repository failure"

run "$fixtures/other-403-split" 1
check "a split-form 403 from another repository is not retried" 1 1 "$RC" "$N" "$OUT" "non-transient"

run "$fixtures/central-dns-macos" 1
check "a Central name-resolution failure (macOS) is retried" 0 2 "$RC" "$N" "$OUT" "transient repository failure"

run "$fixtures/portal-dns-linux" 1
check "a plugin-portal name-resolution failure (glibc) is retried" 0 2 "$RC" "$N" "$OUT" "transient repository failure"

run "$fixtures/test-dns-failure" 1
check "a failing DNS test on its own host is not retried" 1 1 "$RC" "$N" "$OUT" "non-transient"

# Verbatim from job 129567576890 (run 42736681620, 2026-11-10), timestamps stripped: the settings
# plugin could not be fetched.
cat >"$fixtures/plugin-unresolved" <<'EOF'
FAILURE: Build failed with an exception.

* Where:
Settings file '/home/runner/work/socket/socket/settings.gradle.kts' line: 59

* What went wrong:
Plugin [id: 'com.gradle.develocity', version: '4.3'] was not found in any of the following sources:

- Gradle Core Plugins (plugin is not in 'org.gradle' namespace)
- Included Builds (No included builds contain this plugin)
- Plugin Repositories (could not resolve plugin artifact 'com.gradle.develocity:com.gradle.develocity.gradle.plugin:4.3')
  Searched in the following repositories:
    MavenLocal(file:/home/runner/.m2/repository)
    Google
    Gradle Central Plugin Repository
    MavenRepo
EOF
probe="$fixtures/probe"
cat >"$probe" <<'EOF'
#!/usr/bin/env bash
echo "PROBED ${@: -1}"
echo "FLAGS $*"
EOF
chmod +x "$probe"
export GRADLE_RETRY_PROBE="$probe"
run "$fixtures/plugin-unresolved" 1
check "an unresolved settings plugin is retried" 0 2 "$RC" "$N" "$OUT" "transient repository failure"
check "an unresolved settings plugin probes its portal marker" 0 2 "$RC" "$N" "$OUT" "PROBED https://plugins.gradle.org/m2/com/gradle/develocity/com.gradle.develocity.gradle.plugin/4.3/com.gradle.develocity.gradle.plugin-4.3.pom"
check "the probe follows the portal's redirect to the host that answers" 0 2 "$RC" "$N" "$OUT" "FLAGS -sSL"
# A cached marker's metadata needs no request; its jar (which exists nowhere) is what Gradle asks for again.
check "an unresolved plugin probes its marker jar too" 0 2 "$RC" "$N" "$OUT" "PROBED https://plugins.gradle.org/m2/com/gradle/develocity/com.gradle.develocity.gradle.plugin/4.3/com.gradle.develocity.gradle.plugin-4.3.jar"
unset GRADLE_RETRY_PROBE

# The retry after an unresolved plugin asks Gradle for the stack trace, which carries the cause.
tmp="$(mktemp -d)"
cat >"$tmp/gradlew" <<EOF
#!/usr/bin/env bash
n=\$(cat "$tmp/n" 2>/dev/null || echo 0); n=\$((n + 1)); echo "\$n" >"$tmp/n"
echo "ARGS: \$*"
if [ "\$n" -le 1 ]; then cat "$fixtures/plugin-unresolved"; exit 1; fi
echo "BUILD SUCCESSFUL"
EOF
chmod +x "$tmp/gradlew"
OUT="$(cd "$tmp" && RUNNER_TEMP="$tmp" GRADLE_RETRY_BACKOFF_SECONDS=0 GRADLE_RETRY_PROBE=true bash "$script" help 2>&1)"
RC=$?; N="$(cat "$tmp/n")"; rm -rf "$tmp"
check "the retry after an unresolved plugin runs with --stacktrace" 0 2 "$RC" "$N" "$OUT" "ARGS: help --stacktrace"

# No attempt refreshes dependencies: Gradle does not cache a failed request, so a retry re-asks
# the repository anyway, and --refresh-dependencies would re-ask for every cached module too (619
# requests instead of 7 to configure this build, 306 of them forwarded to Maven Central).
run_args() { # <failure-text-file> -> OUT/RC/N; the fake gradle prints its arguments each run
  local text="$1" tmp; tmp="$(mktemp -d)"
  cat >"$tmp/gradlew" <<EOF2
#!/usr/bin/env bash
n=\$(cat "$tmp/n" 2>/dev/null || echo 0); n=\$((n + 1)); echo "\$n" >"$tmp/n"
echo "GRADLE-ARGS[\$n]: \$*"
if [ "\$n" -le 1 ]; then cat "$text"; exit 1; fi
echo "BUILD SUCCESSFUL"
EOF2
  chmod +x "$tmp/gradlew"
  OUT="$(cd "$tmp" && RUNNER_TEMP="$tmp" GRADLE_RETRY_BACKOFF_SECONDS=0 GRADLE_RETRY_PROBE=true bash "$script" help 2>&1)"
  RC=$?; N="$(cat "$tmp/n")"; rm -rf "$tmp"
}
run_args "$fixtures/plugin-unresolved"
check "the retry after a plugin failure adds only --stacktrace" 0 2 "$RC" "$N" "$OUT" "GRADLE-ARGS[2]: help --stacktrace"
if grep -qF -- "--refresh-dependencies" <<<"$OUT"; then echo "FAIL: an attempt refreshed dependencies"; indent "$OUT"; fail=$((fail + 1)); else echo "ok: no attempt refreshes dependencies"; pass=$((pass + 1)); fi

run_args "$fixtures/jar-missing"
check "a jar its repository denies after serving the metadata is retried, past Gradle's memory of it" 0 2 "$RC" "$N" "$OUT" "GRADLE-ARGS[2]: help --refresh-dependencies"
run "$fixtures/version-missing" 1
check "a version that does not exist is not retried" 1 1 "$RC" "$N" "$OUT" "non-transient"

# A transient failure whose log is far larger than a pipe buffer still classifies as transient: the
# match sits on the first line, so a reader that stops there must not turn the rest into a failure.
{ cat "$fixtures/central-429"; yes 'filler line that only makes the log big' | head -n 20000; } >"$fixtures/big-429"
run "$fixtures/big-429" 1
check "a transient failure in a large log is retried" 0 2 "$RC" "$N" "$OUT" "transient repository failure"

# Verbatim from the docs job (run 154192089538, 2026-12-17), timestamps stripped: Gradle's own configuration race, before
# any of our code compiled.
cat >"$fixtures/isolate-race" <<'EOF'
FAILURE: Build failed with an exception.

* What went wrong:
Execution failed for task ':outcome:compileKotlinJs' (registered in build file 'outcome/build.gradle.kts').
> Failed to query the value of task ':outcome:compileKotlinJs' property 'incrementalModuleInfoProvider'.
   > Could not isolate value org.jetbrains.kotlin.gradle.incremental.IncrementalModuleInfoBuildService$Parameters_Decorated@76bb62db of type IncrementalModuleInfoBuildService.Parameters
      > java.util.ConcurrentModificationException (no error message)

* Try:
> Run with --stacktrace option to get the stack trace.
BUILD FAILED in 5m 56s
EOF
run "$fixtures/isolate-race" 1
check "Gradle's isolate-value ConcurrentModificationException is retried" 0 2 "$RC" "$N" "$OUT" "transient repository failure"

# A ConcurrentModificationException that is not Gradle isolating a value (a failing test, our own code) is a real failure.
cat >"$fixtures/cme-in-test" <<'EOF'
* What went wrong:
Execution failed for task ':tcp:jvmTest'.
> There were failing tests. See the report at: file:///build/reports/tests/jvmTest/index.html
com.ditchoom.tcp.SomeTests > aTest FAILED
    java.util.ConcurrentModificationException
BUILD FAILED in 40s
EOF
run "$fixtures/cme-in-test" 1
check "a ConcurrentModificationException in a test is not retried" 1 1 "$RC" "$N" "$OUT" "non-transient"

# Could not isolate a value for another reason is not this race either.
cat >"$fixtures/isolate-other" <<'EOF'
* What went wrong:
> Could not isolate value Foo$Parameters_Decorated@1 of type Foo.Parameters
   > java.lang.IllegalStateException: no value
BUILD FAILED in 4s
EOF
run "$fixtures/isolate-other" 1
check "an isolate-value failure with another cause is not retried" 1 1 "$RC" "$N" "$OUT" "non-transient"

# Verbatim from job 164220091613 (shortened): the jar denied first, then, dependencies refreshed, a module every build here uses.
cat >"$fixtures/module-missing" <<'EOF'
* What went wrong:
Error resolving plugin [id: 'org.gradle.toolchains.foojay-resolver-convention', version: '1.0.0', artifact: 'org.gradle.toolchains:foojay-resolver:1.0.0']
> A problem occurred configuring project ':conventions'.
   > Could not resolve all artifacts for configuration 'classpath'.
      > Could not find org.jetbrains.kotlin:kotlin-stdlib:2.4.21.
        Searched in the following locations:
          - https://plugins.gradle.org/m2/org/jetbrains/kotlin/kotlin-stdlib/2.4.21/kotlin-stdlib-2.4.21.pom
          - https://repo.maven.apache.org/maven2/org/jetbrains/kotlin/kotlin-stdlib/2.4.21/kotlin-stdlib-2.4.21.pom
BUILD FAILED in 1s
EOF
run "$fixtures/module-missing" 1
check "a module that is not there on a first attempt is a real failure" 1 1 "$RC" "$N" "$OUT" "non-transient"

in_turn() { # <failure text of attempt 1> <of attempt 2>, then success -> sets OUT/RC/N
  local tmp; tmp="$(mktemp -d)"
  cp "$1" "$tmp/1.txt"; cp "$2" "$tmp/2.txt"
  cat >"$tmp/gradlew" <<EOF
#!/usr/bin/env bash
n=\$(cat "$tmp/n" 2>/dev/null || echo 0); n=\$((n + 1)); echo "\$n" >"$tmp/n"
if [ -f "$tmp/\$n.txt" ]; then cat "$tmp/\$n.txt"; exit 1; fi
echo "BUILD SUCCESSFUL"
EOF
  chmod +x "$tmp/gradlew"
  OUT="$(cd "$tmp" && RUNNER_TEMP="$tmp" GRADLE_RETRY_BACKOFF_SECONDS=0 bash "$script" help 2>&1)"
  RC=$?
  N="$(cat "$tmp/n")"
  rm -rf "$tmp"
}
in_turn "$fixtures/jar-missing" "$fixtures/module-missing"
check "a module denied after a jar was denied is asked for again" 0 3 "$RC" "$N" "$OUT" "denies a whole module"
cat >"$fixtures/compile-error" <<'EOF'
e: file:///w/A.kt:1:1 Unresolved reference 'x'.
BUILD FAILED in 9s
EOF
in_turn "$fixtures/jar-missing" "$fixtures/compile-error"
check "a compile error after a denied jar is a real failure" 1 2 "$RC" "$N" "$OUT" "non-transient"

echo "---"
echo "$pass passed, $fail failed"
[ "$fail" -eq 0 ]
