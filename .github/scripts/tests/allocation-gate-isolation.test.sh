#!/usr/bin/env bash
#
# scripts/AllocationGateIsolationCheck.java: its own selftest passes, the real tree passes, and on a copy of the real
# sources it fails, naming the class, when a registered gate leaves the registry, when a new test class reads the thread
# allocation counters outside it, and when the build stops leaving the allocation task out of CI's JFR recording.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../../.." && pwd)"
check="$root/scripts/AllocationGateIsolationCheck.java"
pass=0
fail=0

expect() { # <name> <expected-exit> <needle> <args...>
  local name="$1" want="$2" needle="$3"; shift 3
  local out got
  out="$(java "$check" "$@" 2>&1)"; got=$?
  if [ "$want" != "$got" ] || ! grep -qF -- "$needle" <<<"$out"; then
    echo "FAIL: $name: expected exit $want and '$needle', got exit $got"; echo "$out" | sed 's/^/    /'
    fail=$((fail + 1)); return
  fi
  echo "ok: $name"; pass=$((pass + 1))
}

expect "the selftest" 0 "planted 7/7, clean 8/8" --selftest
expect "the real tree" 0 "every allocation gate is outside the instrumented tasks" "$root"

copy="$(mktemp -d)"
trap 'rm -rf "$copy"' EXIT
(cd "$root" && { git ls-files -z -- '*.kt' '*.java' build.gradle.kts gradle/allocation-gate-classes.txt 2>/dev/null; } | rsync -a --from0 --files-from=- ./ "$copy/")

sed -i.bak '/^com.ditchoom.tcp.internal.seat.LoopBuffersTest$/d' "$copy/gradle/allocation-gate-classes.txt"
expect "a gate dropped from the registry" 1 "com.ditchoom.tcp.internal.seat.LoopBuffersTest reads the allocation counters" "$copy"
mv "$copy/gradle/allocation-gate-classes.txt.bak" "$copy/gradle/allocation-gate-classes.txt"

mkdir -p "$copy/tcp/src/jvmTest/kotlin/planted"
cat > "$copy/tcp/src/jvmTest/kotlin/planted/PlantedTest.kt" <<'KT'
package planted

class PlantedTest {
    private val threads = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    @Test
    fun reads() {
        threads.getThreadAllocatedBytes(1)
    }
}
KT
expect "a new test class that reads the counters" 1 "planted.PlantedTest reads the allocation counters" "$copy"
rm -r "$copy/tcp/src/jvmTest/kotlin/planted"

sed -i.bak 's/name.contains("Allocation")/false/' "$copy/build.gradle.kts"
expect "a JFR block that records the allocation tasks" 1 "no longer leaves out tasks named" "$copy"

echo "$pass passed, $fail failed"
[ "$fail" -eq 0 ]
