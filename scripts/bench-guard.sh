#!/usr/bin/env bash
# bench-guard.sh: runs one benchmark round only while no GitHub Actions job runs on this machine.
#
# A self-hosted runner shares this machine's cores (the Studio's runner pools, alien's runner
# containers), and a job that starts mid-round skews that round without failing it. A runner only has
# a Runner.Worker process while it runs a job, so:
#   1. before the round, wait until no Runner.Worker has been seen for QUIET seconds;
#   2. during the round, sample every 2 s;
#   3. if a worker appeared, the round is invalid: rerun it (up to --retries), else exit 75.
# A round is never paused midway: a stopped benchmark distorts its own timings.
#
# A runner inside a container or VM (the Studio's Apple-container Linux runners) has its Runner.Worker where this
# host's process list cannot see it. BENCH_GUARD_RUNNER_REPOS names repositories (owner/repo, space separated) whose
# self-hosted runners also count: one of them matching BENCH_GUARD_RUNNER_NAMES (an extended regex over the runner
# name) that GitHub reports busy is a running job. The API is asked at most every 10 s; an answer that fails counts
# as busy, so a guard that cannot see stays careful.
#
# Usage: bench-guard.sh [--retries N] [--quiet SECONDS] [--max-wait SECONDS] -- <command...>
# Exit: the command's own status; 75 when every attempt overlapped a job or the wait ran out.
# Log lines start with "[bench-guard]" on stderr, so a round's log records what happened.
# An ssh command gets a bare PATH (/usr/bin:/bin), without Homebrew: there, a missing gh made every runners-API
# check fail, and a failed check counts as busy, so a guard run over ssh waited out its whole --max-wait (job 017).
PATH="/opt/homebrew/bin:/usr/local/bin:$PATH"
if [ -n "${BENCH_GUARD_RUNNER_REPOS:-}" ] && ! command -v gh >/dev/null 2>&1; then
  echo "bench-guard: BENCH_GUARD_RUNNER_REPOS is set but gh is not on PATH ($PATH)" >&2
  exit 2
fi
set -u

retries=3 quiet=30 max_wait=3600
while [ $# -gt 0 ]; do
  case "$1" in
    --retries) retries=$2; shift 2 ;;
    --quiet) quiet=$2; shift 2 ;;
    --max-wait) max_wait=$2; shift 2 ;;
    --) shift; break ;;
    *) echo "usage: bench-guard.sh [--retries N] [--quiet S] [--max-wait S] -- <command...>" >&2; exit 2 ;;
  esac
done
[ $# -gt 0 ] || { echo "bench-guard: no command given" >&2; exit 2; }

say() { echo "[bench-guard] $(date '+%H:%M:%S') $*" >&2; }
api_busy_at=0 api_busy=1
api_job_running() { # 0 when a listed repository's matching runner is busy (or the API cannot say)
  [ -n "${BENCH_GUARD_RUNNER_REPOS:-}" ] || return 1
  if [ $((SECONDS - api_busy_at)) -ge 10 ] || [ "$api_busy_at" -eq 0 ]; then
    api_busy=1
    local repo out
    for repo in $BENCH_GUARD_RUNNER_REPOS; do
      if ! out=$(gh api "repos/$repo/actions/runners?per_page=100" \
        --jq ".runners[] | select(.busy) | .name" 2>/dev/null); then
        api_busy=0; busy_reason="the runners API of $repo did not answer (counted as busy)"; break
      fi
      if grep -Eq "${BENCH_GUARD_RUNNER_NAMES:-.}" <<<"$out"; then
        api_busy=0; busy_reason="$repo runner busy: $(grep -E "${BENCH_GUARD_RUNNER_NAMES:-.}" <<<"$out" | tr '\n' ' ')"; break
      fi
    done
    api_busy_at=$SECONDS
  fi
  return "$api_busy"
}
busy_reason=""
job_running() {
  local pids
  if pids=$(pgrep -f 'Runner\.Worker' 2>/dev/null); then
    busy_reason="local Runner.Worker pid(s) $(tr '\n' ' ' <<<"$pids")"; return 0
  fi
  api_job_running
}

wait_quiet() { # until no job for $quiet s in a row; false if $max_wait passes first
  local waited=0 calm=0 said=""
  while [ "$calm" -lt "$quiet" ]; do
    if job_running; then
      calm=0
      # Say why it waits, once per reason change and at least every 5 minutes.
      if [ "$busy_reason" != "$said" ] || [ $((waited % 300)) -eq 0 ]; then say "waiting: $busy_reason"; said=$busy_reason; fi
    else calm=$((calm + 2)); fi
    if [ "$waited" -ge "$max_wait" ]; then say "a CI job kept running for ${max_wait}s; giving up"; return 1; fi
    sleep 2; waited=$((waited + 2))
  done
  [ "$waited" -le "$quiet" ] || say "waited $((waited - quiet))s for a CI job to finish"
  return 0
}

attempt=0
while [ "$attempt" -le "$retries" ]; do
  attempt=$((attempt + 1))
  wait_quiet || exit 75
  flag=$(mktemp "${TMPDIR:-/tmp}/bench-guard.XXXXXX")
  ( while :; do job_running && echo seen > "$flag"; sleep 2; done ) &
  sampler=$!
  "$@"
  rc=$?
  kill "$sampler" 2>/dev/null; wait "$sampler" 2>/dev/null
  if [ -s "$flag" ]; then
    rm -f "$flag"
    say "INVALID round (attempt $attempt): a CI job ran during it; rerunning"
    continue
  fi
  rm -f "$flag"
  exit "$rc"
done
say "every attempt overlapped a CI job; no valid round"
exit 75
