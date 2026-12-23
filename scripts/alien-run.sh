#!/usr/bin/env bash
# Runs Gradle tasks for one commit on the private Linux box, with the env of CI's Linux lanes
# (build-linux.yaml), so Linux-capable work leaves this Mac. Nothing is pushed to GitHub; a local,
# unpushed commit works.
#
#   PREPUSH_HOST=<ssh alias> scripts/alien-run.sh [--harness] [--keep|--unpin] [--artifact REL=LOCAL]... <git-ref> -- <gradle tasks and args>
#
# The commit goes to a bare repo on the box and is checked out in a worktree under
# ~/<PREPUSH_REMOTE_DIR:-prepush>/run/<short sha>-<stamp>. Copies stay WARM for the next run of the same commit
# (its build outputs survive), but bounded: at most KEEP_COPIES (4) unpinned copies, least recently used first;
# when a run ends, older ones beyond that go, and so does any other copy while free space is under the size
# guard. A copy whose lock is held (a live run) is never removed. A second run of a commit whose copy is busy
# makes its own copy. --keep PINS the copy (never evicted; its path is printed) until a later run of that commit
# passes --unpin, or its <copy>.pin file is removed. A copy is about 2 GB with its build outputs; one per commit,
# never deleted, filled the box's disk.
# The log streams here; its first line names the commit and tree. Exit status is Gradle's. On a red,
# test reports, build/core-flight bundles and crash logs come back (before any copy is evicted) to
# ~/git/socket-ci-evidence/alien-run-<short sha>-<stamp>/. Every process started there dies with the run.
# --artifact <path in the tree>=<local file> (repeatable) fetches a build output the same way, on any status.
# Before it creates a copy, the box needs free space of 3x the size of the last copy (measured and recorded at the
# end of each run, ~/<dir>/run-size); unpinned idle copies are evicted for it first, and under it the run fails
# naming the folder and its size.
#
# Env as in CI: JDK 21 runs Gradle; JDKs 17/21/25 (private copies trusting the harness root) are the
# only toolchains, exported as JAVA_HOME_{17,21,25}_X64 for -Porg.gradle.java.installations.fromEnv;
# QUIC_TEST_TIME_SCALE=3, SOCKET_REQUIRE_ALL_TESTS=1, quicCrashDiag on. The Docker harness stays off
# (HARNESS_DISABLED=true) unless --harness: its ports are fixed, so one runs on the box at a time.
# The JDKs and certs are set up by scripts/prepush.sh's first run.
# ALIEN_RUN_WRAP (default empty) is put in front of the remote command, e.g. `flock ~/prepush/lock2 taskset -c 16-23`:
# scripts/gate-snapshot.sh --host auto uses it to run inside the box's gate lanes (the lane's lock and CPU set).
set -euo pipefail

KEEP_COPIES="${ALIEN_RUN_KEEP_COPIES:-4}" # unpinned warm copies kept on the box (env override: tests)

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

COPY_GLOB='????????????-????????T??????Z-*.lock' # this script's own copies; older bare <sha> folders are never touched

free_bytes() { echo "${ALIEN_RUN_FREE_BYTES:-$(df -Pk "$R/run" | awk 'NR == 2 { print $4 * 1024 }')}"; }
need_bytes() { local last; last=$(cat "$R/run-size" 2>/dev/null || true); case "$last" in ''|*[!0-9]*) echo 0 ;; *) echo $((last * 3)) ;; esac; }

remove_copy() { # <lock file>: only when nobody holds it; its pin makes it stay
  local lock="$1" wt="${1%.lock}"
  [ -e "$wt.pin" ] && return 0
  case "$wt" in "$R/run/"?*) ;; *) return 0 ;; esac
  (
    exec 7< "$lock" || exit 0
    flock -n 7 || exit 0
    echo "alien-run: evicting $wt"
    git -C "$R/repo.git" worktree remove --force "$wt" 2>/dev/null || true
    rm -rf "$wt" "$lock"
  ) || true
}

