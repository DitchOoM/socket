#!/usr/bin/env bash
#
# Tests for scripts/android-hang-dump.sh with a fake `adb`: every live process of each named package gets SIGQUIT and a native
# backtrace file, a package with no process costs nothing, and nothing the device cannot answer fails the script.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
script="$here/../../../scripts/android-hang-dump.sh"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
pass=0
fail=0
mkdir -p "$tmp/bin"
cat > "$tmp/bin/adb" <<'ADB'
#!/usr/bin/env bash
echo "adb $*" >> "$FAKE_DIR/calls"
case "$*" in
  "shell pidof com.example.test") printf '4242\r\n' ;;
  "shell pidof com.example") printf '4141\r\n4142\r\n' ;;
  "shell pidof gone") exit 1 ;;
  "shell debuggerd -b "*) echo "native backtrace of ${@: -1}" ;;
esac
exit 0
ADB
chmod +x "$tmp/bin/adb"

check() { # <name> <status>
  if [ "$2" -eq 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; cat "$tmp/calls" 2>/dev/null; fail=$((fail + 1)); fi
}

PATH="$tmp/bin:$PATH" FAKE_DIR="$tmp" HANG_DUMP_SETTLE=0 "$script" "$tmp/out" R8-1 com.example.test com.example gone > "$tmp/stdout" 2>&1
rc=$?
[ "$rc" -eq 0 ]; check "exits 0" $?
for pid in 4242 4141 4142; do
  grep -qx "adb shell kill -3 $pid" "$tmp/calls"; check "SIGQUIT to pid $pid" $?
  grep -q "native backtrace of $pid" "$tmp/out/native-threads-R8-1-$pid.txt"; check "native backtrace of pid $pid kept" $?
done
[ "$(grep -c 'kill -3' "$tmp/calls")" -eq 3 ]; check "a package with no process is not signalled" $?

PATH="$tmp/bin:$PATH" FAKE_DIR="$tmp" HANG_DUMP_SETTLE=0 "$script" > /dev/null 2>&1
[ $? -ne 0 ]; check "no arguments is a usage error" $?

# The three device loops end a hung run themselves (a bound on the Gradle or instrument call) and dump the app's threads first,
# read from the scripts as they cannot run without an emulator.
root="$here/../../.."
for f in android-benchmark.sh android-heap-verify.sh android-trace-crash-hunt.sh; do
  grep -qE 'timeout .*(gradlew|adb shell am instrument)' "$root/scripts/$f" && grep -q 'rc" -eq 124' "$root/scripts/$f" && grep -q 'android-hang-dump.sh' "$root/scripts/$f"
  check "$f bounds its run and dumps the app's threads when the bound ends it" $?
done

echo "passed: $pass, failed: $fail"
[ "$fail" -eq 0 ]
