#!/usr/bin/env bash
# Runs Gradle on an exact COMMIT in its own temporary checkout, never in the caller's live folder, so the agent
# that asked for the gate keeps developing (editing, switching branches, building) while the gate runs.
#
#   scripts/gate-snapshot.sh [--repo <path>] [--host <ssh-host>] [--remote-repo <path>] [--keep] [--log <dir>] <commit> -- <gradle args...>
#   scripts/gate-snapshot.sh [--repo <path>] --remove <snapshot path>      (drop a --keep checkout)
#   scripts/gate-snapshot.sh [--repo <path>] [--host <ssh-host>] --sweep    (remove leftovers older than 2 hours)
#
# --repo         the repository to snapshot (default: the one holding this script). Works for socket, buffer, mqtt,
#                websocket: anything with a ./gradlew at its root.
# --host         auto (the default; GATE_SNAPSHOT_HOST sets another default): scripts/gate-host.sh picks the least busy machine
#                with a free slot among this Mac, the laptop and (for JVM-only tasks) alien, and says which and why; local: run
#                here; <ssh host>: run the gate on that host (the laptop) instead; see "Remote mode".
# --remote-repo  the clone on the host (default ~/git/<repo name>).
# --keep         leave the checkout in place when the run ends (its path is printed); drop it later with --remove.
# --log          where evidence goes (default <repo>/../gate-snapshot-logs/<sha12>-<stamp>).
#
# What happens:
#   1. `git worktree add --detach` of <commit> under the snapshot root: /private/tmp/claude-501/gate-snapshots on
#      macOS, else ${XDG_RUNTIME_DIR:-/tmp}/gate-snapshots (GATE_SNAPSHOT_ROOT overrides). Folder: <repo>-<sha12>-<stamp>.
#   2. `nice -n 15 ./gradlew <args>` there, adding --build-cache with scripts/gate-build-cache.init.gradle (compile, cinterop, link
#      and generation tasks may come from the cache; test, lint, ABI and check tasks never do; GATE_SNAPSHOT_BUILD_CACHE=off
#      gives the old --no-build-cache), --no-scan --no-watch-fs --max-workers=4 unless the args already carry that option
#      (or its positive form). Before Gradle starts, scripts/native-cache.sh restores the quiche natives an earlier checkout
#      built with the same inputs and toolchain, and after a green run it saves this checkout's (GATE_NATIVE_CACHE=off skips). ANDROID_HOME defaults to ~/Library/Android/sdk.
#   3. On ANY exit (success, failure, INT, TERM): test reports, test results, build/core-flight bundles, problem
#      reports, hs_err / replay logs and the Gradle log are copied to the log dir; one summary line is printed
#      (commit, tasks, result, duration, log path); the exit status is Gradle's (130 / 143 for INT / TERM).
#   4. The checkout is removed with `git worktree remove --force` and `git worktree prune`, but only if it sits
#      directly under the snapshot root with a gate-snapshot name; any other path is refused.
#
# Cleanup: a gate never runs `gradlew --stop` (that kills every agent's daemons). It starts Gradle with
# -Dorg.gradle.daemon.idletimeout=600000, so a daemon started for a snapshot exits after 10 idle minutes; the
# Gradle/Kotlin daemon pids that appeared during the run (a process listing before/after, as jps -l is slow under load) are printed in the summary, never
# killed. Build outputs live in the checkout and go with it. --sweep (also run at the start of every gate, and on
# the host's side of a remote gate) removes, under the snapshot root only, checkouts / transfer folders / evidence
# copies older than 2 hours (GATE_SNAPSHOT_SWEEP_MIN overrides, in minutes) whose repo+sha lock is free.
# The summary ends with "left behind: N worktrees, N bundles", checked after cleanup.
#
# Concurrency: one lock per repo+sha (flock, else a python fcntl helper). A second gate of the same commit waits
# for the first; different commits run in parallel. Agents run one gate at a time. Every gate takes one of the machine's slots (n slot
# files under the root, tried in turn) and waits while all are taken: 8, or GATE_SNAPSHOT_SLOTS=<n>; remote mode sets it to 4
# (GATE_SNAPSHOT_REMOTE_SLOTS overrides). Then it waits for ROOM, which is measured (gate-load.sh): 25 % of the CPU idle, 40 % while a CI
# job of another project runs on the machine, in two readings in a row. One gate starts a minute (GATE_START_GAP_S), so that the next one
# measures the load of the last. Gradle runs at nice 15. A gate that runs already is left alone.
# Disk guard: refuses to start with under GATE_SNAPSHOT_MIN_GB (default 20) GB free on the snapshot root.
# Never touches the caller's working tree, index or branches (the commit is only read).
#
# Remote mode (--host): the commit may be unpushed, so a pack of its objects (thin against our remote-tracking
# refs, full if the host lacks the base) is copied to <remote root>/.transfer and indexed into the host clone's
# object store (no branch, worktree or ref there is touched). This script is copied next to it and run THERE in the
# local mode above, with the remote root /private/tmp/claude-501/gate-snapshots (GATE_SNAPSHOT_REMOTE_ROOT
# overrides), a 40 GB disk guard, and at most 4 gates at once per host. Evidence is streamed back into --log; then
# the remote worktree, evidence copy, script and pack are removed (only those exact paths, only under the remote
# root). The summary prints the host's df before and after. Tasks containing "Browser" are refused (no browser or
# Karma on the laptop). An INT/TERM here stops the remote gate by its exact pid.
#
# A Mac compiles nothing of linuxMain, so a gate that auto sends to a Mac brings the LINUX COMPILE of the same commit with it: every
# module's main and test sources for linuxX64, on alien, when a lane of its is free at that moment. The gate is red when either is. No free
# lane: it says so and goes on without. Not for a gate that only checks text (ktlint, detekt), nor for a commit whose Linux compile passed
# before, nor when GATE_HOSTS leaves alien out. GATE_LINUX_COMPILE=0 turns it off.
# shellcheck disable=SC2029,SC2329,SC2155
set -uo pipefail

