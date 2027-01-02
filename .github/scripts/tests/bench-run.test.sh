#!/usr/bin/env bash
#
# .github/scripts/bench-run.sh: a benchmark that stands still is ended with its stacks and named, one that ends keeps its status, and a
# silence with no benchmark process is no hang. A small JVM of a name of its own stands for the fork: it never ends by itself (it slept 60 s
# once, and on a loaded machine was gone before the watch had looked), so a watch that does nothing ends at the limit of [run] and not as a pass.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
script="$here/../bench-run.sh"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
name="BenchFork$$"
fail() { echo "FAIL: $1"; cat "$work/out"; exit 1; }

mkdir "$work/classes"
printf 'public class %s { public static void main(String[] a) throws Exception { Thread.sleep(Long.MAX_VALUE); } }' "$name" > "$work/$name.java"
javac -d "$work/classes" "$work/$name.java" || exit 1
run() { BENCH_FORK_PATTERN=$name BENCH_QUIET=3 EVIDENCE_POLL=1 EVIDENCE_GRACE=5 timeout --kill-after=5 300 bash "$script" "$work/$1" "$work/$1.log" bash -c "$2" > "$work/out" 2>&1; }

run stands "echo '… com.example.Stands.still | size=64'; java -cp $work/classes $name"
[ $? = 1 ] || fail "a hung benchmark did not end the run with 1"
grep -q "::error title=A benchmark hung::.*com.example.Stands.still" "$work/out" || fail "the benchmark is not named"
grep -lq "$name.main" "$work"/stands/threads-*.txt || fail "no stack of the fork was kept"

run ends "echo one; exit 0"; [ $? = 0 ] || fail "a run that ended well did not say so"
run fails "echo one; exit 7"; [ $? = 7 ] || fail "the command's status was lost"
run quiet "echo compiling; sleep 6; echo done"; [ $? = 0 ] || fail "a silence with no fork was taken for a hang"
echo "PASS bench-run"
