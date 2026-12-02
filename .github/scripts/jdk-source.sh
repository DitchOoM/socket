#!/usr/bin/env bash
#
# Say which distribution supplied the JDK after the setup-jdk action's fallback chain, and fail
# when none did.
#
# WHY: actions/setup-java asks the distribution vendor's metadata API (Azul's for zulu) before it
# downloads anything. On 2026-12-02 that call timed out ("Request timeout: /metadata/v1/zulu/packages/...",
# run 46834558231) and took a job down for a reason unrelated to the code. The setup-jdk action therefore
# tries zulu, then temurin, then microsoft, each only when the one before failed. This script reads
# the three step outcomes (success | failure | skipped | cancelled) so the log names the source, a
# fallback is a visible warning rather than a silent swap, and "all three failed" is a hard error.
#
# Usage: jdk-source.sh <java-version> <zulu-outcome> <temurin-outcome> <microsoft-outcome>
set -euo pipefail

version="${1:?java-version}"
zulu="${2:-skipped}"
temurin="${3:-skipped}"
microsoft="${4:-skipped}"

if [ "$zulu" = success ]; then
  echo "JDK ${version//$'\n'/ } supplied by: zulu (primary)"
elif [ "$temurin" = success ]; then
  echo "::warning::JDK ${version//$'\n'/ } supplied by FALLBACK temurin; zulu setup failed (Azul metadata API unreachable?)"
elif [ "$microsoft" = success ]; then
  echo "::warning::JDK ${version//$'\n'/ } supplied by FALLBACK microsoft; zulu and temurin setup both failed"
else
  echo "::error::no JDK ${version//$'\n'/ } could be set up: zulu=$zulu temurin=$temurin microsoft=$microsoft"
  exit 1
fi
