#!/usr/bin/env bash
# Runs Gradle tasks for one commit on the private Linux box, with the env of CI's Linux lanes
# (build-linux.yaml), so Linux-capable work leaves this Mac. Nothing is pushed to GitHub; a local,
# unpushed commit works.
#
#   PREPUSH_HOST=<ssh alias> scripts/alien-run.sh [--harness] <git-ref> -- <gradle tasks and args>
#
# The commit goes to a bare repo on the box and is checked out in a worktree of its own
# (~/<PREPUSH_REMOTE_DIR:-prepush>/run/<short sha>, kept warm for the next run of that commit). The
# log streams here; its first line names the commit and tree. Exit status is Gradle's. On a red,
# test reports, build/core-flight bundles and crash logs come back to
# ~/git/socket-ci-evidence/alien-run-<short sha>/. Every process started there dies with the run.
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

remote_run() { # <rdir> <sha> <run stamp> <harness: on|off> <gradle args...>
  local rdir="$1" sha="$2" stamp="$3" harness="$4"
  shift 4
  local R="$HOME/$rdir" wt out
  wt="$R/run/${sha:0:12}"
  out="$R/run-out/${sha:0:12}-$stamp" # per run: a later run never erases an earlier one's evidence
  [ -x "$R/jdks/21/bin/java" ] && [ -f "$R/certs/.generated" ] && [ -f "$R/run-tests.init.gradle" ] || die "run scripts/prepush.sh once first (it installs the JDKs and certs)"
  mkdir -p "$R/run" "$out"
  exec 8>"$wt.lock"
  flock -n 8 || die "another alien-run of ${sha:0:12} is running"
  if [ ! -e "$wt/.git" ]; then
    git -C "$R/repo.git" worktree prune
    git -C "$R/repo.git" worktree add -q --detach --force "$wt" "$sha"
  else
    git -C "$wt" checkout -q --force --detach "$sha" && git -C "$wt" clean -ffdq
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

  python3 -c 'import os, sys; os.setsid(); os.execvp(sys.argv[1], sys.argv[1:])' \
    bash -c 'cd "$0" && exec ./gradlew "$@"' "$wt" \
    -Porg.gradle.java.installations.auto-detect=false -Porg.gradle.java.installations.auto-download=false \
    -Porg.gradle.java.installations.fromEnv=JAVA_HOME_17_X64,JAVA_HOME_21_X64,JAVA_HOME_25_X64 \
    -Pkotlin.compiler.execution.strategy=in-process "-Dorg.gradle.jvmargs=-Xmx4g -XX:MaxMetaspaceSize=4g" \
    --no-daemon --console=plain --init-script "$R/run-tests.init.gradle" "$@" < /dev/null & # tests always execute
  local pgid=$! rc=0 parent=$PPID
  trap 'stop_run '"$pgid $harness $wt" EXIT INT TERM HUP PIPE
  # The ssh session going away must not leave Gradle running.
  ( while kill -0 "$pgid" 2>/dev/null; do kill -0 "$parent" 2>/dev/null || { stop_run "$pgid" "$harness" "$wt"; exit; }; sleep 5; done ) &
  wait "$pgid" || rc=$?
  if [ "$rc" -ne 0 ]; then
    ( cd "$wt" && find . \( -path '*/build/test-results' -o -path '*/build/reports/tests' -o -name core-flight -o -path '*/build/jvm-logs' \) \
        -type d -newer "$out/start" -prune -print 2>/dev/null; find . -maxdepth 3 -name 'hs_err_pid*.log' -newer "$out/start" -print ) |
      tar -czf "$out/evidence.tar.gz" -C "$wt" -T - 2>/dev/null || true
  fi
  return "$rc"
}

case "${1:-}" in
  remote-run) shift; remote_run "$@"; exit $? ;;
esac

harness=off
[ "${1:-}" != --harness ] || { harness=on; shift; }
[ $# -ge 3 ] && [ "$2" = -- ] || die "usage: PREPUSH_HOST=<ssh alias> $0 [--harness] <git-ref> -- <gradle tasks and args>"
[ -n "${PREPUSH_HOST:-}" ] || die "set PREPUSH_HOST to the ssh alias of the Linux box"
ref="$1"
shift 2
host="$PREPUSH_HOST" rdir="${PREPUSH_REMOTE_DIR:-prepush}"
sha=$(git rev-parse --verify "$ref^{commit}") || die "not a commit: $ref"
tree=$(git rev-parse "$sha^{tree}")
short=${sha:0:12}
ssh_opts=(-o BatchMode=yes -o ServerAliveInterval=30 -o ServerAliveCountMax=4 -o RemoteCommand=none -o RequestTTY=no)
echo "alien-run $sha tree $tree: ./gradlew $*"
ssh "${ssh_opts[@]}" "$host" true 2>/dev/null ||
  die "ssh $host failed without prompting (BatchMode) — a security-key touch may be needed; open a ControlMaster first"
ssh "${ssh_opts[@]}" "$host" "mkdir -p $rdir && { [ -d $rdir/repo.git ] || git init -q --bare $rdir/repo.git; } && cat > $rdir/alien-run.sh" < "$0"
git push -q --no-verify "$host:$rdir/repo.git" "+$sha:refs/alien-run/$short"
rc=0
stamp=$(date -u +%Y%m%dT%H%M%SZ)
ssh "${ssh_opts[@]}" "$host" "bash $rdir/alien-run.sh remote-run $rdir $sha $stamp $harness $(printf '%q ' "$@")" < /dev/null || rc=$?
if [ "$rc" -ne 0 ]; then
  evid="$HOME/git/socket-ci-evidence/alien-run-$short-$stamp"
  mkdir -p "$evid"
  ssh "${ssh_opts[@]}" "$host" "cat $rdir/run-out/$short-$stamp/evidence.tar.gz" 2>/dev/null | tar -xzf - -C "$evid" 2>/dev/null &&
    echo "evidence: $evid" || echo "no evidence bundle came back"
fi
exit "$rc"
