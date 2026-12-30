#!/usr/bin/env bash
# Puts a red night into the one tracking issue: opened by the first red night, then edited (the newest night first, 14 kept) and
# commented on, because an edit notifies nobody. A person closes it when its reds are explained; the next red night opens a new one.
#
#   nightly-issue.sh <the night's page, markdown>       GH_TOKEN, GH_REPO and RUN_URL are set
set -euo pipefail
page="${1:?page}"
title="Nightly alpha: red tests"
mark="<!-- nightly-alpha-history -->"
work="$(mktemp -d)"; trap 'rm -rf "$work"' EXIT
night="### $(date -u +%Y-%m-%d), [run](${RUN_URL:?})"
number=$(gh issue list --state open --search "\"$title\" in:title" --json number,title --jq "[.[] | select(.title == \"$title\") | .number][0] // empty")
if [ -n "$number" ]; then
  gh issue view "$number" --json body --jq .body | tr -d '\r' > "$work/old"
  # Everything after the mark is history; 13 older nights stay beside tonight's.
  awk -v mark="$mark" 'found && /^### /{n++} found && n >= 1 && n <= 13 {print} index($0, mark) {found = 1}' "$work/old" > "$work/history"
else
  : > "$work/history"
fi
{
  echo "Written by \`.github/workflows/nightly-alpha.yaml\`. Each red night is one section: the red tests with platform, commit and rate, and the evidence. A red is explained, never run again until it is green."
  echo; echo "$mark"; echo; echo "$night"; echo; cat "$page"; echo; cat "$work/history"
} > "$work/body"
# GitHub refuses a body over 65536 characters: the oldest nights go first.
while [ "$(wc -m < "$work/body")" -gt 60000 ] && [ "$(grep -c '^### ' "$work/body")" -gt 1 ]; do
  last=$(grep -n '^### ' "$work/body" | tail -1 | cut -d: -f1)
  head -n $((last - 1)) "$work/body" > "$work/cut" && mv "$work/cut" "$work/body"
done
if [ "$(wc -m < "$work/body")" -gt 60000 ]; then
  head -c 58000 "$work/body" > "$work/cut"; printf '\n\nCut here; the whole page is in the run.\n' >> "$work/cut"; mv "$work/cut" "$work/body"
fi
if [ -z "$number" ]; then
  gh issue create --title "$title" --body-file "$work/body"
else
  gh issue edit "$number" --body-file "$work/body"
  { echo "$night"; echo; head -c 58000 "$page"; } > "$work/comment"
  gh issue comment "$number" --body-file "$work/comment"
fi