die() { echo "gate-snapshot: $*" >&2; exit 2; }

here="$(cd "$(dirname "$0")" && pwd)"
self="$here/$(basename "$0")"
repo="" keep=0 logdir="" remove_path="" host="" remote_repo="" sweep=0
while [ $# -gt 0 ]; do
  case "$1" in
    --repo) [ $# -ge 2 ] || die "--repo needs a path"; repo="$2"; shift 2 ;;
    --host) [ $# -ge 2 ] || die "--host needs an ssh host"; host="$2"; shift 2 ;;
    --remote-repo) [ $# -ge 2 ] || die "--remote-repo needs a path"; remote_repo="$2"; shift 2 ;;
    --keep) keep=1; shift ;;
    --sweep) sweep=1; shift ;;
    --log) [ $# -ge 2 ] || die "--log needs a directory"; logdir="$2"; shift 2 ;;
    --remove) [ $# -ge 2 ] || die "--remove needs a path"; remove_path="$2"; shift 2 ;;
    --) break ;;
    -*) die "unknown option $1" ;;
    *) break ;;
  esac
done

[ -n "$repo" ] || repo="$here/.."
repo="$(cd "$repo" 2>/dev/null && git rev-parse --show-toplevel 2>/dev/null)" || die "not a git repository: ${repo:-?}"
repo="$(cd "$repo" && pwd -P)"
# The name of the repository, not of this checkout (a linked worktree's folder is named for its branch).
common="$(git -C "$repo" rev-parse --path-format=absolute --git-common-dir 2>/dev/null)" || common="$repo/.git"
repo_name="$(basename "$(dirname "$common")")"

if [ "$(uname -s)" = Darwin ]; then
  default_root=/private/tmp/claude-501/gate-snapshots
else
  default_root="${XDG_RUNTIME_DIR:-/tmp}/gate-snapshots"
fi

