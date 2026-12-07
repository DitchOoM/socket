#!/usr/bin/env bash
# The gate every alpha push goes through first: one commit, CI's Linux lanes on the private Linux box and CI's Apple
# lanes on a second Mac, then one verdict with every lane's test count. Nothing is pushed to GitHub.
#
#   PREPUSH_HOST=<ssh alias> [PREPUSH_APPLE=here] scripts/prepush-alpha.sh [--alien-only] <commit>
#   (PREPUSH_APPLE=here: this Mac runs the Apple half itself instead of the laptop runner.)
#
# Linux half: scripts/prepush.sh --lanes checks,jni,ffm,jdk17,android (the release-candidate lanes), from this machine
# over ssh, queued on the box's ~/prepush/lock (PREPUSH_LOCK_WAIT) instead of failing on a busy box.
# Apple half: a job file for the Mac runner's mailbox (LAPTOP_RUNNER, default ~/laptop-runner; see its README.md): the
# runner fetches the commit from this repo's refs/prepush-alpha/<short>, runs scripts/prepush.sh --mac-only on it with
# the gate's own copy of the script, and writes the lane table to outbox/<job>/summary.tsv. One job at a time: the job
# is written only once the inbox is empty. --alien-only runs the Linux half alone; its verdict is INCOMPLETE.
#
# Exit: 0 PASS (both halves ran and every lane passed with tests run), 1 FAIL, 3 INCOMPLETE (a half not run or never
# reported). PREPUSH_ALPHA_WAIT (seconds, default 21600) bounds the wait for each half's slot and the Apple result.
set -euo pipefail
[ "${BASH_VERSINFO[0]}" -ge 4 ] || { echo "prepush-alpha: needs bash >= 4" >&2; exit 2; }

die() { echo "prepush-alpha: $*" >&2; exit 2; }

ALPHA_LINUX_LANES="checks,jni,ffm,jdk17,android"
ALPHA_MAC_LANES="mac-jni,mac-ffm,mac-kn,ios-sim"
APPLE_VERSION="5.0.0-local" # a local build cannot parse Central's 5.0.0-alphaNN

here=$(cd "$(dirname "$0")" && pwd)
mailbox="${LAPTOP_RUNNER:-$HOME/laptop-runner}"
wait_limit="${PREPUSH_ALPHA_WAIT:-21600}"

# ── one verdict ─────────────────────────────────────────────────────────────────────────────────────────────
# A half's lanes: <half> <summary.tsv>. A lane passes only with status pass and more than zero tests run; the cheap
# checks (checkers, script tests, ktlint) are the one row that runs no test suite.
lanes_of() {
  [ -s "$2" ] || return 0
  awk -F'\t' -v half="$1" '{ printf "%s\t%s\t%s\t%s\t%s\t%s\n", half, $1, $2, $3, ($5 == "" ? 0 : $5), $4 }' "$2"
}

print_verdict() { # <out> <apple: reported|never-reported|not-run> <half> <linux exit> <apple job>: prints, sets $code
  local out="$1" apple="$2" half="$3" linux_rc="$4" apple_job="$5" rows wall red linux_line apple_line verdict
  rows="$out/verdict.tsv"
  { lanes_of linux "$out/linux/summary.tsv"; lanes_of apple "$out/apple/summary.tsv"; } > "$rows"
  wall=$(( $(date +%s) - ${started:-$(date +%s)} ))
  echo
  echo "════ prepush-alpha $short: $((wall / 60)) min $((wall % 60)) s wall ════"
  printf '%-6s %-10s %-8s %7s %9s  %s\n' half lane result seconds tests failed
  # A separator that is not whitespace, so an empty field stays a field (IFS folds a run of tabs into one).
  while IFS=$'\037' read -r h lane result secs ran failed; do
    printf '%-6s %-10s %-8s %7s %9s  %s\n' "$h" "$lane" "$result" "$secs" "$ran" "$failed"
  done < <(tr '\t' '\037' < "$rows")

  count() { awk -F'\t' -v h="$1" '$1 == h { lanes++; tests += $5 } END { printf "%d lanes, %d tests", lanes, tests }' "$rows"; }
  red=$(awk -F'\t' '$3 != "pass" || ($5 == 0 && $2 != "cheap") { printf "%s%s:%s", (n++ ? ", " : ""), $1, $2 }' "$rows")
  linux_line="linux $(count linux)"
  [ -s "$out/linux/summary.tsv" ] || linux_line="linux NEVER REPORTED (prepush.sh exit $linux_rc; see $out/linux.log)"
  case "$apple" in
    reported) apple_line="apple $(count apple)" ;;
    never-reported) apple_line="apple NEVER REPORTED (job ${apple_job:-unsent}; see $mailbox/outbox)" ;;
    not-run) apple_line="apple NOT RUN$([ "$half" = linux ] && echo ' (--alien-only)' || echo ' (no job was sent)')" ;;
  esac
  if [ -n "$red" ]; then
    verdict=FAIL code=1
  elif [ ! -s "$out/linux/summary.tsv" ] || [ "$apple" != reported ]; then
    verdict=INCOMPLETE code=3
  else
    verdict=PASS code=0
  fi
  echo "VERDICT $sha: $verdict — $linux_line; $apple_line${red:+; red: $red}"
  [ -z "$red" ] || explain_reds "$out" "$rows"
  echo "evidence: $out"
}

