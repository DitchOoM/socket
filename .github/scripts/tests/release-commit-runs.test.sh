#!/usr/bin/env bash
#
# release-commit-runs.py: a release goes out only when every run on its commit is green or named with a reason. The fixture is what
# GitHub answered for alpha11's commit: a green dry run, a red emulator run nobody had looked at, and a publish run cancelled for it.
set -uo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"
script="$root/.github/scripts/release-commit-runs.py"
fixture="$root/.github/scripts/tests/fixtures/release-commit-runs/alpha11.json"
sha=c1e3c13fa00000000000000000000000000000ab
tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
rc=0
ok() { echo "ok: $1"; }
bad() { echo "FAIL: $1"; echo "$out" | sed 's/^/    /'; rc=1; }
ask() { out="$(GITHUB_STEP_SUMMARY="$tmp/summary" python3 -I "$script" --sha "$sha" "$@" 2>&1)"; code=$?; }
# a runs file from the fixture, changed by a jq program
runs() { jq "$1" "$fixture" > "$tmp/$2.json"; }
wants() { if [ "$code" = "$2" ] && grep -qF -- "$3" <<< "$out"; then ok "$1"; else bad "$1 (exit $code)"; fi; }

ask --runs "$fixture"
wants "the emulator run that was red on alpha11's commit refuses" 1 "REFUSED   51234820829 Android Emulator Integration Test (push, attempt 1): failure"
wants "a cancelled run refuses" 1 "REFUSED   51246896184"
wants "the refusal is typed and names both" 1 "COMMIT_NOT_GREEN::not green on c1e3c13fa0: 51234820829, 51246896184."

ask --runs "$fixture" --accept "51234820829: the tests are fixed on another branch; 51246896184: stopped by hand"
wants "named with a reason, both go out" 0 "ACCEPTED  51234820829 Android Emulator Integration Test (push, attempt 1): failure: the tests are fixed on another branch"
if grep -qF "the tests are fixed on another branch" "$tmp/summary"; then ok "the reason is in the job summary"; else bad "the reason is not in the summary"; fi

ask --runs "$fixture" --accept "51234820829: known"
wants "one named does not name the other" 1 "not green on c1e3c13fa0: 51246896184."

for entry in "51234820829" "51234820829:" ": known"; do
  ask --runs "$fixture" --accept "$entry"; wants "'$entry' is refused: no reason, or no run" 1 "ACCEPT_WITHOUT_REASON"
done

ask --runs "$fixture" --accept "51234820829: a; 51246896184: b; 999: a slip of the finger"
wants "a named run that is not on this commit refuses" 1 "REFUSED   999 was named, and is no run on this commit"

runs '.workflow_runs |= map(.conclusion = "success")' green
ask --runs "$tmp/green.json"; wants "all green goes out" 0 "green     51234820829"
ask --runs "$tmp/green.json" --accept "51234820829: was red"; wants "a named run that is green by now is only a note" 0 "note      51234820829 was named, and is green"

runs '.workflow_runs |= map(.conclusion = "success" | if .id == 51234820829 then .status = "in_progress" | .conclusion = null else . end)' running
ask --runs "$tmp/running.json"; wants "a run still going refuses" 1 "attempt 1): in_progress"
ask --runs "$tmp/running.json" --self 51234820829; wants "the asking run is not judged, and does not count as the emulator's" 1 "android_integration.yaml: never ran on this commit"

for conclusion in timed_out startup_failure action_required skipped neutral stale; do
  runs ".workflow_runs |= map(if .id == 51234820829 then .conclusion = \"$conclusion\" else .conclusion = \"success\" end)" other
  ask --runs "$tmp/other.json"; wants "'$conclusion' is not green" 1 "attempt 1): $conclusion"
done

night() { # <status> <conclusion>: a green commit with one nightly run beside
  runs "(.workflow_runs[0] | .id = 7 | .name = \"Nightly alpha\" | .display_title = .name | .path = \".github/workflows/nightly-alpha.yaml\" | .run_attempt = 1 | .status = \"$1\" | .conclusion = $2) as \$n | .workflow_runs |= (map(.conclusion = \"success\") + [\$n])" night
  ask --runs "$tmp/night.json"
}
night in_progress null; wants "a release does not wait for a night that still runs" 0 "note      7 Nightly alpha"
night completed '"cancelled"'; wants "nor for one that was cancelled to make room" 0 "note      7 Nightly alpha"
night completed '"failure"'; wants "a red night refuses" 1 "REFUSED   7 Nightly alpha"

runs '.workflow_runs |= map(select(.id == 51234829015))' alone
ask --runs "$tmp/alone.json"; wants "a commit the emulator never ran on refuses" 1 "REFUSED   android_integration.yaml: never ran on this commit"
ask --runs "$tmp/alone.json" --accept "android_integration.yaml: only a document changed; review.yaml: only a document changed"; wants "that can be named too" 0 "ACCEPTED  android_integration.yaml"

