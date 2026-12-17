#!/usr/bin/env bash
#
# Tests for soak-evidence.sh with fake gdb and sample: the stuck process's stacks come from gdb where there is one and from
# sample where there is not, a death on a signal keeps the backtraces of its cores and the crash reports newer than the run's
# marker (and not older ones), and nothing fails the script.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
script="$here/../soak-evidence.sh"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
pass=0
fail=0

check() { # <name> <status>
  if [ "$2" -eq 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; ls -R "$tmp/out" 2>/dev/null; fail=$((fail + 1)); fi
}

cat > "$tmp/gdb" <<'GDB'
#!/usr/bin/env bash
[ "$1" = "--version" ] && { echo "GNU gdb fake"; exit 0; }
echo "gdb threads of pid $2"
GDB
cat > "$tmp/sample" <<'SAMPLE'
#!/usr/bin/env bash
file=""; while [ $# -gt 0 ]; do [ "$1" = "-file" ] && file=$2; shift; done
echo "sampled" > "$file"
SAMPLE
chmod +x "$tmp/gdb" "$tmp/sample"

SOAK_GDB="$tmp/gdb" SOAK_SUDO= "$script" hang 4321 /x/test.kexe "$tmp/out" > /dev/null 2>&1; rc=$?
[ "$rc" -eq 0 ] && grep -q 'gdb threads of pid 4321' "$tmp/out/hang-stacks-test.kexe-4321.txt"; check "a stuck process's threads come from gdb" $?

SOAK_GDB="$tmp/nogdb" SOAK_SAMPLE="$tmp/sample" "$script" hang 77 /x/test.kexe "$tmp/out2" > /dev/null 2>&1
grep -q sampled "$tmp/out2/hang-sample-test.kexe-77.txt"; check "without gdb the threads come from sample" $?

SOAK_GDB="$tmp/nogdb" SOAK_SAMPLE="$tmp/nosample" "$script" hang 5 /x/test.kexe "$tmp/out3" > /dev/null 2>&1; rc=$?
[ "$rc" -eq 0 ] && grep -q 'was not dumped' "$tmp/out3/hang-stacks-test.kexe-5.txt"; check "with neither tool the miss is said and the script still succeeds" $?

mkdir -p "$tmp/reports"
echo old > "$tmp/reports/old.ips"; sleep 1
touch "$tmp/marker"; sleep 1
echo new > "$tmp/reports/new.ips"
SOAK_REPORTS_DIR="$tmp/reports" "$script" crash /x/test.kexe 139 "$tmp/marker" "$tmp/out4" > /dev/null 2>&1
[ -f "$tmp/out4/new.ips.gz" ] && [ ! -e "$tmp/out4/old.ips.gz" ]; check "only the crash reports newer than the run's marker are kept" $?

cat > "$tmp/crashscript" <<'CS'
#!/usr/bin/env bash
echo "$*" > "$CALLS"
echo "backtrace" > "$2/crash-core.test.1.txt"
CS
chmod +x "$tmp/crashscript"
mkdir -p "$tmp/nc"
touch "$tmp/marker2"; sleep 1
NATIVE_CRASH="$tmp/crashscript" NATIVE_CRASH_DIR="$tmp/nc" CALLS="$tmp/calls" SOAK_REPORTS_DIR="$tmp/none" \
  "$script" crash /x/test.kexe 139 "$tmp/marker2" "$tmp/out5" > /dev/null 2>&1
grep -q "cores $tmp/nc /x/test.kexe $tmp/marker2 139" "$tmp/calls" && [ -f "$tmp/out5/crash-core.test.1.txt" ]; check "a signal death on Linux has its cores read and the backtraces kept" $?

"$script" nonsense > /dev/null 2>&1; [ $? -eq 2 ]; check "an unknown mode is a usage error" $?

echo "passed: $pass, failed: $fail"
[ "$fail" -eq 0 ]
