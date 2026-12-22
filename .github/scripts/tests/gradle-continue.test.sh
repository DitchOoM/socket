#!/usr/bin/env bash
#
# A lane that runs more than one test task passes --continue, so one failing module does not hide the rest. Read from the
# workflow and script text: the lanes below ran several modules' tests in one Gradle call and stopped at the first red.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../../.." && pwd)"
fail=0
bad() { echo "FAIL: $*"; fail=1; }

# <file> <fixed text that starts the Gradle call> <lines to read after it>
need() {
  local file="$root/$1" start="$2" span="$3"
  grep -qF -- "$start" "$file" || { bad "$1: the call starting '$start' is gone; update this test"; return; }
  grep -A"$span" -F -- "$start" "$file" | grep -q -- '--continue' || bad "$1: the call starting '$start' lacks --continue"
}

need .github/workflows/build-linux.yaml ':jvmTest :tcp:jvmTest :tcp:jvmAllocationC1Test :tcp:jvmAllocationNarrowCacheTest :jsTest :tcp:jsTest' 40
need .github/workflows/review.yaml 'run: ./gradlew :jvmTest :tcp:jvmTest :udp:jvmTest :quic-quiche:jvmTest' 0
need .github/workflows/build-apple.yaml '${{ matrix.shard.testArgs }}' 2
need scripts/android-emulator-tests.sh './gradlew $SHARD_TASKS $SHARD_ARGS' 0
# The lanes that already had it keep it.
need .github/workflows/build-apple.yaml ':jvmTest :tcp:jvmTest -PappleTargets=false' 0
need .github/workflows/build-linux.yaml ':jvmTest :tcp:jvmTest :network-monitor:jvmTest' 6

[ "$fail" -eq 0 ] && echo "ok: every multi-task test lane passes --continue"
exit "$fail"
