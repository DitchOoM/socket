#!/usr/bin/env bash
#
# Run ./gradlew, retrying ONLY a transient repository failure.
#
# WHY this exists: build-linux jobs fetch from Maven Central whatever the restored `gradle-linux-`
# cache does not hold (native-deps-freshness.yaml's cache-warm job writes it with
# `resolveAllDependencies`; issue #427). Central answers such fetches with rate limiting or edge
# refusals: on 2026-08-20 every module answered 429 at once in "Publish Linux targets to Maven Local"
# (run 32406698331) and "QUIC quiche JVM (JNI)" (run 32411168329).
#
# Gradle does not retry a 429, so one rate-limit answer deletes a 40-minute job. This makes that
# answer survivable, the same way this lane already treats its other transient fetches (the
# sdkmanager license retry in build-linux.yaml, apt-install-cached, compose-up-retry.sh).
#
# It must never mask a real failure. The grep is anchored on Gradle's OWN "Could not GET/HEAD" /
# "Could not get resource" wording plus a rate-limit / unavailability / timeout code, or on a
# repository host plus a 403 or a name-resolution failure, so a compile error, a failing test or a
# publication problem matches nothing here and fails on the FIRST attempt with its output intact.
# tests/gradle-retry.test.sh replays real logs both ways.
#
# Deliberately NOT `set -e`: every failure below is handled explicitly, and errexit would abort at the
# first failing gradle run before the transient check could classify it. pipefail IS required — without
# it `gradlew | tee` reports tee's status and a real failure would read as success.
set -uo pipefail

attempts="${GRADLE_RETRY_ATTEMPTS:-3}"
# The Gradle to run: the wrapper by default. A job that runs the runner's own `gradle` (setup-gradle's, with
# no wrapper distribution to download) names it here, so its build is retried the same way.
gradle_command="${GRADLE_RETRY_COMMAND:-./gradlew}"
# X's last: BSD mktemp (macOS) only replaces trailing X's.
log="$(mktemp "${RUNNER_TEMP:-/tmp}/gradle-retry.log.XXXXXX")"
# Says in words when the machine runs out of memory: a runner that dies of it leaves only "exit code 143". On stderr:
# callers parse this script's stdout.
bash "$(dirname "$0")/memory-watch.sh" >&2 &
memory_watch=$!
trap 'kill "$memory_watch" 2>/dev/null; wait "$memory_watch" 2>/dev/null; rm -f "$log"' EXIT