# ---------------------------------------------------------------------------------------------- remote mode
run_remote() { # <sha> <gradle args...>
  local sha="$1"; shift
  local sha12 stamp rroot rhome rrepo xfer rlog rpid start code=0 df_before df_after a q ssh_pid interrupted=""
  sha12="$(printf '%s' "$sha" | cut -c1-12)"
  for a in "$@"; do
    case "$a" in *[Bb]rowser*) die "refusing task/arg '$a' on a remote host: no browser or Karma tasks there" ;; esac
  done
  stamp="$(date +%Y%m%d-%H%M%S)-$$"
  rroot="${GATE_SNAPSHOT_REMOTE_ROOT:-/private/tmp/claude-501/gate-snapshots}"
  case "$rroot" in /*) ;; *) die "remote root must be absolute" ;; esac
  rhome="$(ssh "$host" 'printf %s "$HOME"')" || die "cannot reach $host"
  rrepo="${remote_repo:-$rhome/git/$repo_name}"
  ssh "$host" "git -C $(printf %q "$rrepo") rev-parse --git-dir" >/dev/null 2>&1 || die "$host has no git clone at $rrepo (use --remote-repo)"
  [ -n "$logdir" ] || logdir="$repo/../gate-snapshot-logs/$sha12-$stamp"
  mkdir -p "$logdir" || die "cannot create $logdir"
  logdir="$(cd "$logdir" && pwd -P)"
  xfer="$rroot/.transfer/$repo_name-$sha12-$stamp"
  rlog="$rroot/gate-log-$repo_name-$sha12-$stamp"
  start="$(date +%s)"
  q="$(printf %q "$rroot")"
  ssh "$host" "mkdir -p $(printf %q "$xfer")" || die "cannot create $xfer on $host"
  df_before="$(ssh "$host" "df -Pk $q | awk 'NR==2 {printf \"%d GB free\", \$4/1024/1024}'" 2>/dev/null)"

  # Objects: skip when the host holds the commit COMPLETE (every tree and blob; a bare commit object is not enough,
  # a pack that omitted shared objects leaves one that passes cat-file -e); else a thin pack against only the
  # remote-tracking tips the host really has, then a full one.
  if ! host_complete; then
    local tips have pack="$logdir/.objects.pack"
    tips="$(git -C "$repo" for-each-ref --format='%(objectname)' refs/remotes | sort -u)"
    have=""
    if [ -n "$tips" ]; then
      # One ssh round: which tips does the host have as commits.
      have="$(printf '%s\n' "$tips" | ssh "$host" "git -C $(printf %q "$rrepo") cat-file --batch-check" 2>/dev/null | awk '$2 == "commit" {print "^" $1}')"
    fi
    { echo "$sha"; [ -z "$have" ] || echo "$have"; } | git -C "$repo" pack-objects --revs --thin --stdout >"$pack" 2>/dev/null
    scp -q "$pack" "$host:$xfer/objects.pack" && \
      ssh "$host" "cd $(printf %q "$rrepo") && git index-pack --stdin --fix-thin <$(printf %q "$xfer")/objects.pack >/dev/null" 2>/dev/null
    if ! host_complete; then
      echo "gate-snapshot: host lacks objects of the thin pack's base; sending the full history"
      echo "$sha" | git -C "$repo" pack-objects --revs --stdout >"$pack" 2>/dev/null
      scp -q "$pack" "$host:$xfer/objects.pack" && \
        ssh "$host" "cd $(printf %q "$rrepo") && git index-pack --stdin <$(printf %q "$xfer")/objects.pack >/dev/null" 2>/dev/null
    fi
    rm -f "$pack"
    host_complete || { remote_cleanup; die "could not get a complete $sha12 onto $host"; }
  fi
  { scp -q "$self" "$host:$xfer/gate-snapshot.sh" && scp -q "$here/gate-load.sh" "$host:$xfer/gate-load.sh" && scp -q "$here/native-cache.sh" "$host:$xfer/native-cache.sh" && scp -q "$here/gate-build-cache.init.gradle" "$host:$xfer/gate-build-cache.init.gradle" && { [ ! -f "$here/gate-lint-linux.init.gradle" ] || scp -q "$here/gate-lint-linux.init.gradle" "$host:$xfer/gate-lint-linux.init.gradle"; }; } || { remote_cleanup; die "cannot copy the script to $host"; }

  # A non-login ssh shell has a bare PATH, so cargo (rustup's, which has the Apple and Android targets) and node are
  # not found there. Add the usual install folders that exist on the host, before what PATH already holds.
  local add_path='for d in /opt/homebrew/bin "$(ls -d "$HOME"/.nvm/versions/node/*/bin 2>/dev/null | sort -V | tail -1)" "$HOME/.cargo/bin" /opt/homebrew/opt/rustup/bin; do [ -n "$d" ] && [ -d "$d" ] && PATH="$d:$PATH"; done; export PATH; '
  local cmd="${add_path}echo \$\$ >$(printf %q "$xfer")/pid; exec env GATE_SNAPSHOT_ROOT=$q GATE_SNAPSHOT_MIN_GB=40 GATE_SNAPSHOT_SLOTS=${GATE_SNAPSHOT_REMOTE_SLOTS:-4} bash $(printf %q "$xfer")/gate-snapshot.sh --host local --repo $(printf %q "$rrepo") --log $(printf %q "$rlog")"
  [ "$keep" -eq 0 ] || cmd="$cmd --keep"
  cmd="$cmd $sha --"
  for a in "$@"; do cmd="$cmd $(printf %q "$a")"; done
  ssh "$host" "$cmd" &
  ssh_pid=$!
  trap 'interrupted=130; rpid="$(ssh "$host" "cat $(printf %q "$xfer")/pid" 2>/dev/null)"; case "$rpid" in ""|*[!0-9]*) ;; *) ssh "$host" "kill -TERM $rpid" 2>/dev/null ;; esac' INT
  trap 'interrupted=143; rpid="$(ssh "$host" "cat $(printf %q "$xfer")/pid" 2>/dev/null)"; case "$rpid" in ""|*[!0-9]*) ;; *) ssh "$host" "kill -TERM $rpid" 2>/dev/null ;; esac' TERM
  # wait is interrupted by a trapped signal; keep waiting until the ssh really ended.
  while :; do wait "$ssh_pid" 2>/dev/null; code=$?; kill -0 "$ssh_pid" 2>/dev/null || break; done
  [ -z "$interrupted" ] || code="$interrupted"
  trap - INT TERM

  # Evidence back, then cleanup of exactly what we made.
  mkdir -p "$logdir"
  ssh "$host" "[ -d $(printf %q "$rlog") ] && tar -C $(printf %q "$rlog") -cf - ." 2>/dev/null | tar -C "$logdir" -xf - 2>/dev/null
  remote_cleanup
  df_after="$(ssh "$host" "df -Pk $q | awk 'NR==2 {printf \"%d GB free\", \$4/1024/1024}'" 2>/dev/null)"
  local result="PASS" lw lb
  [ "$code" -eq 0 ] || result="FAIL($code)"
  lw="$(ssh "$host" "find $q -maxdepth 1 -name $(printf %q "$repo_name-$sha12-*") 2>/dev/null | wc -l" | tr -d ' ')"
  lb="$(ssh "$host" "find $(printf %q "$xfer") $(printf %q "$rlog") -maxdepth 0 2>/dev/null | wc -l" | tr -d ' ')"
  echo "gate-snapshot: host=$host commit=$sha12 tasks=\"$*\" result=$result duration=$(($(date +%s) - start))s log=$logdir host-df-before=\"$df_before\" host-df-after=\"$df_after\" left behind: $lw worktrees, $lb bundles"
  exit "$code"
}

host_complete() { # the host clone holds $sha with every object reachable from it: rev-list prints no "?" line
  ssh "$host" "out=\$(git -C $(printf %q "$rrepo") rev-list --objects --missing=print $sha 2>/dev/null) || exit 1; if printf '%s\n' \"\$out\" | grep -q '^?'; then exit 1; fi; exit 0" 2>/dev/null
}

remote_cleanup() { # removes our transfer folder and evidence copy on the host, only under the remote root
  case "$xfer" in "$rroot"/.transfer/"$repo_name"-*) ssh "$host" "rm -rf $(printf %q "$xfer")" 2>/dev/null ;; esac
  case "$rlog" in "$rroot"/gate-log-"$repo_name"-*) ssh "$host" "rm -rf $(printf %q "$rlog")" 2>/dev/null ;; esac
}

