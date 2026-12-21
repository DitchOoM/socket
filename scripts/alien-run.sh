#!/usr/bin/env bash
# Runs Gradle tasks for one commit on the private Linux box, with the env of CI's Linux lanes
# (build-linux.yaml), so Linux-capable work leaves this Mac. Nothing is pushed to GitHub; a local,
# unpushed commit works.
#
#   PREPUSH_HOST=<ssh alias> scripts/alien-run.sh [--harness] [--keep] [--artifact REL=LOCAL]... <git-ref> -- <gradle tasks and args>
#
# The commit goes to a bare repo on the box and is checked out in a worktree of this run alone
# (~/<PREPUSH_REMOTE_DIR:-prepush>/run/<short sha>-<run stamp>). That copy is REMOVED when the run ends, on
# success, failure or interrupt (a trap), unless --keep: the path is then printed, and removing it is yours.
# A copy is about 2 GB with its build outputs; one per commit, never deleted, filled the box's disk.
# The log streams here; its first line names the commit and tree. Exit status is Gradle's. On a red,
# test reports, build/core-flight bundles and crash logs come back (before the copy goes) to
# ~/git/socket-ci-evidence/alien-run-<short sha>-<stamp>/. Every process started there dies with the run.
# --artifact <path in the tree>=<local file> (repeatable) fetches a build output the same way, on any status.
# Before it creates a copy, the box needs free space of 3x the size of the last copy (measured and recorded at the
# end of each run, ~/<dir>/run-size); under that the run fails naming the folder and its size. Copies a killed
# run (SIGKILL, power) left behind are swept when their lock is free and they are over a day old.
#
# Env as in CI: JDK 21 runs Gradle; JDKs 17/21/25 (private copies trusting the harness root) are the
# only toolchains, exported as JAVA_HOME_{17,21,25}_X64 for -Porg.gradle.java.installations.fromEnv;
# QUIC_TEST_TIME_SCALE=3, SOCKET_REQUIRE_ALL_TESTS=1, quicCrashDiag on. The Docker harness stays off
# (HARNESS_DISABLED=true) unless --harness: its ports are fixed, so one runs on the box at a time.
# The JDKs and certs are set up by scripts/prepush.sh's first run.
set -euo pipefail

die() { echo "alien-run: $*" >&2; exit 2; }

# <pid> and every process below it: Gradle's single-use daemon leaves the process group (setsid).
tree_pids() {
  ps -A -o pid= -o ppid= | awk -v root="$1" '{ parent[$1] = $2 } END {
    want[root] = 1; changed = 1
    while (changed) { changed = 0; for (p in parent) if (!(p in want) && (parent[p] in want)) { want[p] = 1; changed = 1 } }
    for (p in want) print p }'
}

stop_run() { # <pid> <harness> <worktree>: never fails, so the run's own status is what exits
  local pids
  pids=$(tree_pids "$1")
  # shellcheck disable=SC2086
  kill -TERM $pids 2>/dev/null && sleep 3; kill -KILL $pids 2>/dev/null || true
  [ "$2" = off ] || (cd "$3/test-harness" && docker compose down -v >/dev/null 2>&1) || true
}

human() { awk -v b="$1" 'BEGIN { printf "%.1f GiB", b / 1073741824 }'; }
dir_bytes() { echo $(( $(du -sk "$1" 2>/dev/null | cut -f1) * 1024 )); } # du -sk: the same on GNU and BSD

# A copy whose run was killed outright (no trap ran) and whose lock nobody holds, over a day old: only this
# script's own per-run names (<12 hex>-<stamp>), never the older bare <sha> folders.
sweep_orphans() { # <run dir>
  local lock wt
  for lock in "$1"/????????????-????????T??????Z-*.lock; do
    [ -e "$lock" ] || continue
    [ -n "$(find "$lock" -mmin +1440 2>/dev/null)" ] || continue
    ( exec 7< "$lock"; flock -n 7 ) 2>/dev/null || continue
    wt="${lock%.lock}"
    echo "alien-run: sweeping orphaned copy $wt"
    rm -rf "$wt" "$lock"
  done
  git -C "$R/repo.git" worktree prune 2>/dev/null || true
}

size_guard() { # free space under the last copy's measured size x3 fails before anything is created
  local last free need
  last=$(cat "$R/run-size" 2>/dev/null || true)
  case "$last" in ''|*[!0-9]*) echo "alien-run: no recorded copy size yet; size guard starts after this run"; return 0 ;; esac
  need=$((last * 3))
  free="${ALIEN_RUN_FREE_BYTES:-$(df -Pk "$R/run" | awk 'NR == 2 { print $4 * 1024 }')}"
  if [ "$free" -lt "$need" ]; then
    die "only $(human "$free") free where $R/run lives; a run needs 3x the last copy ($(human "$last")) = $(human "$need"). $R/run holds $(human "$(dir_bytes "$R/run")") in $(find "$R/run" -mindepth 1 -maxdepth 1 -type d | wc -l) copies; remove the ones you own, then rerun"
  fi
}

