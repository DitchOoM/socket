#!/usr/bin/env bash
#
# Every task that reaches the harness stack must be wired to it (dependsOn harnessUp, finalizedBy harnessDown).
# Run 49444767390 (alpha06): :tcp:testDebugUnitTest was not wired, so the other consumers' :harnessDown removed
# the stack under it and its real connect to the blackhole address got EHOSTUNREACH instead of a timeout.
#
# Read from the build file, not from a Gradle run: this job has no Gradle cache and no route to the plugin portal,
# and evaluating the build needs every plugin (foojay, Kotlin, AGP) resolved (run 49453471848 failed there).
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../../.." && pwd)"
file="$root/build.gradle.kts"
fail=0
bad() { echo "FAIL: $*"; fail=1; }

# The one helper gives a consumer both edges.
helper="$(awk '/^fun harnessConsumer\(/,/^}/' "$file")"
[ -n "$helper" ] || bad "fun harnessConsumer is gone from build.gradle.kts"
grep -q 'dependsOn(harnessUp)' <<<"$helper" || bad "harnessConsumer no longer depends on harnessUp"
grep -q 'finalizedBy(harnessDown)' <<<"$helper" || bad "harnessConsumer no longer is finalized by harnessDown"

# No task outside the helper takes one edge without the other.
[ "$(grep -c 'dependsOn(harnessUp)' "$file")" = "$(grep -c 'finalizedBy(harnessDown)' "$file")" ] \
  || bad "dependsOn(harnessUp) and finalizedBy(harnessDown) appear a different number of times"

tasks_line="$(grep -E '^val harnessTestTasks = listOf\(' "$file")"
for t in jvmTest jsNodeTest testDebugUnitTest; do
  grep -q "\"$t\"" <<<"$tasks_line" || bad "harnessTestTasks lacks $t"
done
for p in :tcp :quic-quiche :testsuite; do
  grep -qE "^harnessConsumer\(project\(\"$p\"\), harnessTestTasks" "$file" || bad "$p is not registered with harnessTestTasks"
done
grep -E '^harnessConsumer\(project\(":quic-quiche"\)' "$file" | grep -q 'excluding = setOf("jsNodeTest")' \
  || bad ":quic-quiche must exclude only jsNodeTest (no QUIC engine on JS)"

[ "$fail" = 0 ] || exit 1
echo "ok: every harness consumer (incl. :tcp and :quic-quiche testDebugUnitTest) is wired to harnessUp and harnessDown"
