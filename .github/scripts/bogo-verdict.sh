#!/usr/bin/env bash
# What a BoGo run came to, after its Gradle task (.github/workflows/bogo.yaml):
#   bogo-verdict.sh <ledger> <the run's -Pbogo.out folder>
# Writes ledger.diff (the ledger against the proposal the run wrote) into the folder and the job summary. Red when the runner did not run:
# the test does nothing without one, and a green that ran nothing says nothing.
set -euo pipefail
ledger=${1:?ledger} out=${2:?the run\'s folder}
[ -s "$out/results.json" ] && [ -s "$out/ledger-proposal.txt" ] || { echo "::error::BoGo: the runner left no results in $out"; exit 1; }
ran=$(grep -c '"actual":' "$out/results.json" || true)
[ "$ran" -ge 5000 ] || { echo "::error::BoGo: only $ran tests in $out/results.json, the pinned runner has 5086"; exit 1; }
# The order of the lines is no difference, nor are comments.
rows() { grep -vE '^(#|$)' "$1" | LC_ALL=C sort; }
diff -u --label ledger --label "this run" <(rows "$ledger") <(rows "$out/ledger-proposal.txt") >"$out/ledger.diff" || true
{
  echo "### BoGo: $ran tests"
  if [ -s "$out/ledger.diff" ]; then
    echo '```diff'
    head -200 "$out/ledger.diff"
    echo '```'
  else
    echo "As the ledger says."
  fi
} >>"${GITHUB_STEP_SUMMARY:-/dev/stdout}"
