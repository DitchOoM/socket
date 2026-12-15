#!/usr/bin/env bash
# The local gate: the lanes that otherwise exist only in CI, run on our own rigs, for one commit.
#
#   scripts/local-gate.sh [--lanes windows,android,ios,interop] [--quick|--full] [--out DIR] <commit>
#
#   windows   review.yaml build-windows: JVM tests on a Windows JVM (Zulu 25), JNI backend       (the Windows host, over ssh)
#   android   android_integration.yaml: instrumented tests on an arm64 emulator we create          (this Mac)
#   ios       build-apple.yaml kn-tests, the iOS simulator shards, booted by UDID                  (this Mac)
#   interop   quic-interop-gate.yaml: the QUIC interop matrix judged against expectations.json     (the Linux docker host)
#
# Modes (what each lane runs is in its scripts/local-gate/lane-<name>.sh header):
#   --quick      a smoke subset per lane, minutes: for the edit-test loop
#   (default)    CI's tasks, one API level / one Windows leg / the interop peers of --quick's list plus the full judge when --full
#   --full       everything CI runs for the lane: three Windows legs, API 29+35+36, the whole interop matrix
#
# Each lane runs in parallel with its own timeout and a log-mtime stall watch, writes junit-summary.json in CI's schema
# (the CI script .github/scripts/junit-summary.py produces it), and one summary table is printed at the end. Output goes to
# <out>/<short sha>/<lane>/ (default build/local-gate). Host aliases are read from .local-gate.env (untracked; see
# scripts/local-gate/local-gate.env.example). The gate never registers a GitHub runner, and everything it starts is
# stopped when it ends: a lane's cleanup stops only the processes that lane started.
#
# Verdicts: passed | failed | error, and two that are not a pass: incomplete (a shard that needs a simulator runtime this Mac
# lacks was NOT RUN, named in the detail) and rig-fault (the Windows host's policy blocked quiche_jni.dll: the QUIC tests are NOT RUN).
# Exit status: 0 when every lane passed, 1 when any lane is anything else, 2 for usage.
[ "${BASH_VERSINFO[0]}" -ge 4 ] || { echo "local-gate needs bash 4 or newer (brew install bash)" >&2; exit 2; }
set -uo pipefail

SRC=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
export GATE_SRC=$SRC
# shellcheck source=local-gate/lib.sh
. "$SRC/scripts/local-gate/lib.sh"
gate_load_config

lanes=windows,android,ios,interop
mode=standard
out=$SRC/build/local-gate
commit=
while [ $# -gt 0 ]; do
  case "$1" in
    --lanes) lanes=$2; shift 2 ;;
    --lanes=*) lanes=${1#*=}; shift ;;
    --quick) mode=quick; shift ;;
    --full) mode=full; shift ;;
    --out) out=$2; shift 2 ;;
    -h | --help) sed -n '2,24p' "$0"; exit 0 ;;
    -*) echo "unknown option $1" >&2; exit 2 ;;
    *) commit=$1; shift ;;
  esac
done
[ -n "$commit" ] || { echo "usage: $0 [--lanes a,b] [--quick|--full] <commit>" >&2; exit 2; }
sha=$(git -C "$SRC" rev-parse --verify "$commit^{commit}") || { echo "not a commit: $commit" >&2; exit 2; }
IFS=, read -r -a lane_list <<< "$lanes"
for l in "${lane_list[@]}"; do
  [ -f "$SRC/scripts/local-gate/lane-$l.sh" ] || { echo "unknown lane $l (windows, android, ios, interop)" >&2; exit 2; }
done

run_dir=$out/${sha:0:12}
mkdir -p "$run_dir"
export GATE_COMMIT=$sha GATE_MODE=$mode
stall_s=$(( ${GATE_STALL_MIN:-20} * 60 ))
gate_log "local gate: ${sha:0:12} ($mode) lanes: $lanes -> $run_dir"

