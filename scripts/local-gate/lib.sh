# shellcheck shell=bash
# Shared helpers of scripts/local-gate.sh and its lane scripts (scripts/local-gate/lane-*.sh).
#
# Environment a lane receives from scripts/local-gate.sh:
#   GATE_COMMIT   the full sha under test
#   GATE_MODE     quick | standard | full
#   GATE_LANE_DIR where the lane writes everything (lane.log, results/, junit-summary.json, verdict)
#   GATE_SRC      this checkout (the scripts and CI helpers are read from here, the commit under test comes from git)
#   GATE_CONFIG   the local config file that was loaded, if any

gate_log() { printf '[%s] %s\n' "$(date +%H:%M:%S)" "$*"; }
gate_die() { gate_log "FAIL: $*"; exit 1; }

# Commands and files of the lane's own making that cleanup must remove or stop. Only what the lane
# started is ever registered: a pid it launched, a pidfile it wrote, a directory of its own.
GATE_CLEANUPS=()
gate_on_cleanup() { GATE_CLEANUPS+=("$*"); }
gate_run_cleanups() {
  local i c
  for ((i = ${#GATE_CLEANUPS[@]} - 1; i >= 0; i--)); do
    c=${GATE_CLEANUPS[$i]}
    eval "$c" || true
  done
  GATE_CLEANUPS=()
}

# Stops <pid> and every process below it (children first), TERM then KILL. Refuses pid 1 and its own shell.
gate_kill_tree() {
  local pid=$1 kid
  [ -n "$pid" ] && [ "$pid" != 1 ] && [ "$pid" != "$$" ] || return 0
  for kid in $(pgrep -P "$pid" 2>/dev/null); do gate_kill_tree "$kid"; done
  kill -TERM "$pid" 2>/dev/null || return 0
  local i
  for i in 1 2 3 4 5; do kill -0 "$pid" 2>/dev/null || return 0; sleep 1; done
  kill -KILL "$pid" 2>/dev/null || true
}

# Loads the local config (host aliases) from, in order: $LOCAL_GATE_ENV, ./.local-gate.env, the checkout's.
# The file is untracked; scripts/local-gate/local-gate.env.example names the variables.
gate_load_config() {
  local f
  for f in "${LOCAL_GATE_ENV:-}" "$PWD/.local-gate.env" "${GATE_SRC:-.}/.local-gate.env" "$HOME/.config/ditchoom-local-gate.env"; do
    if [ -n "$f" ] && [ -f "$f" ]; then
      # shellcheck disable=SC1090
      . "$f"
      GATE_CONFIG=$f
      export GATE_CONFIG
      return 0
    fi
  done
  return 0
}

# Writes junit-summary.json from the XML under <results root>, with CI's own script and schema.
#   gate_junit <results root> <lane title> <lane name> <status: success|failure> [gradle args]
gate_junit() {
  local root=$1 title=$2 lane=$3 status=$4 args=${5:-}
  python3 -I "$GATE_SRC/.github/scripts/junit-summary.py" --root "$root" --title "$title" --lane "$lane" \
    --status "$status" "--gradle-args=$args" --json-out "$GATE_LANE_DIR/junit-summary.json" \
    > "$GATE_LANE_DIR/junit-summary.md" 2>> "$GATE_LANE_DIR/lane.log" || true
}

# The lane's verdict file: "<passed|failed|error> <one line>". scripts/local-gate.sh reads it.
gate_verdict() { printf '%s %s\n' "$1" "$2" > "$GATE_LANE_DIR/verdict"; gate_log "verdict: $1 $2"; }

# A summary written by hand, in the schema of junit-summary.py, for a lane that has no JUnit XML (interop).
#   gate_write_summary <job> <lane> <verdict> <passed> <failed> <skipped> <seconds>
gate_write_summary() {
  python3 -I - "$GATE_LANE_DIR/junit-summary.json" "$@" <<'PY'
import json, sys
out, job, lane, verdict, p, f, s, secs = sys.argv[1:9]
json.dump({"schema": 1, "job": job, "lane": lane, "verdict": verdict,
           "totals": {"passed": int(p), "failed": int(f), "skipped": int(s), "flaky": 0, "seconds": float(secs)},
           "tasks": [], "failures": [], "failures_omitted": 0, "evidence": [], "job_url": "", "run_url": ""},
          open(out, "w"), indent=1)
PY
}

# Gradle workers cap so the gate does not starve another build on the same machine.
gate_gradle_workers() { echo "${GATE_MAX_WORKERS:-8}"; }

# A source archive of the commit under test, written to <file>.tgz; git archive only: no untracked files, no history.
gate_archive() {
  git -C "$GATE_SRC" archive --format=tar.gz --output="$1" "$GATE_COMMIT"
}

# A warm checkout of the commit under test in a folder of our own, for lanes that build on this machine. Source files
# follow the commit (a file the commit deleted is deleted); build outputs and Gradle state stay, so a second run is warm.
#   gate_checkout <name>  ->  prints the directory
gate_checkout() {
  local dir="${GATE_WORK:-$HOME/.cache/ditchoom-local-gate}/$1" tmp
  mkdir -p "$dir"
  tmp=$(mktemp -d "${TMPDIR:-/tmp}/gate-src.XXXXXX")
  git -C "$GATE_SRC" archive --format=tar "$GATE_COMMIT" | tar -xf - -C "$tmp"
  rsync -a --delete --exclude='build/' --exclude='/.gradle/' --exclude='/.kotlin/' --exclude='/local.properties' "$tmp/" "$dir/"
  rm -rf "$tmp"
  echo "$dir"
}

# Removes the test results of an earlier run in <dir>, so a lane reports only its own.
gate_clean_results() {
  find "$1" \( -path '*/build/test-results' -o -path '*/build/outputs/androidTest-results' \) -type d -prune -exec rm -rf {} + 2>/dev/null || true
}

# Copies every JUnit XML under <dir> into <dest>, keeping the module/build/... layout junit-summary.py reads.
gate_collect_results() {
  local dir=$1 dest=$2
  (cd "$dir" && find . \( -path '*/build/test-results/*' -o -path '*/build/outputs/androidTest-results/*' \) -name '*.xml' -print0 \
    | tar --null -cf - -T - 2>/dev/null) | tar -xf - -C "$dest" 2>/dev/null || true
}