# explain_reds <out> <verdict rows>: CI's failure block for each red lane, from its bundle: junit-summary.py per lane
# (as the test-summary action runs it), then run-summary.py over them (as review.yaml's run-summary job does), so a
# local red names the same failed test, cause and rerun command as CI. Records go to <out>/summary/<half>-<lane>/.
explain_reds() {
  local out="$1" rows="$2" scripts="$here/../.github/scripts" h lane result _ ran bundle args py=python3
  command -v "$py" >/dev/null 2>&1 || { echo "(no python3: no failure summary)"; return 0; }
  mkdir -p "$out/summary"
  while IFS=$'\037' read -r h lane result _ ran _; do
    # Red as print_verdict reads it: not passed, or passed with no test run (the cheap row runs none).
    [ "$result" != pass ] || { [ "$ran" = 0 ] && [ "$lane" != cheap ]; } || continue
    bundle=$(lane_bundle "$out" "$h" "$lane") || continue
    # The lane's own Gradle properties (a backend, a launcher), so the rerun runs where the lane ran.
    args=$(bash "$here/prepush.sh" lane-plan "$lane" 2>/dev/null | tail -1 | grep -oE -- '-P[^ ]+' | grep -v -- '-PlinuxTargets=' | paste -sd' ' - || true)
    mkdir -p "$out/summary/$h-$lane"
    "$py" -I "$scripts/junit-summary.py" --root "$bundle" --title "$h $lane" --lane "$h $lane" --artifact "$bundle" \
      --status failure --gradle-args="$args" --json-out "$out/summary/$h-$lane/junit-summary.json" \
      > "$out/summary/$h-$lane/summary.md" 2>/dev/null || true
  done < <(cut -f1-6 "$rows" | tr '\t' '\037')
  echo
  "$py" -I "$scripts/run-summary.py" --dir "$out/summary" 2>/dev/null | tee "$out/summary/run-summary.md" || true
}

lane_bundle() { # <out> <half> <lane>: the directory holding the lane's extracted bundle; 1 when there is none
  local root d
  case "$2" in
    linux) root=$(cat "$1/linux/evidence-path" 2>/dev/null || echo "$1/linux") ;;
    apple) root=$(cat "$1/apple/evidence-path" 2>/dev/null || echo "$1/apple") ;;
  esac
  for d in "$root/$3" "$root/mac/$3"; do [ -d "$d" ] && { echo "$d"; return 0; }; done
  return 1
}

# verdict <out> <apple> <half> <linux exit>: the table and verdict of a finished run's files (the gate's tests).
if [ "${1:-}" = verdict ]; then
  sha="(test)" short="(test)"
  print_verdict "$2" "$3" "$4" "$5" ""
  exit "$code"
fi

half=both
ref=""
while [ $# -gt 0 ]; do
  case "$1" in
    --alien-only) half=linux; shift ;;
    -h|--help) sed -n '2,16p' "$0"; exit 0 ;;
    -*) die "unknown option $1" ;;
    *) [ -z "$ref" ] || die "one commit only"; ref="$1"; shift ;;
  esac
done
[ -n "$ref" ] || die "usage: PREPUSH_HOST=<ssh alias> $0 [--alien-only] <commit>"
[ -n "${PREPUSH_HOST:-}" ] || die "set PREPUSH_HOST to the ssh alias of the Linux box"
sha=$(git rev-parse --verify "$ref^{commit}") || die "not a commit: $ref"
short=${sha:0:12}
gate_sha=$(git -C "$here" rev-parse HEAD)
out="$HOME/git/socket-ci-evidence/prepush-alpha-$short-$(date -u +%Y%m%dT%H%M%SZ)"
mkdir -p "$out"
started=$(date +%s)
echo "prepush-alpha $sha (tree $(git rev-parse "$sha^{tree}")); gate scripts at $gate_sha; evidence $out"