# Job control gives each lane its own process group, so a timeout stops the lane and what it started, and nothing else.
set -m
declare -A PIDS=() T0=() LIMIT=() FIN=()
default_timeout() {
  case $1 in windows) echo 90 ;; android) echo 90 ;; ios) echo 90 ;; interop) echo 360 ;; esac
}
for l in "${lane_list[@]}"; do
  ldir=$run_dir/$l
  rm -rf "$ldir"; mkdir -p "$ldir"
  upper=$(echo "$l" | tr '[:lower:]' '[:upper:]')
  var=GATE_TIMEOUT_MIN_$upper
  LIMIT[$l]=$(( ${!var:-$(default_timeout "$l")} * 60 ))
  GATE_LANE_DIR=$ldir bash "$SRC/scripts/local-gate/lane-$l.sh" > "$ldir/lane.log" 2>&1 &
  PIDS[$l]=$!
  T0[$l]=$SECONDS
  gate_log "started $l (pid ${PIDS[$l]}, timeout $(( ${LIMIT[$l]} / 60 )) min)"
done

stop_all() {
  local l
  for l in "${lane_list[@]}"; do
    [ -z "${FIN[$l]:-}" ] || continue
    # The lane's process group: the lane script and everything it spawned, nothing outside it.
    kill -TERM -- "-${PIDS[$l]}" 2>/dev/null
  done
  sleep 3
  for l in "${lane_list[@]}"; do
    [ -z "${FIN[$l]:-}" ] || continue
    kill -KILL -- "-${PIDS[$l]}" 2>/dev/null
  done
}
trap 'gate_log "interrupted: stopping the lanes"; stop_all; exit 130' INT TERM

mtime() { stat -f %m "$1" 2>/dev/null || stat -c %Y "$1" 2>/dev/null || echo 0; }
while :; do
  alive=0
  for l in "${lane_list[@]}"; do
    [ -z "${FIN[$l]:-}" ] || continue
    pid=${PIDS[$l]}
    if kill -0 "$pid" 2>/dev/null; then
      alive=1
      el=$(( SECONDS - ${T0[$l]} ))
      idle=$(( $(date +%s) - $(mtime "$run_dir/$l/lane.log") ))
      why=
      [ "$el" -gt "${LIMIT[$l]}" ] && why="timeout after $(( el / 60 )) min"
      [ "$idle" -gt "$stall_s" ] && why="stalled: no log output for $(( idle / 60 )) min"
      if [ -n "$why" ]; then
        gate_log "$l: $why: stopping it"
        kill -TERM -- "-$pid" 2>/dev/null
        sleep 5
        kill -KILL -- "-$pid" 2>/dev/null
        echo "error $why" > "$run_dir/$l/verdict"
        FIN[$l]=1
        wait "$pid" 2>/dev/null
      fi
    else
      wait "$pid" 2>/dev/null
      FIN[$l]=1
      T0[$l]=$(( SECONDS - ${T0[$l]} ))
      gate_log "$l finished: $(cat "$run_dir/$l/verdict" 2>/dev/null || echo 'no verdict')"
    fi
  done
  [ "$alive" = 0 ] && break
  sleep 10
done

# The summary table, from each lane's verdict and junit-summary.json.
echo
printf '%-9s %-7s %7s %7s %7s %8s  %s\n' LANE VERDICT PASSED FAILED SKIPPED TIME DETAIL
rc=0
for l in "${lane_list[@]}"; do
  v=$(cat "$run_dir/$l/verdict" 2>/dev/null || echo "error no verdict (see $run_dir/$l/lane.log)")
  verdict=${v%% *}; detail=${v#* }
  read -r p f s _ < <(python3 -I - "$run_dir/$l/junit-summary.json" <<'PY' 2>/dev/null || echo "- - - -"
import json, sys
t = json.load(open(sys.argv[1]))["totals"]
print(t["passed"], t["failed"], t["skipped"], int(t["seconds"]))
PY
)
  printf '%-9s %-7s %7s %7s %7s %7ss  %s\n' "$l" "$verdict" "$p" "$f" "$s" "${T0[$l]:-?}" "$detail"
  [ "$verdict" = passed ] || rc=1
done
echo "results: $run_dir/<lane>/{lane.log,junit-summary.json,junit-summary.md}"
exit $rc