out="$(python3 -I "$script" --sha c1e3c13fa0 --runs "$fixture" 2>&1)"; code=$?
wants "a short commit id is refused, because the API answers it with no runs" 1 "NOT_A_COMMIT"

mkdir "$tmp/bin"; printf '#!/bin/sh\necho "HTTP 502" >&2\nexit 1\n' > "$tmp/bin/gh"; chmod +x "$tmp/bin/gh"
out="$(PATH="$tmp/bin:$PATH" python3 -I "$script" --repo o/r --sha "$sha" 2>&1)"; code=$?
wants "a lookup that fails refuses" 1 "RUNS_UNKNOWN"

# review.yaml must have run in FULL form on the commit; the full run is the one that holds the script tests, the Windows lane,
# the consumer smokes, the minSdk ClassLinkCheck and the interop.
review=51234800001
runs '.workflow_runs |= map(select(.id != 51234800001))' noreview
ask --runs "$tmp/noreview.json" --accept "51246896184: stopped by hand; 51234820829: known"
wants "a commit review.yaml never ran on refuses" 1 "REFUSED   review.yaml: never ran on this commit"
ask --runs "$tmp/noreview.json" --accept "51246896184: a; 51234820829: b; review.yaml: only a document changed"
wants "the missing review run can be named with a reason" 0 "ACCEPTED  review.yaml"
runs '.workflow_runs |= map(if .id == 51234800001 then .display_title = "Build and Test [quick]" else . end)' quick
ask --runs "$tmp/quick.json" --accept "51246896184: a; 51234820829: b"
wants "a green quick-mode review run does not count" 1 "REFUSED   review.yaml: ran on this commit, but not in full mode"
runs '.workflow_runs |= map(if .id == 51234800001 then del(.display_title) else . end)' untitled
ask --runs "$tmp/untitled.json" --accept "51246896184: a; 51234820829: b"
wants "a review run that does not say its mode does not count" 1 "not in full mode"
for state in '.conclusion = "cancelled"' '.conclusion = "skipped"' '.status = "in_progress" | .conclusion = null' '.conclusion = "failure"'; do
  runs ".workflow_runs |= map(if .id == $review then $state else . end)" fullbad
  ask --runs "$tmp/fullbad.json" --accept "51246896184: a; 51234820829: b"
  wants "a full review run that is [$state] refuses" 1 "REFUSED   $review Build and Test [full]"
done
runs '.workflow_runs |= map(.conclusion = "success")' green2
ask --runs "$tmp/green2.json"; wants "a green full review run beside a green emulator and dry run goes out" 0 "green     $review Build and Test [full]"

# A rerun is seen: an earlier attempt that was red is printed with its jobs' names, and does not refuse.
attempts="$root/.github/scripts/tests/fixtures/release-commit-runs/alpha11-attempts.json"
ask --runs "$tmp/green2.json" --attempts "$attempts"
wants "an earlier red attempt is named with its failed jobs" 0 "note      51234829015 Publish 5.0 alpha attempt 1 was red, a rerun followed: Stage the artifacts, Upload bundle"
if grep -q "Find and verify the dry run" <<< "$out"; then bad "a job that was green is listed"; else ok "jobs that were green are not listed"; fi
ask --runs "$tmp/green2.json"; wants "attempts that cannot be read are a note, not a refusal" 0 "attempt 1: its jobs could not be read"

# review.yaml's run-name and the mode job choose the same way.
review_yaml="$root/.github/workflows/review.yaml"
if grep -qF "run-name: \"Build and Test [\${{ inputs.mode || (startsWith(github.head_ref || github.ref_name, 'integrate/') && 'full' || 'quick') }}]\"" "$review_yaml" \
  && grep -qF 'elif [[ "$BRANCH" == integrate/* ]]; then mode=full' "$review_yaml"; then ok "review.yaml's run-name states the mode the way the mode job chooses it"; else bad "review.yaml's run-name and mode job differ"; fi

# The publish run asks, before it looks for its dry run, and every workflow the script expects is there.
alpha="$root/.github/workflows/alpha.yaml"; out=""
asks=$(grep -n 'release-commit-runs.py --repo' "$alpha" | head -1 | cut -d: -f1); finds=$(grep -n 'name: Find the dry run' "$alpha" | cut -d: -f1)
if [ -n "$asks" ] && [ "$asks" -lt "$finds" ]; then ok "alpha.yaml asks before it finds the dry run"; else bad "alpha.yaml does not ask"; fi
for workflow in $(sed -n 's/^EXPECTED = (\(.*\))$/\1/p' "$script" | tr -d '",'); do
  if [ -f "$root/.github/workflows/$workflow" ]; then ok "$workflow exists"; else bad "$workflow does not exist"; fi
done
exit "$rc"
