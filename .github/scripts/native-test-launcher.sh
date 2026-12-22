#!/usr/bin/env bash
#
# Runs one Kotlin/Native test binary and records how it ended. Gradle starts the binary itself and reports a
# death as "Test running process exited unexpectedly", with no status, no signal and no memory figures
# (alpha09 run 50571990979: :tcp:linuxX64Test, 7.4 s into a test, nothing else). Every KotlinNativeTest task
# runs through this launcher (root build.gradle.kts, "Native test exit capture"), so the next such death
# explains itself.
#
#   native-test-launcher.sh <evidence-dir> <label> <binary> [binary args...]
#   native-test-launcher.sh --exec <binary> [binary args...]     no evidence: only what every start must have (below), then exec
#
# SIGPIPE: GitHub's runner starts every step with SIGPIPE IGNORED and each child inherits that, so a native test binary started from
# a step cannot show a write that would end the process in a real application (the write fails with EPIPE instead). This launcher is
# the ONE place that gives the signal its default back: both forms do it, and every start of a native test binary in the workflows and
# scripts goes through one of them (linux-native-crash.sh run, soak-loop.sh, the macOS integration step, the interop runner).
#
# Written into <evidence-dir> (build/test-results/native-exit/<task>/, which every job's failure upload of
# **/build/test-results/ already carries):
#   exit.txt        always, a few hundred bytes: state, pid, exit status, terminating signal, duration, core
#                   limits and pattern, the cgroup's oom_kill counter before and after. state=running with no
#                   state=exited line means the launcher itself was killed.
#   mem.log(.1)     a clean exit deletes them; one line a second (child RSS, cgroup memory, MemAvailable),
#                   the last 300-600 seconds only
#   kernel.txt      on a bad end: OOM / segfault lines from dmesg or journalctl when readable without sudo,
#                   the pressure files, free, the biggest processes
#   output.log      on a bad end: the last OUTPUT_LINES lines the binary wrote to stdout and stderr
#   <label>.kexe.gz on a death by signal: the binary, so a core can be read, when it fits KEXE_CAP_BYTES
# Cores: when linux-native-crash.sh has been armed (NATIVE_CRASH_DIR and NATIVE_CRASH set by
# .github/actions/linux-native-crash), a death by signal is read with gdb there, right after the run.
#
# The launcher exits with the binary's status, so Gradle sees what it saw before. A shell reports a signal
# death as 128+N, which cannot be told from a binary that exits 128+N itself; the file says "inferred".
#
# Overrides (tests): NATIVE_EXIT_CGROUP_DIR, NATIVE_EXIT_SAMPLE_SECONDS, NATIVE_EXIT_KEXE_CAP_BYTES,
# NATIVE_EXIT_MEM_LINES.
set -uo pipefail

# Runs a command with SIGPIPE at its default. A shell cannot undo an ignored signal it inherited, so a helper that sets the
# disposition and execs (same pid) does.
exec_with_default_sigpipe() {
  if command -v perl >/dev/null 2>&1; then
    exec perl -e '$SIG{PIPE} = "DEFAULT"; exec {$ARGV[0]} @ARGV or die "exec $ARGV[0]: $!\n"' -- "$@"
  elif command -v python3 >/dev/null 2>&1; then
    exec python3 -c 'import os, signal, sys; signal.signal(signal.SIGPIPE, signal.SIG_DFL); os.execvp(sys.argv[1], sys.argv[1:])' "$@"
  fi
  echo "::error title=No SIGPIPE default::neither perl nor python3 is here: $1 would run with SIGPIPE as the runner left it" >&2
  exit 127
}
if [ "${1:-}" = "--exec" ]; then
  shift
  [ "$#" -gt 0 ] || { echo "usage: $0 --exec <binary> [args...]" >&2; exit 2; }
  exec_with_default_sigpipe "$@"
fi

dir="${1:?evidence dir}"
label="${2:?label}"
binary="${3:?binary}"
shift 3

CGROUP_DIR="${NATIVE_EXIT_CGROUP_DIR:-/sys/fs/cgroup}"
SAMPLE_SECONDS="${NATIVE_EXIT_SAMPLE_SECONDS:-1}"
KEXE_CAP_BYTES="${NATIVE_EXIT_KEXE_CAP_BYTES:-40000000}"
MEM_LINES="${NATIVE_EXIT_MEM_LINES:-300}"
KERNEL_LINES=200
OUTPUT_LINES=2000