# ---------------------------------------------------------------------------------------------- local mode
root="${GATE_SNAPSHOT_ROOT:-$default_root}"

# Removes one of OUR checkouts: directly under the root, named <something>-<sha12>-<stamp>, a registered worktree.
safe_remove() { # <path>
  local p="$1" parent base
  [ -d "$p" ] || { echo "gate-snapshot: nothing at $p"; return 0; }
  parent="$(cd "$p/.." && pwd -P)"
  base="$(basename "$p")"
  case "$base" in
    *-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9]*) ;;
    *) echo "gate-snapshot: refusing to remove $p (not a gate-snapshot folder name)" >&2; return 3 ;;
  esac
  if [ ! -d "$root" ] || [ "$parent" != "$(cd "$root" && pwd -P)" ]; then
    echo "gate-snapshot: refusing to remove $p (not directly under $root)" >&2
    return 3
  fi
  if [ -L "$p" ]; then echo "gate-snapshot: refusing to remove $p (a symlink)" >&2; return 3; fi
  git -C "$repo" worktree remove --force "$parent/$base" 2>/dev/null || rm -rf "${parent:?}/$base"
  git -C "$repo" worktree prune
  return 0
}

lock_free() { # <folder base name>: no gate of that repo+sha holds its lock
  local n lf
  n="$(printf '%s' "$1" | sed -E 's/-[0-9]+-[0-9]+-[0-9]+$//')"
  lf="$root/.locks/$n.lock"
  [ -f "$lf" ] || return 0
  python3 - "$lf" <<'PY' 2>/dev/null
import fcntl, sys
f = open(sys.argv[1])
try:
    fcntl.flock(f, fcntl.LOCK_EX | fcntl.LOCK_NB)
except OSError:
    sys.exit(1)
PY
}