# Rate limited (429), unavailable (502/503/504), or the connection died mid-fetch. All are answers
# about the SERVER's availability, none is an answer about this commit.
transient='Could not (GET|HEAD|get resource).*(429|502|503|504|Too Many Requests|Read timed out|Connection reset|Connection timed out)'
# Maven Central answering 403 for artifacts it serves publicly: its edge refusing this runner, not a
# missing or private artifact (run 36266351401: three KSP artifacts, 403 on every request at once).
# Central's hosts only — a 403 from any other repository is a real answer and fails first time.
# compute-version.yaml treats Central's 403 the same way.
transient+="|Could not (GET|HEAD) 'https://(repo\.maven\.apache\.org|repo1\.maven\.org)/[^']*'\. Received status code 403 from server"
# The runner could not resolve a repository host's name (run 36274263792: "repo.maven.apache.org:
# nodename nor servname provided, or not known" on macOS). Anchored on the hosts settings.gradle.kts
# resolves from, so a test asserting on a DNS failure of its own host never matches.
repo_hosts='(repo\.maven\.apache\.org|repo1\.maven\.org|plugins\.gradle\.org|plugins-artifacts\.gradle\.org|dl\.google\.com|maven\.google\.com)'
transient+="|> ${repo_hosts}: (nodename nor servname provided, or not known|Temporary failure in name resolution|Name or service not known)"
transient+="|UnknownHostException: ${repo_hosts}"
# Gradle could not reach a repository at all ("Got socket exception during request" then "No route to host";
# run 47905181593, dl.google.com from a macOS runner). Gradle's own wording for a failed repository fetch, so
# a test's own socket error never matches.
transient+="|Got socket exception during request"
# The server hung up in the middle of the TLS handshake ("The server may not support the client's requested TLS protocol
# versions" then "Remote host terminated the handshake"; run 51545221725, Maven Central from a Linux runner). Gradle's
# wording for a repository fetch: the second line alone could be a TLS test's.
transient+="|The server may not support the client's requested TLS protocol versions"
# A plugin the settings/build script asks for that no plugin repository could serve. Gradle words it
# on two lines and never says why ("Plugin [id: 'com.gradle.develocity', version: '4.3'] was not
# found ..." then "- Plugin Repositories (could not resolve plugin artifact '<group>:<name>:<version>')"),
# with no host or HTTP status unless run with --info. A job whose Gradle cache holds no plugin jars
# fetches them from the portal on every run, so a portal timeout lands here. Retried, and the portal
# is probed so the failure names its status.
plugin_failure="Plugin Repositories \(could not resolve plugin artifact '"
transient+="|${plugin_failure}"
# A repository that served a module's metadata and then says its jar is not there ("Could not find kotlinx-coroutines-core-jvm-1.8.0.jar
# (org.jetbrains.kotlinx:...)", run 51500283284, the plugin portal, minutes after it lost whole plugins). A version that does not exist is
# worded without a file name ("Could not find group:name:1.2.") and fails first time. Gradle keeps such a "not there" for a day, so this
# one retry refreshes dependencies.
jar_missing="Could not find [^ ]+\.jar \([^ ]+:[^ ]+:[^ ]+\)\."
transient+="|${jar_missing}"
# The same denial of a whole module ("Could not find org.jetbrains.kotlin:kotlin-stdlib:2.4.21.") reads like a version that does not
# exist, and is believed on a first attempt. Not after this job saw a repository deny a jar it had listed itself: that retry
# refreshes dependencies, so it asks for every module again, and the same faulty edge then denied kotlin-stdlib (job 164220091613).
module_missing="Could not find [^ :]+:[^ :]+:[^ :]+\.\$"
seen_denied=no
# Prints what the plugin portal answers for each plugin marker the failed build could not resolve:
# status, remote address and timings, or curl's own error (timeout, DNS, TLS). Failure path only.
# The portal answers 303 and sends Gradle on to Maven Central, which is where a refusal (403, 429) happens, and
# Gradle's own message names no status; so the probe follows the redirect and reports the final host's answer.
# GRADLE_RETRY_PROBE swaps curl out for tests/gradle-retry.test.sh.
# Both the marker's POM and its jar are probed: with the POM cached, the jar (which exists nowhere, so
# Gradle keeps only a 24-hour "not found" for it) is the request Gradle makes.
probe_plugin_portal() {
  local group name version url extension
  sed -n "s/.*could not resolve plugin artifact '\([^']*\)'.*/\1/p" "$log" | sort -u |
    while IFS=: read -r group name version; do
      for extension in pom jar; do
        url="https://plugins.gradle.org/m2/${group//.//}/${name}/${version}/${name}-${version}.${extension}"
        echo "::warning::plugin portal probe for ${group}:${name}:${version}: GET ${url}"
        ${GRADLE_RETRY_PROBE:-curl} -sSL -o /dev/null --max-time 20 \
          -w 'status=%{http_code} final=%{url_effective} redirects=%{num_redirects} remote_ip=%{remote_ip} connect=%{time_connect}s total=%{time_total}s\n' "$url" 2>&1 ||
          echo "::warning::plugin portal probe failed (exit $?)"
      done
    done
}
# Gradle's own race while it configures: two threads isolate the parameters of the Kotlin incremental-compilation
# build service at once and one dies with a ConcurrentModificationException, before any of our code compiles
# (docs job, 2026-12-17: ":outcome:compileKotlinJs ... Could not isolate value ...IncrementalModuleInfoBuildService").
# Gradle words it on two lines; the exception must be the cause printed directly beneath "Could not isolate value".
# A ConcurrentModificationException anywhere else (a test, our code) matches nothing here.
isolate_race() {
  awk '/Could not isolate value/ { isolating = 1; next }
       isolating && /^[[:space:]]*> java\.util\.ConcurrentModificationException/ { found = 1; exit }
       { isolating = 0 }
       END { exit !found }' "$1"
}
backoff_unit="${GRADLE_RETRY_BACKOFF_SECONDS:-30}"
# Gradle words the server's answer either on the request's own line ("Could not HEAD '…'. Received
# status code 403 …") or, for an artifact download, on the line beneath it ("> Received status code 403
# from server: Forbidden", job 110651316487). Fold the second form onto its request line so one
# line-anchored pattern judges both.
fold_status_lines() {
  awk '/^[[:space:]]*> Received status code / { sub(/^[[:space:]]*> /, ""); line = line " " $0; next }
       { if (NR > 1) print line; line = $0 }
       END { if (NR > 0) print line }' "$1"
}

