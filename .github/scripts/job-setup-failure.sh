#!/usr/bin/env bash
#
# Says why a job failed before its tests ran, from the job's own record.
#
#   job-setup-failure.sh <job name>      needs GH_TOKEN, GITHUB_REPOSITORY, GITHUB_RUN_ID
#
# Finds this run's failed job whose name ends in <job name> (reusable workflows prefix the caller's job id) and
# prints one line: the first step that failed and the job's first error annotation. Prints nothing when no such
# job failed, so a caller falls back to its own verdict.
set -uo pipefail

name=${1:?usage: job-setup-failure.sh <job name>}
gh_cmd=${GH:-gh}
repo=${GITHUB_REPOSITORY:?}
run=${GITHUB_RUN_ID:?}

job="$("$gh_cmd" api "repos/$repo/actions/runs/$run/jobs?per_page=100" --paginate --jq \
  ".jobs[] | select(.conclusion == \"failure\" and (.name | endswith(\"$name\"))) | [.id, ([.steps[] | select(.conclusion == \"failure\") | .name][0] // \"\")] | @tsv" 2>/dev/null | head -1)"
[ -n "$job" ] || exit 0
id=${job%%$'\t'*}
step=${job#*$'\t'}
error="$("$gh_cmd" api "repos/$repo/check-runs/$id/annotations" --jq \
  '[.[] | select(.annotation_level == "failure") | .message][0] // ""' 2>/dev/null | head -1)"
echo "step '$step' failed: ${error:-no error annotation recorded}"