sweep_root() { # removes our leftovers older than the age, under the root only
  local age="${GATE_SNAPSHOT_SWEEP_MIN:-120}" d base n=0
  [ -d "$root" ] || return 0
  for d in "$root"/"$repo_name"-* "$root"/.transfer/* "$root"/gate-log-*; do
    [ -d "$d" ] && [ ! -L "$d" ] || continue
    [ -n "$(find "$d" -maxdepth 0 -mmin +"$age" 2>/dev/null)" ] || continue
    base="$(basename "$d")"
    case "$base" in gate-log-*) base="${base#gate-log-}" ;; esac
    case "$base" in
      *-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9]*) ;;
      *) continue ;;
    esac
    lock_free "$base" || continue
    rm -rf "${d:?}" && n=$((n + 1))
  done
  git -C "$repo" worktree prune 2>/dev/null
  [ "$n" -eq 0 ] || echo "gate-snapshot: swept $n leftover folder(s) under $root"
  return 0
}

if [ "$sweep" -eq 1 ]; then
  if [ -n "$host" ]; then
    rroot="${GATE_SNAPSHOT_REMOTE_ROOT:-/private/tmp/claude-501/gate-snapshots}"
    rhome="$(ssh "$host" 'printf %s "$HOME"')" || die "cannot reach $host"
    rrepo="${remote_repo:-$rhome/git/$repo_name}"
    ssh "$host" "mkdir -p $(printf %q "$rroot")/.transfer"
    xs="$rroot/.transfer/sweep-$$.sh"
    scp -q "$self" "$host:$xs" || die "cannot copy the script to $host"
    ssh "$host" "GATE_SNAPSHOT_ROOT=$(printf %q "$rroot") bash $(printf %q "$xs") --repo $(printf %q "$rrepo") --sweep; rm -f $(printf %q "$xs")"
    exit $?
  fi
  root="${GATE_SNAPSHOT_ROOT:-$default_root}"
  mkdir -p "$root" && root="$(cd "$root" && pwd -P)"
  sweep_root
  exit 0
fi

if [ -n "$remove_path" ]; then
  safe_remove "$remove_path"
  exit $?
fi

[ $# -ge 1 ] || die "usage: gate-snapshot.sh [--repo <path>] [--host <ssh-host>] [--keep] [--log <dir>] <commit> -- <gradle args...>"
commit_in="$1"; shift
[ "${1:-}" = "--" ] || die "expected '--' after the commit, then the Gradle arguments"
shift
[ $# -ge 1 ] || die "no Gradle arguments after '--'"

sha="$(git -C "$repo" rev-parse --verify "$commit_in^{commit}" 2>/dev/null)" || die "unknown commit: $commit_in"
sha12="$(printf '%s' "$sha" | cut -c1-12)"

# --host auto (the default): gate-host.sh chooses the machine; "local" means here, alien-A / alien-B the Linux box's lanes.
[ -n "$host" ] || host="${GATE_SNAPSHOT_HOST:-auto}"
alien_lane="" auto=0
# --host alien names the Linux box, whose gates run inside its lanes (A, B, C) with the box's own paths: it takes the same
# lane choice as auto, limited to that one machine. (A plain remote copy would create this Mac's /private/... over there.)
only_hosts=""
[ "$host" != auto ] || auto=1
if [ "$host" = "${GATE_ALIEN_HOST:-alien}" ] && [ -x "$here/gate-host.sh" ]; then
  only_hosts="$host"; host=auto
fi
if [ "$host" = auto ]; then
  if [ -x "$here/gate-host.sh" ]; then
    while :; do
      out="$(GATE_HOSTS="${only_hosts:-${GATE_HOSTS:-}}" "$here/gate-host.sh" "$@")"; rc=$?
      case "$rc" in
        0) break ;;
        3) echo "gate-snapshot: every machine that can run these tasks is full; waiting"; sleep "${GATE_SNAPSHOT_SLOT_POLL:-10}" ;;
        *) die "no machine can run these tasks: ${out#*why=}" ;;
      esac
    done
    choice="${out#choice=}"; choice="${choice%% *}"
    echo "gate-snapshot: auto chose ${choice}: ${out#*why=}"
    case "$choice" in
      alien-A|alien-B|alien-C) alien_lane="${choice#alien-}"; host="${GATE_ALIEN_HOST:-alien}" ;;
      local) host="" ;;
      *) host="$choice" ;;
    esac
  else
    host=""
  fi
elif [ "$host" = local ]; then
  host=""
fi

linux_compile_wanted() { # <gradle args...>: this gate goes to a Mac, compiles something, and alien may be asked
  local a
  [ "$auto" -eq 1 ] && [ -z "$alien_lane" ] && [ "${GATE_LINUX_COMPILE:-1}" != 0 ] || return 1
  case " ${GATE_HOSTS:-${GATE_ALIEN_HOST:-alien}} " in *" ${GATE_ALIEN_HOST:-alien} "*) ;; *) return 1 ;; esac
  for a in "$@"; do
    case "$a" in -*) ;; *[tT]est | *[tT]est[A-Z]* | *[tT]ests | *compile* | *link* | *:check | check | *build | *assemble) return 0 ;; esac
  done
  return 1
}

# Runs this gate and the Linux compile side by side, each as a run of this script, and gives one answer.
run_with_linux_compile() { # <sha> <gradle args...>
  local sha="$1" gate linux code=0 lcode=0 stopped="" again=(--repo "$repo") passed; shift
  passed="${GATE_SNAPSHOT_ROOT:-$default_root}/.linux-compile/$repo_name-$(git -C "$repo" rev-parse "$sha^{tree}")"
  if [ -e "$passed" ]; then echo "gate-snapshot: linux compile: passed before for these sources"; return 0; fi
  if ! GATE_HOSTS="${GATE_ALIEN_HOST:-alien}" "$here/gate-host.sh" compileKotlinLinuxX64 >/dev/null 2>&1; then
    echo "gate-snapshot: linux compile: NOT RUN, no lane of the Linux box is free. Before a push of an assembled branch: gate-snapshot.sh --host ${GATE_ALIEN_HOST:-alien} $sha12 -- compileKotlinLinuxX64 compileTestKotlinLinuxX64"
    return 0
  fi
  stamp="$(date +%Y%m%d-%H%M%S)-$$"
  [ -n "$logdir" ] || logdir="$repo/../gate-snapshot-logs/$sha12-$stamp"
  mkdir -p "$logdir/linux-compile" || die "cannot create $logdir"
  logdir="$(cd "$logdir" && pwd -P)"
  [ "$keep" -eq 0 ] || again+=(--keep)
  [ -z "$remote_repo" ] || again+=(--remote-repo "$remote_repo")
  echo "gate-snapshot: linux compile: runs beside this gate, log=$logdir/linux-compile"
  GATE_LINUX_COMPILE=0 bash "$self" --repo "$repo" --host "${GATE_ALIEN_HOST:-alien}" --log "$logdir/linux-compile" "$sha" -- \
    compileKotlinLinuxX64 compileTestKotlinLinuxX64 --continue --no-daemon --no-scan --no-watch-fs >"$logdir/linux-compile/run.log" 2>&1 &
  linux=$!
  GATE_LINUX_COMPILE=0 bash "$self" "${again[@]}" --host "${host:-local}" --log "$logdir" "$sha" -- "$@" &
  gate=$!
  trap 'stopped=130; kill -TERM "$gate" "$linux" 2>/dev/null' INT
  trap 'stopped=143; kill -TERM "$gate" "$linux" 2>/dev/null' TERM
  while :; do wait "$gate" 2>/dev/null; code=$?; kill -0 "$gate" 2>/dev/null || break; done
  while :; do wait "$linux" 2>/dev/null; lcode=$?; kill -0 "$linux" 2>/dev/null || break; done
  trap - INT TERM
  [ -z "$stopped" ] || exit "$stopped"
  if [ "$lcode" -eq 0 ]; then
    mkdir -p "${passed%/*}" && : >"$passed"
  else
    grep -aE '^e: |went wrong|error:' "$logdir/linux-compile/run.log" | sort -u | head -20
  fi
  echo "gate-snapshot: both: gate=$([ "$code" -eq 0 ] && echo PASS || echo "FAIL($code)") linux-compile=$([ "$lcode" -eq 0 ] && echo PASS || echo "FAIL($lcode)") log=$logdir"
  [ "$code" -ne 0 ] || code="$lcode"
  exit "$code"
}
if linux_compile_wanted "$@"; then run_with_linux_compile "$sha" "$@"; fi

run_alien() { # <lane A|B|C> <sha> <gradle args...>: alien-run.sh inside the box's gate lane (its lock and CPU set)
  local lane="$1" sha="$2"; shift 2
  local wrap start code=0 pid ainterrupted=""
  case "$lane" in
    A) wrap='flock ~/prepush/lock taskset -c 0-3,12-15' ;;
    B) wrap='flock ~/prepush/lock2 taskset -c 16-23' ;;
    C) wrap='flock ~/prepush/lock3 taskset -c 4-11' ;;
  esac
  stamp="$(date +%Y%m%d-%H%M%S)-$$"
  [ -n "$logdir" ] || logdir="$repo/../gate-snapshot-logs/$sha12-$stamp"
  mkdir -p "$logdir" || die "cannot create $logdir"
  logdir="$(cd "$logdir" && pwd -P)"
  start="$(date +%s)"
  (cd "$repo" && exec env PREPUSH_HOST="$host" ALIEN_RUN_WRAP="$wrap" "$here/alien-run.sh" "$sha" -- "$@") > >(tee "$logdir/gradle.log") 2>&1 &
  pid=$!
  trap 'ainterrupted=130; kill -TERM "$pid" 2>/dev/null' INT
  trap 'ainterrupted=143; kill -TERM "$pid" 2>/dev/null' TERM
  while :; do wait "$pid" 2>/dev/null; code=$?; kill -0 "$pid" 2>/dev/null || break; done
  trap - INT TERM
  [ -z "$ainterrupted" ] || code="$ainterrupted"
  sleep 0.2
  echo "gate-snapshot: host=$host lane=$lane commit=$sha12 tasks=\"$*\" result=$([ "$code" -eq 0 ] && echo PASS || echo "FAIL($code)") duration=$(($(date +%s) - ${start}))s log=$logdir"
  exit "$code"
}
if [ -n "$alien_lane" ]; then run_alien "$alien_lane" "$sha" "$@"; fi

if [ -n "$host" ]; then run_remote "$sha" "$@"; fi

mkdir -p "$root" || die "cannot create $root"
root="$(cd "$root" && pwd -P)"

min_gb="${GATE_SNAPSHOT_MIN_GB:-20}"
free_kb="$(df -Pk "$root" | awk 'NR==2 {print $4}')"
case "$free_kb" in ''|*[!0-9]*) die "cannot read free space of $root" ;; esac
if [ "$free_kb" -lt $((min_gb * 1024 * 1024)) ]; then
  die "only $((free_kb / 1024 / 1024)) GB free on $root; a gate needs at least $min_gb GB. Free space, or remove old checkouts with --remove."
fi

stamp="$(date +%Y%m%d-%H%M%S)-$$"
wt="$root/$repo_name-$sha12-$stamp"
[ -n "$logdir" ] || logdir="$repo/../gate-snapshot-logs/$sha12-$stamp"
mkdir -p "$logdir" || die "cannot create $logdir"
logdir="$(cd "$logdir" && pwd -P)"
tasks="$*"

# Lock per repo+sha, then one of the machine's slots under the root, then room on the machine.
slots="${GATE_SNAPSHOT_SLOTS:-8}"
case "$slots" in *[!0-9]* | 0*) die "GATE_SNAPSHOT_SLOTS must be a number from 1, not '$slots'" ;; esac
mkdir -p "$root/.locks"
sweep_root
exec 9>"$root/.locks/$repo_name-$sha12.lock"
# Say so when the lock is held: a caller (and the test) can tell "waiting for the same commit's gate" from "not started".
if command -v flock >/dev/null 2>&1; then
  flock -n 9 || { echo "gate-snapshot: another gate of $sha12 is running; waiting for its lock"; flock 9; }
else
  python3 -c 'import fcntl; fcntl.flock(9, fcntl.LOCK_EX | fcntl.LOCK_NB)' 2>/dev/null ||
    { echo "gate-snapshot: another gate of $sha12 is running; waiting for its lock"; python3 -c 'import fcntl; fcntl.flock(9, fcntl.LOCK_EX)'; }
fi
while :; do
  i=0 got=0
  while [ "$i" -lt "$slots" ]; do
    exec 8>"$root/.locks/slot-$i.lock"
    if python3 -c 'import fcntl; fcntl.flock(8, fcntl.LOCK_EX | fcntl.LOCK_NB)' 2>/dev/null; then got=1; break; fi
    exec 8>&-
    i=$((i + 1))
  done
  [ "$got" -eq 1 ] && break
  echo "gate-snapshot: all $slots gate slots busy; waiting"
  sleep "${GATE_SNAPSHOT_SLOT_POLL:-10}"
done

# One gate at a time measures, and keeps the start lock for a while after it started.
exec 7>"$root/.locks/start.lock"
python3 -c 'import fcntl; fcntl.flock(7, fcntl.LOCK_EX | fcntl.LOCK_NB)' 2>/dev/null ||
  { echo "gate-snapshot: another gate is about to start or has just started; waiting"; python3 -c 'import fcntl; fcntl.flock(7, fcntl.LOCK_EX)'; }
room=0 said=0
while [ "$room" -lt 2 ]; do
  reading="$("${GATE_LOAD:-$here/gate-load.sh}" "${GATE_LOAD_SECONDS:-5}")"
  idle="$(sed -n 's/.*idle=\([0-9]*\).*/\1/p' <<<"$reading")" need="$(sed -n 's/.*need=\([0-9]*\).*/\1/p' <<<"$reading")"
  if [ -n "$idle" ] && [ "$idle" -ge "${need:-25}" ]; then room=$((room + 1)); continue; fi
  room=0
  if [ "$said" -eq 0 ]; then
    ci=""; case "$reading" in *ci=1*) ci=" while a CI job of another project runs here" ;; esac
    echo "gate-snapshot: no room on this machine: ${idle:-?} % of the CPU is idle, a gate starts at ${need:-25} %$ci; waiting"
    said=1
  fi
  sleep "${GATE_ROOM_POLL:-15}"
