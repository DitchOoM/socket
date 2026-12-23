#!/usr/bin/env bash
#
# :tcp's tests run their servers in `withServers { }` (TestUtils.kt), which ends them before the test does. A scope of a test's own that is
# only cancelled leaves sockets to be released later, and the native Linux runner counted one as open for it.
set -uo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"
cd "$root" || exit 1
# Scopes with an end of their own, by file: why each is not a test's server.
allowed='TestUtils.kt|TcpBidiStreamContractTests.kt|RollingDeployTests.kt|TcpOwnerTests.kt|harness/SilentPeer.kt|harness/NonDrainingPeer.kt|IoUringManagerTests.kt|AlpnTlsServer.linux.kt|SessionTlsServer.linux.kt'
#   TestUtils: withServers itself. TcpBidiStreamContract, SilentPeer, NonDrainingPeer: dispose() and close() join what they launched, and
#   readOutcome/writeOutcome let go of a call on purpose. RollingDeploy, TcpOwner: the owner under test ends it. IoUringManager: no socket.
#   Alpn/SessionTlsServer: plain sockets, which nothing counts.
found="$(grep -rnE '\bSupervisorJob\(\)' tcp/src/commonTest tcp/src/linuxTest --include='*.kt' | grep -vE "/($allowed):")"
rc=0
if [ -n "$found" ]; then echo "FAIL: a scope of a test's own; use withServers { } or say here why not"; echo "$found"; rc=1
else echo "ok: every test's servers end before the test does"; fi
for f in ${allowed//|/ }; do
  grep -rqE '\bSupervisorJob\(\)' tcp/src/commonTest tcp/src/linuxTest --include="${f##*/}" || { echo "FAIL: $f has no such scope any more; take it off the list"; rc=1; }
done
exit "$rc"
