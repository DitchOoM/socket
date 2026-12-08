#!/usr/bin/env bash
#
# Waits until this workflow run holds the named artifact. Used by .github/actions/await-artifact.
#
# Usage: await-artifact.sh <artifact name> <producing job name, or a unique part of it> <timeout minutes> [<poll seconds>]
# Needs GH_TOKEN (actions: read) and the Actions environment (GITHUB_REPOSITORY, GITHUB_RUN_ID).
#
# Each poll is one API request, and every fourth adds a jobs listing. The run's token shares one budget per
# repository (1,000 requests an hour), so a caller with many waiting jobs polls less often (default 30 s).
#
# Fails at once when the producing job ended without the artifact, and after the timeout. A listing the API fails to
# answer (a 5xx, a rate limit) says nothing: gh prints the error body on stdout, so only a request that succeeded is read.
#
# An artifact counts once its upload is finalized, which is when it gets its digest: the listing shows it as soon as
# the upload starts, and a download in that window answers "Artifact not found".
#
# AWAIT_TIMEOUT_SECONDS overrides the timeout in minutes (an optional wait is short).
# AWAIT_OPTIONAL=1: the artifact is a shortcut, not an input. Nothing it ends with is an error (a timeout, or a producer that ended
# without it, is a plain line and exit 0), the producer's state is read on every poll so a failed one is seen at once, and the
# outcome is written to $GITHUB_OUTPUT as `found=true|false` for the caller to branch on.
set -euo pipefail

NAME="${1:?usage: await-artifact.sh <name> <producer> <timeout-minutes>}"
PRODUCER="${2:?usage: await-artifact.sh <name> <producer> <timeout-minutes>}"
TIMEOUT_MIN="${3:?usage: await-artifact.sh <name> <producer> <timeout-minutes>}"
POLL_SECONDS="${4:-30}"
case "$POLL_SECONDS" in
  '' | *[!0-9]* | 0) echo "::error::await-artifact: poll seconds must be a positive integer, got '$POLL_SECONDS'"; exit 2 ;;
esac

run="repos/${GITHUB_REPOSITORY}/actions/runs/${GITHUB_RUN_ID}"

# The number of finalized artifacts named $NAME; 0 when the listing failed.
finalized() {
  local out
  out=$(gh api "$run/artifacts?name=$NAME" --jq '[.artifacts[] | select((.digest // "") != "")] | length' 2>/dev/null) || out=0
  case "$out" in '' | *[!0-9]*) out=0 ;; esac
  echo "$out"
}
optional="${AWAIT_OPTIONAL:-}"
# Ends the wait: <found> true|false, <message>. Optional waits never fail and never annotate.
finish() {
  [ -n "$optional" ] && [ -n "${GITHUB_OUTPUT:-}" ] && echo "found=$1" >>"$GITHUB_OUTPUT"
  echo "$2"
  [ "$1" = true ] || [ -n "$optional" ] || { echo "::error::$2"; exit 1; }
  exit 0
}
deadline=$((SECONDS + ${AWAIT_TIMEOUT_SECONDS:-$((TIMEOUT_MIN * 60))}))
polls=0
while :; do
  if [ "$(finalized)" -gt 0 ]; then
    finish true "$NAME is in this run after ${SECONDS}s"
  fi
  # Every fourth poll: has the producer finished without it?
  if [ -n "$optional" ] || [ $((polls % 4)) -eq 0 ]; then
    # A failed listing leaves $ended empty: the producer's state is unknown, so the wait goes on.
    ended=$(gh api --paginate "$run/jobs?per_page=100" \
      --jq ".jobs[] | select(.name | contains(\"$PRODUCER\")) | select(.status == \"completed\") | .conclusion" 2>/dev/null) || ended=""
    if [ -n "$ended" ]; then
      [ "$(finalized)" -gt 0 ] && finish true "$NAME is in this run after ${SECONDS}s"
      finish false "$PRODUCER ended ($ended) without uploading $NAME"
    fi
  fi
  if [ "$SECONDS" -ge "$deadline" ]; then
    finish false "$NAME did not appear in this run within $TIMEOUT_MIN minutes"
  fi
  polls=$((polls + 1))
  sleep "$POLL_SECONDS"
done
