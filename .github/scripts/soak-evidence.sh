#!/usr/bin/env bash
#
# What the soak loop (soak-loop.sh) keeps when a run of its test binary hangs or dies on a signal. soak-loop.sh calls it when
# SOAK_EVIDENCE names this script.
#
#   soak-evidence.sh hang  <pid> <binary> <out-dir>              every thread's stack of the live, stuck process
#   soak-evidence.sh crash <binary> <status> <marker> <out-dir>  what the death left: backtraces of cores (Linux), crash reports (macOS)
#
# Linux: gdb (the linux-native-crash action installs it and routes cores into $NATIVE_CRASH_DIR). macOS: `sample`, and the crash
# reporter's .ips files in ~/Library/Logs/DiagnosticReports. Never fails: a missing tool costs the dump and not the verdict.
# Overrides (tests): SOAK_GDB, SOAK_SAMPLE, SOAK_SUDO, SOAK_REPORTS_DIR.
set -uo pipefail

GDB="${SOAK_GDB:-gdb}"
SAMPLE="${SOAK_SAMPLE:-sample}"
SUDO="${SOAK_SUDO-sudo}"
REPORTS="${SOAK_REPORTS_DIR:-$HOME/Library/Logs/DiagnosticReports}"

case "${1:-}" in
  hang)
    pid="${2:?pid}" bin="${3:?binary}" out="${4:?out dir}"
    mkdir -p "$out"
    name="$(basename "$bin")"
    if "$GDB" --version > /dev/null 2>&1; then
      $SUDO "$GDB" -p "$pid" -batch -nx -q -ex 'set pagination off' -ex 'thread apply all bt 50' > "$out/hang-stacks-$name-$pid.txt" 2>&1
    elif command -v "$SAMPLE" > /dev/null 2>&1; then
      "$SAMPLE" "$pid" 5 -file "$out/hang-sample-$name-$pid.txt" > /dev/null 2>&1
    else
      echo "no gdb and no sample: the stuck process $pid was not dumped" > "$out/hang-stacks-$name-$pid.txt"
    fi
    echo "::error title=Soak run hung::$name (pid $pid) is stuck; its threads are in the soak artifact"
    ;;
  crash)
    bin="${2:?binary}" status="${3:?status}" marker="${4:?marker}" out="${5:?out dir}"
    mkdir -p "$out"
    if [ -n "${NATIVE_CRASH:-}" ] && [ -n "${NATIVE_CRASH_DIR:-}" ]; then
      "$NATIVE_CRASH" cores "$NATIVE_CRASH_DIR" "$bin" "$marker" "$status" || true
      for f in "$NATIVE_CRASH_DIR"/crash-*.txt; do
        [ -f "$f" ] && [ "$f" -nt "$marker" ] && cp "$f" "$out/" || true
      done
    fi
    if [ -d "$REPORTS" ]; then
      for f in "$REPORTS"/*.ips "$REPORTS"/*.crash; do
        [ -f "$f" ] && [ "$f" -nt "$marker" ] && gzip -c "$f" > "$out/$(basename "$f").gz" || true
      done
    fi
    ;;
  *) echo "usage: $0 hang <pid> <binary> <out-dir> | crash <binary> <status> <marker> <out-dir>" >&2; exit 2 ;;
esac
exit 0
