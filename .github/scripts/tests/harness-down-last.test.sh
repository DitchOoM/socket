#!/usr/bin/env bash
#
# Every task that reaches the harness stack must be wired to it (dependsOn harnessUp, finalizedBy harnessDown).
# Run 49444767390 (alpha06): :tcp:testDebugUnitTest was not wired, so the other consumers' :harnessDown removed
# the stack under it and its real connect to the blackhole address got EHOSTUNREACH instead of a timeout.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../../.." && pwd)"
cd "$root" || exit 1

consumers=":tcp:jvmTest,:tcp:testDebugUnitTest,:tcp:jsNodeTest,:quic-quiche:jvmTest,:quic-quiche:testDebugUnitTest,:testsuite:jvmTest,:testsuite:testDebugUnitTest"
out="$(./gradlew --no-scan --dry-run -q --offline -I "$here/harness-down-last.init.gradle" -Dharness.consumers="$consumers" :help 2>&1)"
rc=$?
echo "$out" | grep 'HARNESS-ORDER' | sed 's/^/    /'
if [ "$rc" != 0 ]; then echo "FAIL: gradle exited $rc"; echo "$out" | tail -20 | sed 's/^/    /'; exit 1; fi
if [ "$(grep -c 'HARNESS-ORDER .* up=true down=true' <<<"$out")" != "$(tr ',' '\n' <<<"$consumers" | wc -l | tr -d ' ')" ]; then
  echo "FAIL: a harness consumer is missing its harnessUp / harnessDown edges"; exit 1
fi
echo "ok: every harness consumer is wired to harnessUp and harnessDown"
