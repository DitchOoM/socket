#!/usr/bin/env bash
#
# Tests for native-test-launcher.sh with real processes standing in for a test binary: one that passes, one
# that exits 3, one killed by SIGSEGV, one killed by SIGKILL from OUTSIDE (the alpha09 shape: the process
# vanishes with no output), one the launcher is told to stop, one whose cgroup oom_kill counter rises.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
script="$here/../native-test-launcher.sh"
tmp="$(mktemp -d)"
trap 'kill "$(cat "$tmp/pids" 2>/dev/null)" 2>/dev/null; rm -rf "$tmp"' EXIT
pass=0
fail=0
check() { if [ "$2" -eq 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; fail=$((fail + 1)); fi; }
field() { sed -n "s/^$2=//p" "$1/exit.txt" 2>/dev/null | tail -1; }

export NATIVE_EXIT_CGROUP_DIR="$tmp/cg" NATIVE_EXIT_SAMPLE_SECONDS=0.2
mkdir -p "$tmp/cg"
printf 'low 0\nhigh 0\nmax 0\noom 0\noom_kill 0\n' >"$tmp/cg/memory.events"

mk() { printf '#!/bin/sh\n%s\n' "$2" >"$tmp/$1"; chmod +x "$tmp/$1"; }
mk ok 'echo out-line; echo err-line >&2; sleep 1; exit 0'
mk three 'echo "args: $*"; exit 3'
# segv waits for $WAITFILE (a memory log the launcher is writing) instead of a fixed sleep: the launcher's sampler
# may not have run yet on a loaded machine; test 7 waits for both files because a rotation is mv, then write
mk segv 'until [ -s "$WAITFILE" ] && [ -s "$WAITFILE2" ]; do sleep 0.05; done; kill -SEGV $$'
mk longrun 'sleep 30'
mk oomer 'echo "oom_kill 1" > "$CGROUPFILE"; kill -KILL $$'

# 1. a passing binary: status 0, output passes through, its memory log is not kept
d="$tmp/e1"
out="$(bash "$script" "$d" ok "$tmp/ok" 2>&1)"; rc=$?
[ "$rc" -eq 0 ] && [ "$(field "$d" exit_status)" = 0 ] && [ "$(field "$d" signal)" = none ] && [ "$(field "$d" state)" = exited ] \
  && ! ls "$d"/mem.log* >/dev/null 2>&1 && ! [ -e "$d/kernel.txt" ] && grep -q out-line <<<"$out" && grep -q err-line <<<"$out"; check "a pass is recorded with status 0, output intact, no memory log or kernel file kept" $?

# 2. a nonzero exit keeps its status and arguments reach the binary
d="$tmp/e2"
out="$(bash "$script" "$d" three "$tmp/three" --a "b c" 2>&1)"; rc=$?
[ "$rc" -eq 3 ] && [ "$(field "$d" exit_status)" = 3 ] && [ "$(field "$d" signal)" = none ] && grep -q 'args: --a b c' <<<"$out" && [ -s "$d/kernel.txt" ]; check "exit 3 is recorded as 3, no signal, arguments passed, kernel evidence written" $?

# 3. SIGSEGV
d="$tmp/e3"
WAITFILE="$d/mem.log" WAITFILE2="$d/mem.log" bash "$script" "$d" segv "$tmp/segv" >/dev/null 2>&1; rc=$?
[ "$rc" -eq 139 ] && [ "$(field "$d" signal)" = 11 ] && [ "$(field "$d" signal_name)" = SEGV ] && [ -f "$d/segv.kexe.gz" ] && [ -s "$d/mem.log" ]; check "a SIGSEGV death is recorded as signal 11, with the binary and the memory log kept" $?

# 4. SIGKILL from outside: the pid comes from the record, the kill is ours, on our own child only
d="$tmp/e4"
bash "$script" "$d" longrun "$tmp/longrun" >/dev/null 2>&1 &
lp=$!
echo "$lp" >"$tmp/pids"
cpid=""
until cpid="$(field "$d" child_pid)"; [ -n "$cpid" ]; do sleep 0.05; done
until [ -s "$d/mem.log" ]; do sleep 0.05; done # the binary is running and was sampled
[ -n "$cpid" ] && kill -KILL "$cpid"
wait "$lp"; rc=$?
[ "$rc" -eq 137 ] && [ "$(field "$d" signal)" = 9 ] && [ "$(field "$d" signal_name)" = KILL ] && [ "$(field "$d" state)" = exited ] && [ -s "$d/mem.log" ] && [ -f "$d/longrun.kexe.gz" ]; check "a binary SIGKILLed from outside is recorded as signal 9" $?
: >"$tmp/pids"

# 5. the launcher told to stop forwards it, and the record says so
d="$tmp/e5"
bash "$script" "$d" longrun "$tmp/longrun" >/dev/null 2>&1 &
lp=$!
echo "$lp" >"$tmp/pids"
until [ -n "$(field "$d" child_pid)" ]; do sleep 0.05; done # child_pid is written after the forwarding traps exist
kill -TERM "$lp"
wait "$lp"; rc=$?
[ "$rc" -eq 143 ] && [ "$(field "$d" forwarded_to_child)" = TERM ] && [ "$(field "$d" signal)" = 15 ]; check "SIGTERM to the launcher reaches the binary and is recorded" $?
: >"$tmp/pids"

# 6. the cgroup's oom_kill counter rising during the run is named
d="$tmp/e6"
CGROUPFILE="$tmp/cg/memory.events" bash "$script" "$d" oomer "$tmp/oomer" >/dev/null 2>&1
[ "$(field "$d" cgroup_oom_kill_delta)" = 1 ] && [ "$(field "$d" verdict)" = OOM_KILL_COUNTER_ROSE ] && grep -q 'oom_kill 0 -> 1' "$d/kernel.txt"; check "an oom_kill counter that rose is a verdict" $?
printf 'oom_kill 0\n' >"$tmp/cg/memory.events"

# 7. over the cap the binary is dropped and the record says so; the memory log rotates at its line limit
d="$tmp/e7"
WAITFILE="$d/mem.log.1" WAITFILE2="$d/mem.log" NATIVE_EXIT_KEXE_CAP_BYTES=1 NATIVE_EXIT_MEM_LINES=2 bash "$script" "$d" segv "$tmp/segv" >/dev/null 2>&1
[ ! -e "$d/segv.kexe.gz" ] && grep -q '^kexe_dropped=' "$d/exit.txt" && [ -f "$d/mem.log.1" ] && [ "$(wc -l <"$d/mem.log")" -le 2 ]; check "a binary over the cap is dropped and said so; the memory log rotates" $?

# 8. a run through linux-native-crash.sh `cores` is handed the status when armed
cat >"$tmp/fakecrash" <<'C'
#!/usr/bin/env bash
echo "cores called: $*" >>"$FAKE_LOG"
C
chmod +x "$tmp/fakecrash"
d="$tmp/e8"
WAITFILE="$d/mem.log" WAITFILE2="$d/mem.log" FAKE_LOG="$tmp/fake.log" NATIVE_CRASH_DIR="$tmp/nc" NATIVE_CRASH="$tmp/fakecrash" bash "$script" "$d" segv "$tmp/segv" >/dev/null 2>&1
grep -q "cores called: cores $tmp/nc $tmp/segv .* 139" "$tmp/fake.log"; check "an armed core capture is asked to read the cores of a signal death" $?

# 9. the launcher is wired to host tasks only: simctl spawn runs a simulator binary inside the simulator, where neither the
# stub nor bash exists (alpha09 run 50585515983: exit 127 "env: bash: No such file or directory" on every simulator task)
root="$here/../../../build.gradle.kts"
block="$(sed -n '/^\/\/ ─── Native test exit capture/,/^\/\/ ─── Built on JDK/p' "$root")"
grep -q 'withType<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeHostTest>' <<<"$block" \
    && ! grep -q 'withType<[^>]*KotlinNativeTest>' <<<"$block" \
    && ! grep -q 'withType<[^>]*KotlinNativeSimulatorTest>' <<<"$block"; check "the launcher wraps host tests only, never a simulator test" $?

# 10. what a dying binary wrote is kept, and `collect` prints it with the signal; a pass keeps and prints nothing
# A CI runner starts its steps with SIGPIPE ignored, every child inherits that, and a shell cannot undo it: python3 can.
mk piped 'echo last-words; echo last-error >&2; exec python3 -c "import os, signal; signal.signal(signal.SIGPIPE, signal.SIG_DFL); os.kill(os.getpid(), signal.SIGPIPE)"'
mk aborted 'echo before-abort; kill -ABRT $$'
work="$tmp/work"
mkdir -p "$work"
bash "$script" "$work/build/native-exit/piped" piped "$tmp/piped" >/dev/null 2>&1; rc=$?
bash "$script" "$work/build/native-exit/aborted" aborted "$tmp/aborted" >/dev/null 2>&1; rc2=$?
bash "$script" "$work/build/native-exit/ok" ok "$tmp/ok" >/dev/null 2>&1
out="$(cd "$work" && bash "$here/../linux-native-crash.sh" collect "$tmp/none" "$tmp/collected" 2>&1)"
[ "$rc" -eq 141 ] && [ "$rc2" -eq 134 ] && grep -q last-words <<<"$out" && grep -q last-error <<<"$out" && grep -q '^signal_name=PIPE' <<<"$out" \
  && grep -q before-abort <<<"$out" && grep -q '^signal_name=ABRT' <<<"$out" && ! grep -q out-line <<<"$out" \
  && [ -s "$tmp/collected/build_native-exit_piped.tar.gz" ] && ! [ -e "$work/build/native-exit/ok/output.log" ]
seen=$?
check "deaths by SIGPIPE and SIGABRT: signal and last output are printed and collected" "$seen"
[ "$seen" -eq 0 ] || printf 'SIGPIPE run exited %s (141 expected), SIGABRT run %s (134 expected); collect said:\n%s\n' "$rc" "$rc2" "$out"

# 11. a process the binary leaves behind holds its output pipe: the launcher ends without it
mk leaver 'sleep 30 & echo "$!" >"$LEFTFILE"; echo said-before; exit 4'
d="$tmp/e11"
began=$SECONDS
LEFTFILE="$tmp/left" bash "$script" "$d" leaver "$tmp/leaver" >/dev/null 2>&1; rc=$?
took=$((SECONDS - began))
kill -0 "$(cat "$tmp/left")" 2>/dev/null; alive=$?
kill "$(cat "$tmp/left")" 2>/dev/null
[ "$rc" -eq 4 ] && [ "$alive" -eq 0 ] && grep -q said-before "$d/output.log"; check "a process left behind does not hold the launcher (exit $rc, ${took}s)" $?

# 12. the runner starts steps with SIGPIPE ignored and every child inherits it: both forms of the launcher give the binary the default
# back (a binary that asks for its own disposition), and without the launcher it stays ignored (the control)
mk askpipe 'exec perl -MPOSIX -e "my \$old = POSIX::SigAction->new; sigaction(SIGPIPE, undef, \$old); print qq(SIGPIPE-), (\$old->handler eq q(IGNORE) ? q(ignored) : q(default)), qq(\\n)"'
direct="$(trap '' PIPE; "$tmp/askpipe" 2>&1)"
wrapped="$(trap '' PIPE; bash "$script" "$tmp/e12" askpipe "$tmp/askpipe" 2>&1)"
execed="$(trap '' PIPE; bash "$script" --exec "$tmp/askpipe" 2>&1)"
[ "$direct" = "SIGPIPE-ignored" ] && [ "$wrapped" = "SIGPIPE-default" ] && [ "$execed" = "SIGPIPE-default" ]; check "SIGPIPE ignored outside is the default for the binary through the launcher, both forms (direct: $direct, launcher: $wrapped, --exec: $execed)" $?

# 13. a process the test leaves behind is named loudly, and the record says so
mk leaver2 'sleep 30 & echo "$!" >"$LEFTFILE"; sleep 1; exit 0'
LEFTFILE="$tmp/left2" bash "$script" "$tmp/e13" leaver2 "$tmp/leaver2" >"$tmp/e13.out" 2>&1
kill "$(cat "$tmp/left2")" 2>/dev/null
grep -q 'Test left a process behind.*sleep 30' "$tmp/e13.out" && grep -q '^left_behind=.*sleep 30' "$tmp/e13/exit.txt"; check "a process left behind is named in the log and in exit.txt" $?

echo "passed $pass, failed $fail"
[ "$fail" -eq 0 ]
