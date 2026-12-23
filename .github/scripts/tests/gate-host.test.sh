#!/usr/bin/env bash
#
# Tests for scripts/gate-host.sh (the machine choice of `gate-snapshot.sh --host auto`) with faked machines: a stub ssh
# that answers the probe from a file (or is unreachable), a stub `top` for this Mac, and real slot lock files held by
# background python processes. Covers: least busy of the free machines, unreachable fallback, full machines, what
# cannot run where (Apple/Android/JS/lint off alien; Lincheck only on this Mac; harness only on alien lane A;
# timing/allocation only under 70% CPU), the exit codes and that the reason is printed.
# shellcheck disable=SC2154
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
script="$here/../../../scripts/gate-host.sh"
tmp="$(cd "$(mktemp -d)" && pwd -P)"
bg=()
trap 'for p in ${bg[@]+"${bg[@]}"}; do kill "$p" 2>/dev/null; done; rm -rf "$tmp"' EXIT
pass=0 fail=0
check() { if [ "$2" -eq 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; echo "$OUT"; echo "$ERR"; fail=$((fail + 1)); fi; }

fake="$tmp/fake" bin="$tmp/bin" root="$tmp/root"
mkdir -p "$fake" "$bin" "$root/.locks"
# The local probe reads CPU use the way this machine does (`top` on a Mac, /proc/stat on Linux); the tests fake `top`, so they say they are on a Mac.
export GATE_HOST_OS=Darwin
cat >"$bin/top" <<STUB
#!/usr/bin/env bash
# Two samples, as top -l 2 gives them: the first is no reading of now.
echo "CPU usage: 1.0% user, 1.0% sys, 50.0% idle"
echo "CPU usage: 1.0% user, 1.0% sys, \$(cat "$fake/local.idle")% idle"
STUB
cat >"$bin/ssh" <<STUB
#!/usr/bin/env bash
while [ \$# -gt 0 ]; do case "\$1" in -o) shift 2 ;; -*) shift ;; *) break ;; esac; done
h="\$1"
[ -e "$fake/\$h.down" ] && exit 255
cat "$fake/\$h.probe"
STUB
# No CI job runs here unless a test says so.
: >"$fake/local.ps"
cat >"$bin/ps" <<STUB
#!/usr/bin/env bash
cat "$fake/local.ps"
STUB
chmod +x "$bin"/*
export PATH="$bin:$PATH" GATE_SNAPSHOT_ROOT="$root" GATE_SNAPSHOT_SLOTS=2

set_local() { echo "$1" >"$fake/local.idle"; }              # idle %
probe() { echo "$2" >"$fake/$1.probe"; rm -f "$fake/$1.down"; }
down() { touch "$fake/$1.down"; }
hold() { # <slot index>: hold a real slot lock until the end of the test
  python3 -c 'import fcntl,sys,time; f=open(sys.argv[1],"a"); fcntl.flock(f, fcntl.LOCK_EX); print("held", flush=True); time.sleep(300)' "$root/.locks/slot-$1.lock" >"$tmp/hold.$1" &
  bg+=($!)
  while ! grep -q held "$tmp/hold.$1" 2>/dev/null; do sleep 0.05; done
}
run() { OUT="$("$script" "$@" 2>"$tmp/err")"; rc=$?; ERR="$(cat "$tmp/err")"; }
chose() { printf '%s' "$OUT" | grep -q "^choice=$1 "; }

set_local 80   # 20% busy
probe laptop "cpu=5 free=4"
probe alien "cpu=30 free=0 laneA=free laneB=free"

run :tcp:jvmTest
check "idle machines: the least busy by CPU wins (alien 30%, local 20%, laptop 5% -> laptop)" "$([ $rc -eq 0 ] && chose laptop && printf '%s' "$OUT" | grep -q 'CPU 5%' && echo 0 || echo 1)"
check "every machine is described with its reason on stderr" "$(printf '%s' "$ERR" | grep -q 'gate-host: local: CPU 20%, free: 2 of 2' && printf '%s' "$ERR" | grep -q 'gate-host: alien: CPU 30%, free: lane B' && echo 0 || echo 1)"

probe alien "cpu=1 free=0 laneA=free laneB=free"
run :tcp:jvmTest
check "a JVM-only gate may use alien: idle alien wins" "$([ $rc -eq 0 ] && chose alien-B && echo 0 || echo 1)"
probe alien "cpu=1 free=0 laneA=free laneB=busy"
run :tcp:jvmTest
check "alien lane B held, lane A free: a plain JVM gate takes lane A" "$([ $rc -eq 0 ] && chose alien-A && echo 0 || echo 1)"
probe alien "cpu=1 free=0 laneA=free laneB=busy laneC=free"
run :tcp:jvmTest
check "B held, C and A free: the first free of B, C, A is C" "$([ $rc -eq 0 ] && chose alien-C && echo 0 || echo 1)"
probe alien "cpu=1 free=0 laneA=free laneB=free laneC=free"
run :tcp:jvmTest
check "all three free: B first" "$([ $rc -eq 0 ] && chose alien-B && echo 0 || echo 1)"
probe alien "cpu=1 free=0 laneA=busy laneB=busy laneC=busy"
run :tcp:jvmTest
check "alien both lanes held: not chosen" "$([ $rc -eq 0 ] && chose laptop && printf '%s' "$ERR" | grep -q 'every lane (B, C, A) is held' && echo 0 || echo 1)"
probe alien "cpu=1 free=0 laneA=free laneB=free"

run :tcp:macosArm64Test
check "a macOS task never goes to alien even when alien is the idlest" "$([ $rc -eq 0 ] && chose laptop && printf '%s' "$ERR" | grep -q 'alien: .*need a Mac' && echo 0 || echo 1)"
for t in ktlintCheck checkKotlinAbi :tcp:jsNodeTest :tcp:testDebugUnitTest :tcp:iosSimulatorArm64Test ":tcp:jvmTest :tcp:macosArm64Test"; do
  run $t
  check "'$t' needs a Mac" "$([ $rc -eq 0 ] && ! chose 'alien-.' && echo 0 || echo 1)"
done

down laptop
run :tcp:macosArm64Test
check "laptop unreachable: falls back to this Mac and says so" "$([ $rc -eq 0 ] && chose local && printf '%s' "$ERR" | grep -q 'laptop: skipped: unreachable' && echo 0 || echo 1)"
probe laptop "cpu=5 free=4"

hold 0; hold 1
run :tcp:macosArm64Test
check "this Mac full: the laptop" "$([ $rc -eq 0 ] && chose laptop && printf '%s' "$ERR" | grep -q 'all 2 slots busy' && echo 0 || echo 1)"
probe laptop "cpu=5 free=0"
run :tcp:macosArm64Test
check "every Mac full and the task needs a Mac: exit 3, not alien" "$([ $rc -eq 3 ] && ! chose 'alien-.' && echo 0 || echo 1)"
run :tcp:jvmTest
check "a JVM task with the Macs full goes to alien" "$([ $rc -eq 0 ] && chose alien-B && echo 0 || echo 1)"
run help --init-script scripts/gate-graph.init.gradle -Dgate.graph.out=graph.txt
check "help with the graph init script only configures: with the Macs full it goes to alien" "$([ $rc -eq 0 ] && chose alien-B && echo 0 || echo 1)"
for p in "${bg[@]}"; do kill "$p" 2>/dev/null; done; bg=()

probe alien "cpu=3 free=0 laneA=free laneB=free laneC=free"
run :tcp:linuxX64Test
check "a Linux native task goes to alien only, even with the Macs idle" "$([ $rc -eq 0 ] && chose alien-B && printf '%s' "$ERR" | grep -q 'local: .*run only on alien' && echo 0 || echo 1)"
run linuxX64TestBinaries :tcp:linuxX64TestBinaries
check "the Linux test-binaries aggregator is a Linux native task: alien" "$([ $rc -eq 0 ] && chose 'alien-.' && echo 0 || echo 1)"
run :network-monitor:netnsJvmProbeClasspath :network-monitor:linuxX64Test
check "the netns probe classpath dump is a JVM task: it rides with Linux native tests to alien" "$([ $rc -eq 0 ] && chose 'alien-.' && echo 0 || echo 1)"
run :tcp:compileKotlinLinuxX64 :tcp:linkDebugTestLinuxX64 :tcp:linuxX64Test
check "Linux native compile, link and test together: alien" "$([ $rc -eq 0 ] && chose 'alien-.' && echo 0 || echo 1)"
probe alien "cpu=3 free=0 laneA=busy laneB=busy laneC=busy"
run :tcp:linuxX64Test
check "Linux native with every alien lane held: wait (exit 3), never a Mac" "$([ $rc -eq 3 ] && echo 0 || echo 1)"
probe alien "cpu=3 free=0 laneA=free laneB=free laneC=free"
run :tcp:linuxX64Test :tcp:macosArm64Test
check "Linux native plus a Mac task: split them (exit 2)" "$([ $rc -eq 2 ] && printf '%s' "$ERR" | grep -q 'split the list' && echo 0 || echo 1)"
run :tcp:linuxX64Test :tcp:jvmTest
check "Linux native plus a JVM task: alien" "$([ $rc -eq 0 ] && chose 'alien-.' && echo 0 || echo 1)"

run :quic-quiche:lincheckTest
check "Lincheck: this Mac only, even when the laptop is idler" "$([ $rc -eq 0 ] && chose local && printf '%s' "$ERR" | grep -q 'laptop: .*Lincheck runs on this Mac' && echo 0 || echo 1)"

run :quic-quiche:lincheckTest :tcp:macosArm64Test
check "Lincheck plus a Mac task: this Mac" "$([ $rc -eq 0 ] && chose local && echo 0 || echo 1)"

run :quic-quiche:jvmHarnessTest
check "a harness task: alien lane A" "$([ $rc -eq 0 ] && chose alien-A && printf '%s' "$ERR" | grep -q 'local: .*only on alien lane A' && echo 0 || echo 1)"
probe alien "cpu=1 free=0 laneA=busy laneB=free"
run :quic-quiche:jvmHarnessTest
check "harness with lane A held: wait (exit 3), never lane B" "$([ $rc -eq 3 ] && echo 0 || echo 1)"
probe alien "cpu=1 free=0 laneA=free laneB=free"
down alien
run :quic-quiche:jvmHarnessTest
check "harness with alien unreachable: no machine (exit 2)" "$([ $rc -eq 2 ] && echo 0 || echo 1)"
probe alien "cpu=1 free=0 laneA=free laneB=free"
run :quic-quiche:jvmHarnessTest :tcp:macosArm64Test
check "harness plus a Mac task: cannot be placed (exit 2)" "$([ $rc -eq 2 ] && printf '%s' "$ERR" | grep -q 'split them' && echo 0 || echo 1)"
run :quic-quiche:lincheckTest :quic-quiche:jvmHarnessTest
check "harness plus Lincheck: cannot be placed (exit 2)" "$([ $rc -eq 2 ] && echo 0 || echo 1)"

set_local 15; probe laptop "cpu=75 free=4"; probe alien "cpu=90 free=0 laneA=free laneB=free"
run :tcp:jvmAllocationTest
check "allocation task: only machines under 70% CPU (local 85% busy, laptop 75%, alien 90%) -> wait" "$([ $rc -eq 3 ] && printf '%s' "$ERR" | grep -q 'over 70%' && echo 0 || echo 1)"
run :tcp:macosArm64Test
check "a plain task is not held back by CPU use" "$([ $rc -eq 0 ] && chose laptop && echo 0 || echo 1)"
probe laptop "cpu=40 free=4"
run :tcp:jvmAllocationC1Test :tcp:jvmTest
check "allocation task goes to the machine under 70% (laptop 40%)" "$([ $rc -eq 0 ] && chose laptop && echo 0 || echo 1)"

set_local 50; probe laptop "cpu=50 free=4"
run :tcp:macosArm64Test
check "a tie goes to the earlier machine in the list (this Mac)" "$([ $rc -eq 0 ] && chose local && echo 0 || echo 1)"

run -PfooBar=1 --tests '*X*' :tcp:macosArm64Test
check "options and their values are not read as tasks" "$([ $rc -eq 0 ] && echo 0 || echo 1)"

# Classification is by TASK names: a test filter or any option value is not a task.
set_local 80; probe laptop "cpu=5 free=4"; probe alien "cpu=1 free=0 laneA=busy laneB=free"
run :quic-quiche:jvmTest --tests '*QuicInteropEndpointPairTests*'
check "with lane A held, a --tests filter naming interop still gets alien lane B (it is not a harness run)" "$([ $rc -eq 0 ] && chose alien-B && echo 0 || echo 1)"
run :quic-quiche:jvmTest -x :quic-quiche:harnessCheck
check "the value of -x is not a task either" "$([ $rc -eq 0 ] && chose alien-B && echo 0 || echo 1)"
run :quic-quiche:quicInteropHarnessTest
check "a task that IS a harness task still needs alien lane A (held: wait, exit 3)" "$([ $rc -eq 3 ] && echo 0 || echo 1)"
# A Linux compile is Mac-capable (cross-compile): it mixes with Mac tasks; with Linux native tests it goes to alien.
run :sans-io-testkit:compileKotlinLinuxX64 :sans-io:macosArm64Test
check "a Linux compile with a Mac task is a Mac list" "$([ $rc -eq 0 ] && ! chose 'alien-.' && echo 0 || echo 1)"
# A list that cannot go to one machine names which task needs which, on stdout's last line and stderr, and exits 2 at once.
run :tcp:linuxX64Test :tcp:macosArm64Test
check "Linux native tests + a Mac task: exit 2, the last stdout line names both sides" "$([ $rc -eq 2 ] && printf '%s' "$OUT" | tail -1 | grep -q 'split the list: \[:tcp:linuxX64Test\].*\[:tcp:macosArm64Test\] need a Mac' && echo 0 || echo 1)"

# Room for one more gate, by scripts/gate-load.sh's reading: 25 % idle, 40 % while another project's CI job runs on the machine.
with_hosts() { local list="$1"; shift; export GATE_HOSTS="$list"; run "$@"; unset GATE_HOSTS; }
set_local 24
with_hosts local:8 :tcp:macosArm64Test
check "24 % idle: no room, wait (exit 3), and it says at what a gate starts" "$([ $rc -eq 3 ] && printf '%s' "$ERR" | grep -q 'no room: a gate starts there at 25% idle$' && echo 0 || echo 1)"
set_local 25
with_hosts local:8 :tcp:macosArm64Test
check "25 % idle: room" "$([ $rc -eq 0 ] && chose local && echo 0 || echo 1)"
echo "/Users/x/actions-runner/bin/Runner.Worker spawnclient 123 126" >"$fake/local.ps"; set_local 39
with_hosts local:8 :tcp:macosArm64Test
check "39 % idle while a CI job runs here: no room" "$([ $rc -eq 3 ] && printf '%s' "$ERR" | grep -q 'at 40% idle (a CI job of another project runs there)' && echo 0 || echo 1)"
set_local 40
with_hosts local:8 :tcp:macosArm64Test
check "40 % idle while a CI job runs here: room" "$([ $rc -eq 0 ] && chose local && echo 0 || echo 1)"
: >"$fake/local.ps"; set_local 90; probe laptop "cpu=70 free=4 ci=1 need=40"
with_hosts "laptop:4" :tcp:macosArm64Test
check "the laptop with 30 % idle and a CI job has no room" "$([ $rc -eq 3 ] && echo 0 || echo 1)"
probe alien "cpu=95 free=0 ci=1 need=40 laneA=free laneB=free"
with_hosts alien :tcp:jvmTest
check "a free lane of alien is taken whatever the rest of that machine does" "$([ $rc -eq 0 ] && chose alien-B && echo 0 || echo 1)"

# gate-snapshot.sh asks for this beside a Mac gate.
probe alien "cpu=5 free=0 laneA=busy laneB=free"
with_hosts alien compileKotlinLinuxX64 compileTestKotlinLinuxX64
check "the Linux compile of all modules may go to alien" "$([ $rc -eq 0 ] && chose alien-B && echo 0 || echo 1)"
with_hosts alien compileKotlinLinuxX64 :tcp:macosArm64Test
check "with a Mac task beside it it may not" "$([ $rc -ne 0 ] && echo 0 || echo 1)"

echo "$pass passed, $fail failed"
[ "$fail" -eq 0 ]