waited_out() { [ $(( $(date +%s) - started )) -ge "$wait_limit" ]; }

# ── Apple half: the job file ────────────────────────────────────────────────────────────────────────────────
inbox_jobs() { find "$mailbox/inbox" -maxdepth 1 -name '*.md' ! -name '.*' 2>/dev/null | wc -l | tr -d ' '; }

next_job_number() {
  find "$mailbox/inbox" "$mailbox/done" "$mailbox/outbox" -maxdepth 1 -name '[0-9][0-9][0-9]-*' 2>/dev/null |
    sed -E 's#.*/([0-9]{3})-.*#\1#' | sort -n | tail -1 | awk '{ printf "%03d", ($1 == "" ? 0 : $1) + 1 } END { if (NR == 0) printf "001" }'
}

send_apple_job() { # prints the job's name
  [ -d "$mailbox/inbox" ] || die "no runner mailbox at $mailbox (set LAPTOP_RUNNER)"
  # The runner fetches these refs from this repo: an unpushed commit, and the gate's own scripts.
  git update-ref "refs/prepush-alpha/$short" "$sha"
  git update-ref "refs/prepush-alpha/gate-${gate_sha:0:12}" "$gate_sha"
  local beat=0
  while [ "$(inbox_jobs)" -gt 0 ]; do # one job at a time: the runner's own or another session's job goes first
    waited_out && { echo "INCOMPLETE: the runner's inbox stayed busy for ${wait_limit}s" >&2; return 1; }
    [ $((beat % 20)) -ne 0 ] || echo "[apple] waiting for the runner's inbox to empty: $(cat "$mailbox/outbox/STATUS" 2>/dev/null || echo 'no STATUS')" >&2
    beat=$((beat + 1))
    sleep 15
  done
  local name
  name="$(next_job_number)-prepush-alpha-$short"
  local repo
  repo=$(git rev-parse --path-format=absolute --git-common-dir)
  cat > "$mailbox/inbox/.tmp-$name" <<JOB
# Job ${name%%-*}: Apple half of the alpha pre-push gate (NOT a benchmark)

From scripts/prepush-alpha.sh on the Studio. Rules: one job at a time. Never \`gradlew --stop\`. Never kill processes you
didn't start. No AI attribution anywhere. Don't push. Don't re-run a red lane until green: report it as it ran.

Repo: socket, commit $sha (unpushed is fine). Fetch it and the gate's scripts from the Studio's repo ($repo), over
the same ssh you read this mailbox with:

    git fetch <studio>:$repo refs/prepush-alpha/$short refs/prepush-alpha/gate-${gate_sha:0:12}
    git cat-file -e $sha^{commit} && git cat-file -e $gate_sha^{commit}

Commands, in a fresh worktree of the commit (e.g. ~/git/socket-wt-runner-$name), log to outbox/$name/gradle.log:

    git worktree add --detach ~/git/socket-wt-runner-$name $sha && cd ~/git/socket-wt-runner-$name
    git show $gate_sha:scripts/prepush.sh > ../prepush-$name.sh
    PREPUSH_VERSION=$APPLE_VERSION bash ../prepush-$name.sh --mac-only --lanes $ALPHA_MAC_LANES $sha

(That is -Pversion=$APPLE_VERSION for every Gradle run. ios-sim boots a simulator and shuts it down after.)

Report:
- outbox/$name/summary.tsv: a copy of the summary.tsv in the "evidence:" directory the script prints last
  (one row per lane: lane, pass|fail|stalled, seconds, failed tests, tests run). Copy it even when the run is red.
- outbox/$name.result.md: the script's exit code, its final table, and the evidence directory's path.
- outbox/$name/: each red lane's extracted bundle (test reports, core-flight) from that evidence directory.
JOB
  mv "$mailbox/inbox/.tmp-$name" "$mailbox/inbox/$name.md"
  echo "$name"
}

# await_apple <name>: waits for the runner's result; 0 once outbox/<name>/summary.tsv is there, 1 if not in time.
await_apple() {
  local name="$1" beat=0
  while [ ! -f "$mailbox/outbox/$name.result.md" ]; do
    waited_out && { echo "[apple] no result for $name within ${wait_limit}s" >&2; return 1; }
    [ $((beat % 20)) -ne 0 ] || echo "[apple] $name: $(cat "$mailbox/outbox/STATUS" 2>/dev/null || echo 'no STATUS')"
    beat=$((beat + 1))
    sleep 15
  done
  mkdir -p "$out/apple"
  cp -R "$mailbox/outbox/$name.result.md" "$mailbox/outbox/$name/." "$out/apple/" 2>/dev/null || true
  [ -s "$out/apple/summary.tsv" ]
}

# ── Linux half ──────────────────────────────────────────────────────────────────────────────────────────────

run_linux() { # writes $out/linux.log and $out/linux/summary.tsv; prepush.sh's own exit status
  local rc=0 left=$(( wait_limit - ($(date +%s) - started) ))
  # Queued on the box's lock (flock -w) behind its other users, never polling for it: a poll loses to every waiter.
  PREPUSH_LOCK_WAIT=$(( left > 0 ? left : 0 )) bash "$here/prepush.sh" --lanes "$ALPHA_LINUX_LANES" "$sha" > "$out/linux.log" 2>&1 || rc=$?
  local evid
  evid=$(sed -n 's/^evidence: //p' "$out/linux.log" | tail -1)
  mkdir -p "$out/linux"
  [ -z "$evid" ] || { cp "$evid/summary.tsv" "$out/linux/summary.tsv" 2>/dev/null || true; echo "$evid" > "$out/linux/evidence-path"; }
  return "$rc"
}

# ── Apple half on this Mac (PREPUSH_APPLE=here) ─────────────────────────────────────────────────────────────
# A second gate can run while the laptop runner is busy: this Mac runs the same --mac-only lanes itself. One Mac-side
# run at a time here (its worktrees under ~/git/socket-prepush are shared): an atomic mkdir lock, waited for.
run_apple_here() { # writes $out/apple.log and $out/apple/summary.tsv
  local lock="$HOME/git/socket-prepush/.mac-lock" rc=0 evid
  mkdir -p "$HOME/git/socket-prepush"
  until mkdir "$lock" 2>/dev/null; do
    waited_out && { echo "INCOMPLETE: $lock stayed held for ${wait_limit}s" >&2; return 3; }
    sleep 15
  done
  PREPUSH_VERSION=$APPLE_VERSION bash "$here/prepush.sh" --mac-only --lanes "$ALPHA_MAC_LANES" "$sha" > "$out/apple.log" 2>&1 || rc=$?
  rmdir "$lock"
  evid=$(sed -n 's/^evidence: //p' "$out/apple.log" | tail -1)
  mkdir -p "$out/apple"
  [ -z "$evid" ] || { cp "$evid/summary.tsv" "$out/apple/summary.tsv" 2>/dev/null || true; echo "$evid" > "$out/apple/evidence-path"; }
  return "$rc"
}

# ── both, side by side ──────────────────────────────────────────────────────────────────────────────────────
send_pid="" here_pid=""
if [ "$half" = both ] && [ "${PREPUSH_APPLE:-laptop}" = here ]; then
  run_apple_here & here_pid=$!
elif [ "$half" = both ]; then # waits for the runner's inbox while the Linux half runs
  send_apple_job > "$out/apple-job" & send_pid=$!
fi
: > "$out/linux.log"
run_linux & linux_pid=$!
tail -n +1 -F "$out/linux.log" 2>/dev/null & tail_pid=$!
trap 'kill $linux_pid $tail_pid ${send_pid:-} ${here_pid:-} 2>/dev/null; wait; exit 130' INT TERM
linux_rc=0
wait "$linux_pid" || linux_rc=$?
kill "$tail_pid" 2>/dev/null || true
apple_job=""
if [ -n "$send_pid" ]; then
  wait "$send_pid" || true
  apple_job=$(cat "$out/apple-job" 2>/dev/null || true)
  [ -z "$apple_job" ] || echo "[apple] job $apple_job was written to $mailbox/inbox"
fi
apple=not-run
if [ -n "$here_pid" ]; then
  wait "$here_pid" || true
  apple_job="this Mac"
  if [ -s "$out/apple/summary.tsv" ]; then apple=reported; else apple=never-reported; fi
elif [ -n "$apple_job" ]; then
  if await_apple "$apple_job"; then apple=reported; else apple=never-reported; fi
fi

print_verdict "$out" "$apple" "$half" "$linux_rc" "$apple_job"
exit "$code"