done
# The sleeper holds the start lock and nothing else: not this gate's slot and commit lock, nor its caller's output.
( sleep "${GATE_START_GAP_S:-60}" ) </dev/null >/dev/null 2>&1 8>&- 9>&- &
exec 7>&-

daemons() { ps -axo pid=,command= 2>/dev/null | awk '/org.gradle.launcher.daemon.bootstrap.GradleDaemon|KotlinCompileDaemon/ && !/awk/ {print $1}' | sort; }
daemons_before="$(daemons)"
start="$(date +%s)"
gradle_pid="" tee_pid="" status=x made_wt=0 interrupted=""

kill_tree() { # <pid>: exact pids only, children first
  local p="$1" c
  for c in $(pgrep -P "$p" 2>/dev/null); do kill_tree "$c"; done
  kill "$p" 2>/dev/null || true
}

works_here() { # <pid>: its working directory is this snapshot's checkout or below it
  local d here
  here="$(cd "$wt" 2>/dev/null && pwd -P)" && [ -n "$here" ] || return 1
  if [ -e "/proc/$1/cwd" ]; then d="$(readlink "/proc/$1/cwd" 2>/dev/null)"
  else d="$(lsof -a -p "$1" -d cwd -Fn 2>/dev/null | sed -n 's/^n//p' | head -1)"; fi
  case "$d/" in "$here"/*) return 0 ;; *) return 1 ;; esac
}

# Stops what this snapshot started and nothing else, by exact pid: the Gradle client tree, a daemon that works in this checkout,
# and any process whose command line names this snapshot's checkout (test workers of a daemon that was already running).
stop_snapshot_processes() {
  local p
  [ -z "$gradle_pid" ] || kill_tree "$gradle_pid"
  [ -n "$wt" ] || return 0
  # A daemon that appeared since may be another gate's: only one that works in this checkout is this snapshot's (a Gradle daemon changes
  # to the directory of the build it runs). One that is idle again ends by itself.
  for p in $(comm -13 <(printf '%s\n' "$daemons_before") <(daemons)); do
    if works_here "$p"; then kill_tree "$p"; fi
  done
  for p in $(ps -axo pid=,command= 2>/dev/null | awk -v w="$wt/" 'index($0, w) && !/awk/ {print $1}'); do
    [ "$p" = "$$" ] || kill "$p" 2>/dev/null || true
  done
}

collect_evidence() {
  [ "$made_wt" -eq 1 ] && [ -d "$wt" ] || return 0
  local f rel
  while IFS= read -r -d '' f; do
    rel="${f#"$wt"/}"
    mkdir -p "$logdir/evidence/$(dirname "$rel")"
    cp -R "$f" "$logdir/evidence/$rel" 2>/dev/null || true
  done < <(find "$wt" \( -name .git -o -name node_modules -o -name .gradle \) -prune -o \
    \( -type d \( -path '*/build/reports' -o -path '*/build/test-results' -o -path '*/build/core-flight' \) -prune -print0 \) -o \
    \( -type f \( -name 'hs_err_pid*.log' -o -name 'replay_pid*.log' -o -name '*.mdmp' -o -name 'core.[0-9]*' \) -print0 \) )
}