mkdir -p "$dir"
rm -f "$dir"/mem.log "$dir"/mem.log.1 "$dir"/kernel.txt "$dir"/*.kexe.gz "$dir"/exit.txt "$dir"/output.log "$dir"/.out "$dir"/.err "$dir"/.kids
rec="$dir/exit.txt"
marker="$dir/.run.marker"
touch "$marker"

oom_kills() { # the cgroup's oom_kill counter, "n/a" when the file is absent
  local f
  for f in "$CGROUP_DIR/memory.events" "$CGROUP_DIR/memory/memory.oom_control"; do
    [ -r "$f" ] && { awk '$1 == "oom_kill" { print $2; found = 1 } END { if (!found) print "n/a" }' "$f"; return; }
  done
  echo "n/a"
}
now() { date -u +%Y-%m-%dT%H:%M:%SZ; }

core_pattern="n/a"
[ -r /proc/sys/kernel/core_pattern ] && core_pattern="$(cat /proc/sys/kernel/core_pattern 2>/dev/null)"
if ulimit -c unlimited 2>/dev/null; then core_limit="unlimited"; else core_limit="refused (soft $(ulimit -c))"; fi
oom_before="$(oom_kills)"
start_s=$SECONDS
{
  echo "state=running"
  echo "label=$label"
  echo "binary=$binary"
  echo "started=$(now)"
  echo "host=$(uname -srm)"
  echo "core_limit=$core_limit"
  echo "core_pattern=$core_pattern"
  echo "cgroup_oom_kill_before=$oom_before"
} >"$rec"

# The forwarding traps are installed BEFORE the binary starts, and child_pid is published only after both exist:
# a reader that waits for child_pid in exit.txt may signal the launcher at once without the signal arriving
# while the default action (die, child orphaned) is still in force.
child=""
forwarded=""
forward() { forwarded="$1"; [ -n "$child" ] && kill "-$1" "$child" 2>/dev/null; }
trap 'forward TERM' TERM
trap 'forward INT' INT
trap 'forward HUP' HUP

# Everything the binary writes still goes where it went, and a copy stays here: Gradle drops the output of a test it
# never saw end.
mkfifo "$dir/.out" "$dir/.err"
tee -a "$dir/output.log" <"$dir/.out" &
tee_out=$!
tee -a "$dir/output.log" <"$dir/.err" >&2 &
tee_err=$!
exec_with_default_sigpipe "$binary" "$@" >"$dir/.out" 2>"$dir/.err" &
child=$!
echo "child_pid=$child" >>"$rec"

# The pids below <root> (children, their children, ...), one a line: what the test starts is written down while it runs, since
# once the binary has exited the survivors belong to init and nothing links them to it.
descendants_of() {
  ps -axo pid=,ppid= 2>/dev/null | awk -v root="$1" '{ kid[$2] = kid[$2] " " $1 } END { n = split(root, queue, " "); for (i = 1; i <= n; i++) { m = split(kid[queue[i]], k, " "); for (j = 1; j <= m; j++) { print k[j]; queue[++n] = k[j] } } }'
}
n=0
sample_once() { # one line; two files of MEM_LINES lines: the newest 300-600 seconds survive
  local rss mem avail
  if [ -r "/proc/$child/status" ]; then
    rss="$(awk '/^VmRSS/ { r = $2 } /^VmHWM/ { h = $2 } END { print r "kB hwm " h "kB" }' "/proc/$child/status" 2>/dev/null)"
  else
    rss="$(ps -o rss= -p "$child" 2>/dev/null | tr -d ' ')kB"
  fi
  mem="$(cat "$CGROUP_DIR/memory.current" 2>/dev/null || echo n/a)"
  avail="$(awk '/^MemAvailable/ { print $2 "kB" }' /proc/meminfo 2>/dev/null)"
  descendants_of "$child" >>"$dir/.kids" 2>/dev/null
  if [ "$n" -ge "$MEM_LINES" ]; then mv "$dir/mem.log" "$dir/mem.log.1"; n=0; fi # rotate before writing: mem.log never goes missing
  echo "$(date +%s) rss=$rss cgroup_current=$mem mem_available=${avail:-n/a}" >>"$dir/mem.log"
  n=$((n + 1))
}
# The first line is taken here, synchronously, so even a run that ends at once leaves a memory log; the
# background sampler (a subshell, with its own counter) continues from there.
sample_once
sample() {
  while kill -0 "$child" 2>/dev/null; do
    sleep "$SAMPLE_SECONDS"
    sample_once
  done
}
sample </dev/null >/dev/null 2>&1 &
sampler=$!

wait "$child"
status=$?
while kill -0 "$child" 2>/dev/null; do wait "$child"; status=$?; done # a forwarded signal interrupts the first wait
kill "$sampler" 2>/dev/null
wait "$sampler" 2>/dev/null
# The copies end when the last writer does. A process the binary left behind still holds the pipe: it gets 2 seconds.
for _ in 1 2 3 4 5 6 7 8 9 10; do
  kill -0 "$tee_out" 2>/dev/null || kill -0 "$tee_err" 2>/dev/null || break
  sleep 0.2
done
left_behind=""
if kill -0 "$tee_out" 2>/dev/null || kill -0 "$tee_err" 2>/dev/null; then
  # Still held after the 2 seconds: a process the test started and did not end. Named, because ending the copies below would
  # otherwise hide it. The sampler wrote down the binary's descendants each second; the ones still alive are the leftovers.
  holders=""
  [ -s "$dir/.kids" ] && holders="$(sort -un "$dir/.kids")"
  for h in $(printf '%s\n' $holders | sort -un); do
    case "$h" in "$$" | "$tee_out" | "$tee_err" | "$sampler" | "$child") continue ;; esac
    kill -0 "$h" 2>/dev/null || continue
    desc="$(ps -o pid=,etime=,args= -p "$h" 2>/dev/null | cut -c1-200)"
    [ -n "$desc" ] || continue
    left_behind="$left_behind${left_behind:+; }$desc"
    echo "::warning title=Test left a process behind::native test $label ended and this process still holds its output: $desc" >&2
  done
  [ -n "$left_behind" ] || echo "::warning title=Test left a process behind::native test $label ended with its output still held, by a process that could not be named" >&2
fi
kill "$tee_out" "$tee_err" 2>/dev/null
wait "$tee_out" "$tee_err" 2>/dev/null
rm -f "$dir/.out" "$dir/.err" "$dir/.kids"
trap - TERM INT HUP

duration=$((SECONDS - start_s))
oom_after="$(oom_kills)"
signal=""
signal_name=""
if [ "$status" -gt 128 ] && [ "$status" -lt 160 ]; then
  signal=$((status - 128))
  signal_name="$(kill -l "$signal" 2>/dev/null)"
fi
oom_delta="n/a"
case "$oom_before$oom_after" in *n/a*) ;; *) oom_delta=$((oom_after - oom_before)) ;; esac

if [ "$status" -ne 0 ]; then
  {
    echo "== $(now) the run ended with status $status${signal:+ (signal $signal $signal_name)}; cgroup oom_kill $oom_before -> $oom_after =="
    for f in dmesg "journalctl -k --no-pager -n 3000"; do
      out="$($f 2>&1)"
      if [ $? -eq 0 ] && [ -n "$out" ]; then
        echo "-- $f (OOM, kill, segfault lines; last $KERNEL_LINES) --"
        printf '%s\n' "$out" | grep -iE 'out of memory|oom|killed process|segfault|\.kexe|test\.kexe|general protection|trap' | tail -n "$KERNEL_LINES"
        break
      else
        echo "-- $f: not readable without sudo --"
      fi
    done
    for f in /proc/pressure/memory /proc/pressure/cpu "$CGROUP_DIR/memory.events" "$CGROUP_DIR/memory.max" "$CGROUP_DIR/memory.peak" "$CGROUP_DIR/memory.current"; do
      [ -r "$f" ] && { echo "-- $f --"; cat "$f" 2>/dev/null; }
    done
    echo "-- free --"
    free -m 2>/dev/null || vm_stat 2>/dev/null | head -12
    echo "-- biggest processes (rss kB) --"
    ps -eo pid,rss,comm 2>/dev/null | sort -k2 -n -r | head -12
  } >"$dir/kernel.txt" 2>&1
  echo "native test $label ended with status $status${signal:+ (signal $signal $signal_name, inferred)}; cgroup oom_kill $oom_before -> $oom_after; evidence in $dir" >&2
fi

core_note="none"
if [ -n "$signal" ]; then
  if [ -n "${NATIVE_CRASH_DIR:-}" ] && [ -x "${NATIVE_CRASH:-}" ]; then
    "$NATIVE_CRASH" cores "$NATIVE_CRASH_DIR" "$binary" "$marker" "$status" >&2 || true
    core_note="read by linux-native-crash.sh into $NATIVE_CRASH_DIR"
  fi
  if [ -f "$binary" ]; then
    if gzip -c "$binary" >"$dir/$label.kexe.gz.part" 2>/dev/null \
      && [ "$(wc -c <"$dir/$label.kexe.gz.part" | tr -d ' ')" -le "$KEXE_CAP_BYTES" ]; then
      mv "$dir/$label.kexe.gz.part" "$dir/$label.kexe.gz"
    else
      rm -f "$dir/$label.kexe.gz.part"
      echo "kexe_dropped=compressed binary passes the ${KEXE_CAP_BYTES}-byte cap" >>"$rec"
    fi
  fi
fi

if [ "$status" -eq 0 ]; then
  rm -f "$dir/mem.log" "$dir/mem.log.1" "$dir/output.log"
else
  tail -n "$OUTPUT_LINES" "$dir/output.log" >"$dir/output.part" && mv "$dir/output.part" "$dir/output.log"
fi
rm -f "$marker"
{
  echo "state=exited"
  echo "ended=$(now)"
  echo "duration_seconds=$duration"
  echo "exit_status=$status"
  echo "signal=${signal:-none}"
  echo "signal_name=${signal_name:-none}"
  [ -n "$signal" ] && echo "signal_note=inferred from status 128+N; the binary may also have exited with that code"
  echo "forwarded_to_child=${forwarded:-none}"
  echo "cgroup_oom_kill_after=$oom_after"
  echo "cgroup_oom_kill_delta=$oom_delta"
  [ "$oom_delta" != "n/a" ] && [ "$oom_delta" -gt 0 ] && echo "verdict=OOM_KILL_COUNTER_ROSE"
  echo "cores=$core_note"
  echo "left_behind=${left_behind:-none}"
} >>"$rec"
exit "$status"