# Run state is global, not local: the traps fire after remote_run has returned.
RUN_WT="" RUN_OUT="" RUN_PGID="" RUN_HARNESS=off RUN_KEEP=0 RUN_RC="" RUN_DONE=0 RUN_WATCH=""

finish() { # the end of a run, whatever ended it: stop it, bring the evidence out, then remove its copy
  [ "$RUN_DONE" = 0 ] || return 0
  RUN_DONE=1
  trap '' INT TERM HUP PIPE
  [ -z "$RUN_WATCH" ] || kill "$RUN_WATCH" 2>/dev/null || true
  [ -z "$RUN_PGID" ] || stop_run "$RUN_PGID" "$RUN_HARNESS" "$RUN_WT"
  [ -n "$RUN_WT" ] && [ -d "$RUN_WT" ] || return 0
  if [ "${RUN_RC:-1}" -ne 0 ]; then
    ( cd "$RUN_WT" && find . \( -path '*/build/test-results' -o -path '*/build/reports/tests' -o -name core-flight -o -path '*/build/jvm-logs' \) \
        -type d -newer "$RUN_OUT/start" -prune -print 2>/dev/null; find . -maxdepth 3 -name 'hs_err_pid*.log' -newer "$RUN_OUT/start" -print 2>/dev/null ) |
      tar -czf "$RUN_OUT/evidence.tar.gz" -C "$RUN_WT" -T - 2>/dev/null || true
  fi
  local rel
  for rel in ${ALIEN_ARTIFACTS:-}; do
    mkdir -p "$RUN_OUT/artifacts" && cp -p "$RUN_WT/$rel" "$RUN_OUT/artifacts/$(basename "$rel")" 2>/dev/null || true
  done
  dir_bytes "$RUN_WT" > "$R/run-size.tmp.$$" && mv -f "$R/run-size.tmp.$$" "$R/run-size" # what the next run's guard measures
  if [ "$RUN_KEEP" = 1 ]; then
    echo "alien-run: kept $RUN_WT (--keep); remove it, and $RUN_WT.lock, when done"
  else
    case "$RUN_WT" in "$R/run/"?*) ;; *) return 0 ;; esac # never remove anything outside the run folder
    git -C "$R/repo.git" worktree remove --force "$RUN_WT" 2>/dev/null || true
    rm -rf "$RUN_WT" "$RUN_WT.lock"
    git -C "$R/repo.git" worktree prune 2>/dev/null || true
  fi
}

remote_run() { # <rdir> <sha> <run stamp> <harness: on|off> <keep: 0|1> <gradle args...>
  local rdir="$1" sha="$2" stamp="$3" harness="$4"
  RUN_KEEP="$5" RUN_HARNESS="$4"
  shift 5
  R="$HOME/$rdir"
  local wt out
  wt="$R/run/${sha:0:12}-$stamp" # this run's own copy: a concurrent run of the same commit never shares or removes it
  out="$R/run-out/${sha:0:12}-$stamp" # per run: a later run never erases an earlier one's evidence
  [ -x "$R/jdks/21/bin/java" ] && [ -f "$R/certs/.generated" ] && [ -f "$R/run-tests.init.gradle" ] || die "run scripts/prepush.sh once first (it installs the JDKs and certs)"
  mkdir -p "$R/run" "$out"
  sweep_orphans "$R/run"
  size_guard
  exec 8>"$wt.lock"
  flock -n 8 || die "another alien-run holds $wt"
  RUN_WT="$wt" RUN_OUT="$out"
  trap 'RUN_RC="${RUN_RC:-$?}"; finish' EXIT
  trap 'RUN_RC=130; finish; exit 130' INT TERM HUP PIPE
  git -C "$R/repo.git" worktree add -q --detach --force "$wt" "$sha"
  mkdir -p "$wt/test-harness/tls/certs"
  cp -p "$R/certs/"* "$R/certs/.generated" "$wt/test-harness/tls/certs/"
  export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
  echo "sdk.dir=$ANDROID_HOME" > "$wt/local.properties"
  export JAVA_HOME_17_X64="$R/jdks/17" JAVA_HOME_21_X64="$R/jdks/21" JAVA_HOME_25_X64="$R/jdks/25"
  export JAVA_HOME="$JAVA_HOME_21_X64" PATH="$R/jdks/21/bin:$HOME/.cargo/bin:$R/tools/root/usr/bin:$PATH"
  export QUIC_TEST_TIME_SCALE=3 ORG_GRADLE_PROJECT_version=0.0.0-prepush ORG_GRADLE_PROJECT_quicCrashDiag=1 SOCKET_REQUIRE_ALL_TESTS=1
  [ "$harness" = on ] || export HARNESS_DISABLED=true
  touch "$out/start"

  python3 -c 'import os, sys; os.setsid(); os.execvp(sys.argv[1], sys.argv[1:])' \
    bash -c 'cd "$0" && exec ./gradlew "$@"' "$wt" \
    -Porg.gradle.java.installations.auto-detect=false -Porg.gradle.java.installations.auto-download=false \
    -Porg.gradle.java.installations.fromEnv=JAVA_HOME_17_X64,JAVA_HOME_21_X64,JAVA_HOME_25_X64 \
    -Pkotlin.compiler.execution.strategy=in-process "-Dorg.gradle.jvmargs=-Xmx4g -XX:MaxMetaspaceSize=4g" \
    --no-daemon --console=plain --init-script "$R/run-tests.init.gradle" "$@" < /dev/null & # tests always execute
  RUN_PGID=$!
  local parent=$PPID rc=0
  # The ssh session going away must not leave Gradle running.
  ( while kill -0 "$RUN_PGID" 2>/dev/null; do kill -0 "$parent" 2>/dev/null || { stop_run "$RUN_PGID" "$harness" "$wt"; exit; }; sleep 5; done ) &
  RUN_WATCH=$!
  wait "$RUN_PGID" || rc=$?
  RUN_RC="$rc"
  finish
  return "$rc"
}

