#!/usr/bin/env bash
# test-hang-evidence.sh with EVIDENCE_QUIET_FILE: evidence is taken when the step's output has been silent for EVIDENCE_QUIET seconds, not at a
# clock. Nothing here is judged by how long anything takes: the script's `sleep` is a fake that returns at once and counts its calls, and the
# output's silence is set by the log file's modification time (touch -t), a day apart. A fake worker whose log is fresh (slow and alive) is
# left alone through a hundred polls however fast or slow the machine runs them; one whose log is a day old (really stuck) has its threads kept and
# is stopped.
set -uo pipefail
here=$(cd "$(dirname "$0")" && pwd)
dir=$(mktemp -d)
trap 'kill -KILL "${jvm:-}" "${ev:-}" 2>/dev/null || true; rm -rf "$dir"' EXIT
pass=0 fail=0
check() { if [ "$2" = 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; fail=$((fail + 1)); fi; }
cat > "$dir/LivenessProbe.java" <<'J'
public class LivenessProbe { public static void main(String[] a) throws Exception { System.out.println("up"); Thread.sleep(600_000); } }
J
javac -d "$dir" "$dir/LivenessProbe.java" || exit 1
java -cp "$dir" LivenessProbe "$dir" > "$dir/out.txt" 2>&1 &
jvm=$!
disown "$jvm"
until grep -q '^up$' "$dir/out.txt"; do /bin/sleep 0.1; done
mkdir -p "$dir/bin"
# The script's sleeps return at once and count themselves; a poll that sees a silent log never needs a real second.
cat > "$dir/bin/sleep" <<'S'
#!/bin/sh
echo x >> "$FAKE_SLEEP_COUNT"
/bin/sleep 0.01
S
chmod +x "$dir/bin/sleep"
: > "$dir/sleeps"
log="$dir/gradle.log"; : > "$log"
now=$(date +%Y%m%d%H%M.%S)
day_ago=$(date -v-1d +%Y%m%d%H%M.%S 2> /dev/null || date -d '1 day ago' +%Y%m%d%H%M.%S)
touch -t "$now" "$log"
PATH="$dir/bin:$PATH" FAKE_SLEEP_COUNT="$dir/sleeps" EVIDENCE_PATTERN="LivenessProbe $dir" EVIDENCE_GRACE=2 \
  EVIDENCE_QUIET_FILE="$log" EVIDENCE_QUIET=900 EVIDENCE_POLL=1 \
  bash "$here/../test-hang-evidence.sh" 0 "$dir/o" > "$dir/ev.txt" 2>&1 &
ev=$!
# A fresh log: the script polls (its fake sleep is called) a hundred times and takes nothing.
until [ "$(wc -l < "$dir/sleeps")" -ge 100 ]; do /bin/sleep 0.05; done
kill -0 "$ev" 2>/dev/null; check "slow and alive: still waiting after 100 polls of a fresh log" $?
[ ! -e "$dir/o/threads-$jvm.txt" ]; check "slow and alive: no evidence taken" $?
kill -0 "$jvm" 2>/dev/null; check "slow and alive: the worker is still running" $?
# The output stops (its last line is a day old): the next poll takes the evidence and stops the worker.
touch -t "$day_ago" "$log"
while kill -0 "$ev" 2>/dev/null; do /bin/sleep 0.2; done
[ -s "$dir/o/threads-$jvm.txt" ]; check "really stuck: its threads are kept once the output is silent" $?
grep -q "^::error title=Stopped by our hang watchdog::test-hang-evidence.sh stopped the test worker(s) $jvm: the step printed nothing for 900 s" "$dir/ev.txt"; check "really stuck: what was stopped, and why, is an annotation the run summary reads" $?
case "$(ps -o stat= -p "$jvm" 2>/dev/null || true)" in "" | Z*) true ;; *) false ;; esac; check "really stuck: the worker is stopped" $?
wf="${LINUX_WORKFLOW:-$here/../../workflows/build-linux.yaml}"
clock=$(grep -c 'test-hang-evidence.sh "$(.github/scripts/runner-health.sh hang-wait ' "$wf")
quiet=$(grep -c 'EVIDENCE_QUIET_FILE="$LOG" EVIDENCE_QUIET=900 .github/scripts/test-hang-evidence.sh 0 &' "$wf")
tees=$(grep -c 'tee -a "$LOG"\|tee /tmp/gradle-jdk21.log "$LOG"' "$wf")
[ "$clock" = 0 ]; check "no step of the Linux workflow waits for the hang evidence by a clock ($clock left)" $?
[ "$quiet" = 4 ] && [ "$tees" -ge 5 ]; check "the lincheck, JDK 21 and quiche JVM steps wait for 900 s of silence and tee into that file ($quiet steps, $tees tees)" $?
[ "$fail" -eq 0 ] || { echo "--- evidence log"; head -20 "$dir/ev.txt"; ls -la "$dir/o" 2>&1 | head; }
echo "passed=$pass failed=$fail"
[ "$fail" -eq 0 ]