# A retry after an unresolved plugin runs with --stacktrace, where Gradle puts the cause when it reports
# one. It does not refresh dependencies: Gradle does not cache a failed request, so the retry re-asks for
# it anyway, and --refresh-dependencies re-asks for every cached module as well (about 90x the requests
# to configure this build, half of them forwarded to Maven Central).
# `${extra[@]+...}` keeps bash 3.2 (macOS) happy under `set -u` while the array is empty.
extra=()
# Lists what the Gradle cache holds for each plugin the failed build could not resolve, so a cached
# answer is visible in the log instead of inferred. Failure path only.
show_cached_plugin_entries() {
  local group name version dir
  sed -n "s/.*could not resolve plugin artifact '\([^']*\)'.*/\1/p" "$log" | sort -u |
    while IFS=: read -r group name version; do
      for dir in "${GRADLE_USER_HOME:-$HOME/.gradle}"/caches/modules-2/metadata-*/descriptors/"$group"/"$name"/"$version"; do
        [ -d "$dir" ] || continue
        echo "::warning::cached resolution of ${group}:${name}:${version}: $(find "$dir" -type f -exec ls -l {} + 2>&1 | tr '\n' ';')"
      done
    done
}

for i in $(seq 1 "$attempts"); do
  if "$gradle_command" "$@" ${extra[@]+"${extra[@]}"} 2>&1 | tee "$log"; then
    exit 0
  fi
  # Folded once: piping into `grep -q` under pipefail fails the pipeline when grep exits before awk
  # finishes writing, which would read a transient failure as non-transient.
  folded="$(fold_status_lines "$log")"
  if [ "$seen_denied" = yes ] && grep -qE "$module_missing" <<<"$folded"; then
    echo "::warning::a repository that denied a jar it lists now denies a whole module: asked again"
  elif ! grep -qE "$transient" <<<"$folded" && ! isolate_race "$log"; then
    echo "::error::gradle failed for a non-transient reason — not retrying. See the output above."
    exit 1
  fi
  if grep -qE "$plugin_failure" <<<"$folded"; then
    probe_plugin_portal
    show_cached_plugin_entries
    extra=(--stacktrace)
  fi
  if grep -qE "$jar_missing" <<<"$folded"; then
    [ "$seen_denied" = yes ] || extra+=(--refresh-dependencies)
    seen_denied=yes
  fi
  if [ "$i" -lt "$attempts" ]; then
    backoff=$((i * backoff_unit))
    echo "::warning::gradle hit a transient repository failure (attempt $i/$attempts); retrying in ${backoff}s. See issue #427 for why this job talks to Maven Central at all."
    sleep "$backoff"
  fi
done

echo "::error::gradle still failing on a transient repository error after $attempts attempts"
exit 1