case "${1:-}" in
  remote-run) shift; remote_run "$@"; exit $? ;;
esac

harness=off keep=0 artifacts=()
while :; do
  case "${1:-}" in
    --harness) harness=on; shift ;;
    --keep) keep=1; shift ;;
    --artifact) [ $# -ge 2 ] && [[ "$2" == *=* ]] || die "--artifact <path in the tree>=<local file>"; artifacts+=("$2"); shift 2 ;;
    *) break ;;
  esac
done
[ $# -ge 3 ] && [ "$2" = -- ] || die "usage: PREPUSH_HOST=<ssh alias> $0 [--harness] [--keep] [--artifact REL=LOCAL]... <git-ref> -- <gradle tasks and args>"
[ -n "${PREPUSH_HOST:-}" ] || die "set PREPUSH_HOST to the ssh alias of the Linux box"
ref="$1"
shift 2
host="$PREPUSH_HOST" rdir="${PREPUSH_REMOTE_DIR:-prepush}"
sha=$(git rev-parse --verify "$ref^{commit}") || die "not a commit: $ref"
tree=$(git rev-parse "$sha^{tree}")
short=${sha:0:12}
ssh_opts=(-o BatchMode=yes -o ServerAliveInterval=30 -o ServerAliveCountMax=4 -o RemoteCommand=none -o RequestTTY=no)
stamp=$(date -u +%Y%m%dT%H%M%SZ)-$$
echo "alien-run $sha tree $tree: ./gradlew $*"
ssh "${ssh_opts[@]}" "$host" true 2>/dev/null ||
  die "ssh $host failed without prompting (BatchMode) — a security-key touch may be needed; open a ControlMaster first"
ssh "${ssh_opts[@]}" "$host" "mkdir -p $rdir && { [ -d $rdir/repo.git ] || git init -q --bare $rdir/repo.git; } && cat > $rdir/alien-run-$stamp.sh" < "$0"
git push -q --no-verify "$host:$rdir/repo.git" "+$sha:refs/alien-run/$short"
rc=0
rels="" a=""
for a in ${artifacts[@]+"${artifacts[@]}"}; do rels="$rels ${a%%=*}"; done
ssh "${ssh_opts[@]}" "$host" "ALIEN_ARTIFACTS=$(printf '%q' "${rels# }") bash $rdir/alien-run-$stamp.sh remote-run $rdir $sha $stamp $harness $keep $(printf '%q ' "$@")" < /dev/null || rc=$?
fetched=1
if [ "$rc" -ne 0 ]; then
  evid="$HOME/git/socket-ci-evidence/alien-run-$short-$stamp"
  mkdir -p "$evid"
  ssh "${ssh_opts[@]}" "$host" "cat $rdir/run-out/$short-$stamp/evidence.tar.gz" 2>/dev/null | tar -xzf - -C "$evid" 2>/dev/null &&
    echo "evidence: $evid" || { echo "no evidence bundle came back"; fetched=0; }
fi
for a in ${artifacts[@]+"${artifacts[@]}"}; do
  ssh "${ssh_opts[@]}" "$host" "cat $rdir/run-out/$short-$stamp/artifacts/$(basename "${a%%=*}")" > "${a#*=}" 2>/dev/null || { echo "alien-run: artifact ${a%%=*} did not come back"; fetched=0; }
done
# What came back is here; the run's folder on the box (this run's own stamp) is not needed there any more.
ssh "${ssh_opts[@]}" "$host" "rm -f $rdir/alien-run-$stamp.sh" 2>/dev/null || true
[ "$keep" = 1 ] || [ "$fetched" = 0 ] || ssh "${ssh_opts[@]}" "$host" "rm -rf $rdir/run-out/$short-$stamp" 2>/dev/null || true
exit "$rc"