finish() {
  local code=$?
  trap '' INT TERM
  if [ -n "$gradle_pid" ] && kill -0 "$gradle_pid" 2>/dev/null; then kill_tree "$gradle_pid"; wait "$gradle_pid" 2>/dev/null; fi
  if [ -n "$tee_pid" ]; then wait "$tee_pid" 2>/dev/null; fi
  if [ -n "$interrupted" ]; then code="$interrupted"; elif [ "$status" != "x" ]; then code="$status"; fi
  collect_evidence
  local result="PASS" new_daemons left=0
  [ "$code" -eq 0 ] || result="FAIL($code)"
  [ "${hung:-0}" -eq 0 ] || result="FAIL(hang)"
  new_daemons="$(comm -13 <(printf '%s\n' "$daemons_before") <(daemons) | tr '\n' ',' | sed 's/,$//')"
  if [ "$keep" -eq 1 ] && [ "$made_wt" -eq 1 ]; then
    echo "gate-snapshot: kept $wt (drop it with: $0 --repo $repo --remove $wt)"
  elif [ "$made_wt" -eq 1 ]; then
    safe_remove "$wt" || true
  fi
  [ -d "$wt" ] && left=1
  echo "gate-snapshot: commit=$sha12 tasks=\"$tasks\" result=$result duration=$(($(date +%s) - start))s free-at-start=$((free_kb / 1024 / 1024))GB daemons-started=[${new_daemons}] (idle-exit 10 min) log=$logdir left behind: $left worktrees, 0 bundles"
  exit "$code"
}
trap finish EXIT
trap 'interrupted=130; exit 130' INT
trap 'interrupted=143; exit 143' TERM

if ! git -C "$repo" worktree add --detach "$wt" "$sha" >"$logdir/worktree-add.log" 2>&1; then
  cat "$logdir/worktree-add.log" >&2
  status=1
  exit 1
fi
made_wt=1

args=("$@")
has() { # <option>...: is it (or --opt=value) among the args
  local a p
  for a in "${args[@]}"; do for p in "$@"; do case "$a" in "$p"|"$p"=*) return 0 ;; esac; done; done
  return 1
}
extra=()
if [ "${GATE_SNAPSHOT_BUILD_CACHE:-on}" = off ] || [ ! -f "$here/gate-build-cache.init.gradle" ]; then
  has --build-cache --no-build-cache || extra+=(--no-build-cache)
