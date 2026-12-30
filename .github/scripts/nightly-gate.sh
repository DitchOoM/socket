#!/usr/bin/env bash
# May the nightly run use the runners now? Asked before each of its stages (nightly-alpha.yaml).
#
#   nightly-gate.sh <branch>        writes go=true|false and why=... to $GITHUB_OUTPUT, and says why
#
# A release run, a full test run or an emulator run of the branch that is waiting or running has the runners to itself: the night's
# next stage is not started and is reported as NOT RUN. A stage that already runs is left to finish (it cancels nobody: its
# concurrency groups are its own). When GitHub cannot be asked the answer is no, because nobody knows then.
set -euo pipefail
branch="${1:?branch}"
theirs="alpha.yaml merged.yaml release.yaml review.yaml android_integration.yaml"
answer() { # <true|false> <why>
  echo "go=$1: $2"
  { echo "go=$1"; echo "why=$2"; } >> "${GITHUB_OUTPUT:-/dev/null}"
  exit 0
}
active=""
for status in in_progress queued waiting pending requested; do
  if ! runs=$(gh api -X GET "repos/${GITHUB_REPOSITORY:?}/actions/runs" -f branch="$branch" -f status="$status" -f per_page=100 \
    --jq '.workflow_runs[] | "\(.path | split("@")[0] | split("/") | last) \(.id)"'); then
    answer false "the runs of $branch could not be read"
  fi
  while read -r file id; do
    case " $theirs " in *" $file "*) active="$active $file ($id, $status)" ;; esac
  done <<< "$runs"
done
[ -z "$active" ] || answer false "running or waiting on $branch:$active"
answer true "no release or test run on $branch"
