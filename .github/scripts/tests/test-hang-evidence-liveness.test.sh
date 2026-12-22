#!/usr/bin/env bash
# test-hang-evidence.sh with EVIDENCE_QUIET_FILE: evidence is taken when the step's output has been silent for EVIDENCE_QUIET
# seconds, not at a clock. A fake worker whose log keeps growing (slow and alive) is left alone however long that lasts; one whose log has
# stopped (really stuck) gets its threads kept and is stopped.
set -uo pipefail
here=$(cd "$(dirname "$0")" && pwd)
dir=$(mktemp -d)
trap 'kill -KILL "${jvm:-}" "${feeder:-}" "${ev:-}" 2>/dev/null || true; rm -rf "$dir"' EXIT
pass=0 fail=0
check() { if [ "$2" = 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; fail=$((fail + 1)); fi; }
cat > "$dir/LivenessProbe.java" <<'J'
public class LivenessProbe { public static void main(String[] a) throws Exception { System.out.println("up"); Thread.sleep(600_000); } }
J
javac -d "$dir" "$dir/LivenessProbe.java" || exit 1
java -cp "$dir" LivenessProbe "$dir" > "$dir/out.txt" 2>&1 &
jvm=$!
disown "$jvm"
for _ in $(seq 1 300); do grep -q '^up$' "$dir/out.txt" && break; sleep 0.1; done
log="$dir/gradle.log"; : > "$log"
# Slow and alive: a line a second for 20 seconds, with EVIDENCE_QUIET=4: nothing is taken, the worker is left running.
( for _ in $(seq 1 20); do echo "TEST RUNNING slow model check" >> "$log"; sleep 1; done ) &
feeder=$!
EVIDENCE_PATTERN="LivenessProbe $dir" EVIDENCE_GRACE=2 EVIDENCE_QUIET_FILE="$log" EVIDENCE_QUIET=4 EVIDENCE_POLL=1 \
  bash "$here/../test-hang-evidence.sh" 0 "$dir/o" > "$dir/ev.txt" 2>&1 &
ev=$!
sleep 14
kill -0 "$ev" 2>/dev/null; check "slow and alive: still waiting after 14 s of output" $?
[ ! -e "$dir/o/threads-$jvm.txt" ]; check "slow and alive: no evidence taken" $?
kill -0 "$jvm" 2>/dev/null; check "slow and alive: the worker is still running" $?
# Really stuck: the output stops after second 20; within QUIET + a poll + the evidence, the threads are kept and the worker is gone.
for _ in $(seq 1 150); do kill -0 "$ev" 2>/dev/null || break; sleep 1; done # the evidence script ends when the worker is stopped
[ -s "$dir/o/threads-$jvm.txt" ]; check "really stuck: its threads are kept once the output has been silent for 4 s" $?
for _ in $(seq 1 100); do case "$(ps -o stat= -p "$jvm" 2>/dev/null || true)" in "" | Z*) break ;; esac; sleep 0.1; done
case "$(ps -o stat= -p "$jvm" 2>/dev/null || true)" in "" | Z*) true ;; *) false ;; esac; check "really stuck: the worker is stopped" $?
# The steps that used a clock now wait for silence, and tee Gradle's output into the file the evidence script reads.
wf="${LINUX_WORKFLOW:-$here/../../workflows/build-linux.yaml}"
clock=$(grep -c 'test-hang-evidence.sh "$(.github/scripts/runner-health.sh hang-wait 2100' "$wf")
quiet=$(grep -c 'EVIDENCE_QUIET_FILE="$LOG" EVIDENCE_QUIET=900 .github/scripts/test-hang-evidence.sh 0 &' "$wf")
tees=$(grep -c 'tee -a "$LOG"\|tee /tmp/gradle-jdk21.log "$LOG"' "$wf")
[ "$clock" = 0 ]; check "no step of the Linux workflow waits for the hang evidence by a 2100 s clock ($clock left)" $?
[ "$quiet" = 3 ] && [ "$tees" -ge 3 ]; check "the three lincheck / JDK 21 steps wait for 900 s of silence and tee into that file ($quiet steps, $tees tees)" $?
[ "$fail" -eq 0 ] || { echo "--- evidence log"; head -20 "$dir/ev.txt"; ls -la "$dir/o" 2>&1 | head; }
echo "passed=$pass failed=$fail"
[ "$fail" -eq 0 ]