else
  has --no-build-cache || extra+=(--init-script "$here/gate-build-cache.init.gradle")
  has --build-cache --no-build-cache || extra+=(--build-cache)
fi
# The Linux and Windows source sets are linted by no task on a Mac (the ktlint plugin registers none there): the lint of
# them comes first, so a long line in a linuxMain file is red within a minute and not 40 minutes into CI. On Linux the
# build's own tasks cover those sources. GATE_LINT_LINUX=off skips it.
if [ "$(uname -s)" = Darwin ] && [ "${GATE_LINT_LINUX:-on}" != off ] && [ -f "$here/gate-lint-linux.init.gradle" ]; then
  extra+=(--init-script "$here/gate-lint-linux.init.gradle")
  # The task is the init script's, so a caller that names it gets the script too (naming it alone used to fail "Task not found").
  has ktlintLinuxMingwCheck || args=(ktlintLinuxMingwCheck "${args[@]}")
fi
if [ "${GATE_NATIVE_CACHE:-}" != off ] && [ -x "$here/native-cache.sh" ]; then
  "$here/native-cache.sh" restore "$wt" "$logdir/native-cache.key" 2>&1 | tee -a "$logdir/native-cache.log"
fi
has --scan --no-scan || extra+=(--no-scan)
has --watch-fs --no-watch-fs || extra+=(--no-watch-fs)
has --max-workers || extra+=(--max-workers=4)
has -Dorg.gradle.daemon.idletimeout || extra+=(-Dorg.gradle.daemon.idletimeout=600000)

export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"

fifo="$logdir/.gradle.fifo"
mkfifo "$fifo"
tee "$logdir/gradle.log" <"$fifo" &
tee_pid=$!
(
  cd "$wt" || exit 1
  exec 8>&- 9>&-
  exec nice -n 15 ./gradlew "${extra[@]}" "${args[@]}" <&- >"$fifo" 2>&1
) &
gradle_pid=$!
# Printed only once the pid is recorded, so a signal sent after this line always reaches finish() with a pid to stop.
echo "gate-snapshot: gradle running (pid $gradle_pid)"
# A hung run ends instead of holding its slot for hours. The build's own watchdog (gradle/failure-evidence.gradle.kts) prints
# "NO-PROGRESS WATCHDOG" after each quiet period of a test task and takes the stacks of its test processes (at 7 and 12 minutes
# by default, so a hung gate ends after about 13). Once that happened GATE_HANG_STACKS times (default 2) and the log then stayed silent for GATE_HANG_GRACE_S seconds
# (default 60), the run ends as FAIL(hang): the evidence is kept (collect_evidence runs as for any red), and only processes of this
# snapshot are stopped, by exact pid (finish(): the Gradle client tree; daemons that appeared during this run; any process whose
# command line names this snapshot's checkout).
hung=0
hang_stacks="${GATE_HANG_STACKS:-2}" hang_grace="${GATE_HANG_GRACE_S:-60}" hang_poll="${GATE_HANG_POLL_S:-2}"
quiet_since="" last_size=-1
while kill -0 "$gradle_pid" 2>/dev/null; do
  sleep "$hang_poll" &
  wait $! 2>/dev/null
  size="$(wc -c <"$logdir/gradle.log" 2>/dev/null | tr -d ' ')"
  if [ "$size" != "$last_size" ]; then last_size="$size"; quiet_since=""; continue; fi
  marks="$(grep -c 'NO-PROGRESS WATCHDOG' "$logdir/gradle.log" 2>/dev/null || true)"
  if [ "${marks:-0}" -ge "$hang_stacks" ]; then
    [ -n "$quiet_since" ] || quiet_since="$(date +%s)"
    if [ $(($(date +%s) - quiet_since)) -ge "$hang_grace" ]; then
      echo "gate-snapshot: HANG: the build took stacks $marks times and printed nothing for $hang_grace s; ending the run (evidence kept)" | tee -a "$logdir/gradle.log" >&2
      hung=1
      stop_snapshot_processes
      break
    fi
  fi
done
wait "$gradle_pid" 2>/dev/null
status=$?
[ "$hung" -eq 0 ] || status=124
gradle_pid=""
wait "$tee_pid" 2>/dev/null
tee_pid=""
rm -f "$fifo"
# The cache must never hand a gate an old verdict: a test, lint, ABI or check task that says FROM-CACHE makes the gate red.
guard="$(awk '/^> Task /{ n=$3; sub(/^.*:/,"",n); if ($NF=="FROM-CACHE" && n !~ /^(compile|cinterop|link|ksp|kspCommon|generate|transform|commonize)/) print $3 }' "$logdir/gradle.log" 2>/dev/null | head -5 | tr '\n' ' ')"
if [ -n "$guard" ]; then
  echo "gate-snapshot: GUARD FAILED: a non-compile task came from the build cache: $guard" | tee -a "$logdir/native-cache.log" >&2
  [ "$status" -ne 0 ] || status=1
fi
if [ "$status" -eq 0 ] && [ "${GATE_NATIVE_CACHE:-}" != off ] && [ -x "$here/native-cache.sh" ]; then
  "$here/native-cache.sh" save "$wt" "$logdir/native-cache.key" 2>&1 | tee -a "$logdir/native-cache.log"
fi
exit "$status"