# Least recently used first out: copies beyond KEEP_COPIES (pinned ones do not count), and, while free space is
# under the guard, any idle one. Never <keep lock> (this run's own) and never one whose lock is held.
evict_copies() { # <lock to keep or empty>
  local lock n=0 need
  need=$(need_bytes)
  # shellcheck disable=SC2045
  for lock in $(ls -t "$R"/run/$COPY_GLOB 2>/dev/null); do # newest first
    [ "$lock" != "$1" ] || { n=$((n + 1)); continue; }
    [ ! -e "${lock%.lock}.pin" ] || continue
    n=$((n + 1))
    if [ "$n" -gt "$KEEP_COPIES" ] || { [ "$need" -gt 0 ] && [ "$(free_bytes)" -lt "$need" ]; }; then remove_copy "$lock"; fi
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
RUN_WT="" RUN_OUT="" RUN_PGID="" RUN_HARNESS=off RUN_KEEP=0 RUN_UNPIN=0 RUN_RC="" RUN_DONE=0 RUN_WATCH=""

finish() { # the end of a run, whatever ended it: stop it, bring the evidence out, then remove its copy
  [ "$RUN_DONE" = 0 ] || return 0
  RUN_DONE=1
  trap '' INT TERM HUP PIPE
  [ -z "$RUN_WATCH" ] || kill "$RUN_WATCH" 2>/dev/null || true
  [ -z "$RUN_PGID" ] || stop_run "$RUN_PGID" "$RUN_HARNESS" "$RUN_WT"
  [ -n "$RUN_WT" ] && [ -d "$RUN_WT" ] || return 0
  if [ "${RUN_RC:-1}" -ne 0 ]; then
    ( cd "$RUN_WT" && find . \( -path '*/build/test-results/*' -o -path '*/build/reports/tests/*' -o -path '*/core-flight/*' -o -path '*/build/jvm-logs/*' \) \
        -type f -newer "$RUN_OUT/start" -print 2>/dev/null; find . -maxdepth 3 -name 'hs_err_pid*.log' -newer "$RUN_OUT/start" -print 2>/dev/null ) |
      tar -czf "$RUN_OUT/evidence.tar.gz" -C "$RUN_WT" -T - 2>/dev/null || true
  fi
  local rel
  for rel in ${ALIEN_ARTIFACTS:-}; do
    mkdir -p "$RUN_OUT/artifacts" && cp -p "$RUN_WT/$rel" "$RUN_OUT/artifacts/$(basename "$rel")" 2>/dev/null || true
  done
  dir_bytes "$RUN_WT" > "$R/run-size.tmp.$$" && mv -f "$R/run-size.tmp.$$" "$R/run-size" # what the next run's guard measures
  touch "$RUN_WT.lock"
  if [ "$RUN_KEEP" = 1 ]; then
    : > "$RUN_WT.pin"
    echo "alien-run: pinned $RUN_WT (--keep): never evicted; rerun this commit with --unpin, or remove $RUN_WT.pin, to release it"
  fi
  evict_copies "$RUN_WT.lock"
}

remote_run() { # <rdir> <sha> <run stamp> <harness: on|off> <keep: 0|1|unpin> <gradle args...>
  local rdir="$1" sha="$2" stamp="$3" harness="$4"
  case "$5" in 1) RUN_KEEP=1 ;; unpin) RUN_UNPIN=1 ;; esac
  RUN_HARNESS="$4"
  shift 5
  R="$HOME/$rdir"
  local wt out
  wt="$R/run/${sha:0:12}-$stamp" # a new copy's name: a busy copy of the same commit is never shared
  out="$R/run-out/${sha:0:12}-$stamp" # per run: a later run never erases an earlier one's evidence
  [ -x "$R/jdks/21/bin/java" ] && [ -f "$R/certs/.generated" ] && [ -f "$R/run-tests.init.gradle" ] || die "run scripts/prepush.sh once first (it installs the JDKs and certs)"
  mkdir -p "$R/run" "$out"
  local lock cand warm=0
  if [ "$RUN_UNPIN" = 1 ]; then rm -f "$R/run/${sha:0:12}"-????????T??????Z-*.pin; fi
  # Warm reuse: this commit's idle copy (its lock is free), else a copy of its own below.
  for lock in $(ls -t "$R"/run/"${sha:0:12}"-????????T??????Z-*.lock 2>/dev/null); do
    cand="${lock%.lock}"
    [ -e "$cand/.git" ] || continue
    exec 8>>"$lock"
    if flock -n 8 && [ -e "$cand/.git" ]; then wt="$cand"; warm=1; break; fi
  done
  if [ "$warm" = 0 ]; then
    evict_copies "" # idle copies make room first
    size_guard
    exec 8>"$wt.lock"
    flock -n 8 || die "another alien-run holds $wt"
  fi
  RUN_WT="$wt" RUN_OUT="$out"
  trap 'RUN_RC="${RUN_RC:-$?}"; finish' EXIT
  trap 'RUN_RC=130; finish; exit 130' INT TERM HUP PIPE
  touch "$wt.lock" # most recently used
  if [ "$warm" = 1 ]; then
    echo "alien-run: reusing warm copy $wt"
    git -C "$wt" checkout -q --force --detach "$sha" && git -C "$wt" clean -ffdq
  else
    git -C "$R/repo.git" worktree add -q --detach --force "$wt" "$sha"
  fi
  mkdir -p "$wt/test-harness/tls/certs"
  cp -p "$R/certs/"* "$R/certs/.generated" "$wt/test-harness/tls/certs/"
  export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
  echo "sdk.dir=$ANDROID_HOME" > "$wt/local.properties"
  export JAVA_HOME_17_X64="$R/jdks/17" JAVA_HOME_21_X64="$R/jdks/21" JAVA_HOME_25_X64="$R/jdks/25"
  export JAVA_HOME="$JAVA_HOME_21_X64" PATH="$R/jdks/21/bin:$HOME/.cargo/bin:$R/tools/root/usr/bin:$PATH"
  export QUIC_TEST_TIME_SCALE=3 ORG_GRADLE_PROJECT_version=0.0.0-prepush ORG_GRADLE_PROJECT_quicCrashDiag=1 SOCKET_REQUIRE_ALL_TESTS=1
  [ "$harness" = on ] || export HARNESS_DISABLED=true
  touch "$out/start"

  # Every main source of the run is compiled with the ownership checks, when the commit has them (gate-snapshot.sh says how and why).
  local owners checks=()
  if [ "${GATE_OWNERSHIP:-on}" != off ] && [ -x "$wt/scripts/ownership-checks.sh" ]; then
    owners="$("$wt/scripts/ownership-checks.sh" --prepare)" || die "the ownership checkers do not build or fail their tests"
    checks=(--init-script "$wt/build-logic/ownership/check.init.gradle" "-Pownership.home=$owners")
  fi

  python3 -c 'import os, sys; os.setsid(); os.execvp(sys.argv[1], sys.argv[1:])' \
    bash -c 'cd "$0" && exec ./gradlew "$@"' "$wt" ${checks[@]+"${checks[@]}"} \
    -Porg.gradle.java.installations.auto-detect=false -Porg.gradle.java.installations.auto-download=false \
    -Porg.gradle.java.installations.fromEnv=JAVA_HOME_17_X64,JAVA_HOME_21_X64,JAVA_HOME_25_X64 \
    -Pkotlin.compiler.execution.strategy=in-process "-Dorg.gradle.jvmargs=-Xmx4g -XX:MaxMetaspaceSize=4g" \
    --no-daemon --console=plain --init-script "$R/run-tests.init.gradle" "$@" < /dev/null 8>&- & # tests always execute
  RUN_PGID=$!
  local parent=$PPID rc=0
  # The ssh session going away must not leave Gradle running.
  ( exec 8>&-; while kill -0 "$RUN_PGID" 2>/dev/null; do kill -0 "$parent" 2>/dev/null || { stop_run "$RUN_PGID" "$harness" "$wt"; exit; }; sleep 5; done ) &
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
    --unpin) keep=unpin; shift ;;
    --artifact) [ $# -ge 2 ] && [[ "$2" == *=* ]] || die "--artifact <path in the tree>=<local file>"; artifacts+=("$2"); shift 2 ;;
    *) break ;;
  esac
done
[ $# -ge 3 ] && [ "$2" = -- ] || die "usage: PREPUSH_HOST=<ssh alias> $0 [--harness] [--keep|--unpin] [--artifact REL=LOCAL]... <git-ref> -- <gradle tasks and args>"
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
ssh "${ssh_opts[@]}" "$host" "ALIEN_ARTIFACTS=$(printf '%q' "${rels# }") GATE_OWNERSHIP=$(printf '%q' "${GATE_OWNERSHIP:-on}") ${ALIEN_RUN_WRAP:+$ALIEN_RUN_WRAP }bash $rdir/alien-run-$stamp.sh remote-run $rdir $sha $stamp $harness $keep $(printf '%q ' "$@")" < /dev/null || rc=$?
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
[ "$fetched" = 0 ] || ssh "${ssh_opts[@]}" "$host" "rm -rf $rdir/run-out/$short-$stamp" 2>/dev/null || true
exit "$rc"
