#!/usr/bin/env bash
#
# Tests for the lost-adb-link handling: scripts/adb-link-loss.sh names a run whose test engine lost its
# adb link before installing anything, and scripts/adb-install-guard.sh records what the host and the
# device looked like when an adb command ended with 255, without changing what the engine sees.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
guard_src="$here/../../../scripts/adb-install-guard.sh"
# shellcheck source=scripts/adb-link-loss.sh
source "$here/../../../scripts/adb-link-loss.sh"
pass=0
fail=0
ok() { echo "ok: $1"; pass=$((pass + 1)); }
bad() { echo "FAIL: $1"; shift; for l in "$@"; do printf '    %s\n' "$l"; done; fail=$((fail + 1)); }

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

# From the journal of an API 24 run whose engine lost its link: the session's `adb version`, healthy
# device queries, then two shell commands ending 255 within 50 ms, and no install after them.
cat >"$tmp/lost.txt" <<'EOF'
00:02:24.200 start pid=11830 caller=java(4736) adb version
00:02:24.246 start pid=11849 caller=java(4736) adb -s emulator-5554 emu avd id
00:02:24.272 end   pid=11849 rc=0 24ms
00:02:27.610 start pid=11964 caller=java(11877) adb -s emulator-5554 shell getprop ro.build.version.release
00:02:27.651 end   pid=11964 rc=0 43ms
00:02:27.773 start pid=11985 caller=java(11877) adb -s emulator-5554 shell getprop
00:02:27.851 end   pid=11985 rc=0 79ms
00:02:27.936 start pid=12005 caller=java(11877) adb -s emulator-5554 shell cat /proc/meminfo
00:02:27.970 end   pid=12005 rc=0 35ms
00:02:28.023 start pid=12025 caller=java(11877) adb -s emulator-5554 shell cat /proc/cpuinfo
00:02:28.085 end   pid=12025 rc=255 51ms FAILED adb -s emulator-5554 shell cat /proc/cpuinfo | stderr: 
00:02:28.266 start pid=12048 caller=java(11877) adb -s emulator-5554 shell getprop ro.build.version.sdk
00:02:28.321 end   pid=12048 rc=255 46ms FAILED adb -s emulator-5554 shell getprop ro.build.version.sdk | stderr: 
EOF
# The same queries followed by an install: the 255 was survived.
cat >"$tmp/survived.txt" <<'EOF'
00:02:24.200 start pid=11830 caller=java(4736) adb version
00:02:24.246 start pid=11849 caller=java(4736) adb -s emulator-5554 emu avd id
00:02:24.272 end   pid=11849 rc=0 24ms
00:02:27.610 start pid=11964 caller=java(11877) adb -s emulator-5554 shell getprop ro.build.version.release
00:02:27.651 end   pid=11964 rc=0 43ms
00:02:27.773 start pid=11985 caller=java(11877) adb -s emulator-5554 shell getprop
00:02:27.851 end   pid=11985 rc=0 79ms
00:02:27.936 start pid=12005 caller=java(11877) adb -s emulator-5554 shell cat /proc/meminfo
00:02:27.970 end   pid=12005 rc=0 35ms
00:02:28.023 start pid=12025 caller=java(11877) adb -s emulator-5554 shell cat /proc/cpuinfo
00:02:28.085 end   pid=12025 rc=255 51ms FAILED adb -s emulator-5554 shell cat /proc/cpuinfo | stderr: 
00:02:28.266 start pid=12048 caller=java(11877) adb -s emulator-5554 shell getprop ro.build.version.sdk
00:02:28.321 end   pid=12048 rc=255 46ms FAILED adb -s emulator-5554 shell getprop ro.build.version.sdk | stderr: 
00:02:30.000 start pid=13000 (install guard) adb -s emulator-5554 install -t -g --user 0 /work/app.apk
00:02:31.000 end   pid=13000 (install guard) rc=0
EOF
# Healthy queries only.
head -n 7 "$tmp/lost.txt" >"$tmp/healthy.txt"

if out=$(engine_lost_adb_link "$tmp/lost.txt") && grep -q 'getprop ro.build.version.sdk' <<<"$out"; then
  ok "a 255 on a device query with no install after it is a lost link, naming the command"
else
  bad "a 255 with no install after it was not reported" "$out"
fi
if engine_lost_adb_link "$tmp/survived.txt" >/dev/null; then
  bad "a 255 followed by an install was reported"
else
  ok "a 255 followed by an install is not reported"
fi
if engine_lost_adb_link "$tmp/healthy.txt" >/dev/null; then
  bad "a journal with no 255 was reported"
else
  ok "a journal with no 255 is not reported"
fi
if engine_lost_adb_link "$tmp/missing.txt" >/dev/null; then
  bad "a missing journal was reported"
else
  ok "a missing journal is not reported"
fi

# Verbatim from an API 24 run whose tests ran and finished: `test -d` on the additional_test_output
# directory ended 255 after the instrumentation had run (the engine's post-run cleanup), twice.
fixtures="$here/fixtures/api24-abort"
if out=$(engine_lost_adb_link "$fixtures/adb-journal.txt"); then
  bad "a 255 on the post-run output-directory probe of a session that installed and ran was reported" "$out"
else
  ok "a 255 in a session that installed and ran is not reported, whatever follows it"
fi
# A session that ends before any install, after an earlier healthy session: only the later one is lost.
{ cat "$tmp/survived.txt"; sed -n 1p "$tmp/lost.txt"; sed -n 4,13p "$tmp/lost.txt"; } >"$tmp/two.txt"
if out=$(engine_lost_adb_link "$tmp/two.txt") && grep -q 'getprop ro.build.version.sdk' <<<"$out"; then
  ok "a later session that lost its link is reported although an earlier one installed"
else
  bad "a later session's lost link was hidden by an earlier session's install" "$out"
fi

# Verbatim from the API 35 run 46778418945: the lane's own boot-time commands end 255 when the link
# drops under them, before the engine's first `adb version`; the engine's session then installs and
# runs, and the link breaks again under its `am instrument`.
cat >"$tmp/boot-then-run.txt" <<'EOF'
00:29:42.507 start pid=3709 caller=bash(3685) adb logcat -v threadtime
00:29:42.659 start pid=3755 caller=bash(3747) adb shell cat /proc/351/maps
00:29:42.714 end   pid=3709 rc=255 201ms FAILED adb logcat -v threadtime | stderr:
00:29:42.716 end   pid=3755 rc=255 49ms FAILED adb shell cat /proc/351/maps | stderr:
00:33:00.340 start pid=8370 caller=java(4560) adb version
00:33:01.247 start pid=8426 caller=java(8381) adb -s emulator-5554 shell getprop ro.build.version.release
00:33:01.263 end   pid=8426 rc=0 16ms
00:33:01.764 start pid=8610 (install guard) adb -s emulator-5554 install --bypass-low-target-sdk-block -t -g --user 0 /work/socket-quic-quiche-debug-androidTest.apk
00:33:02.778 end   pid=8610 (install guard) rc=0
00:33:02.948 start pid=8731 caller=java(8381) adb -s emulator-5554 shell am instrument -r -w com.ditchoom.socket.quic.quiche.test/com.ditchoom.socket.quic.HeapCheckedTestRunner
00:38:11.654 end   pid=4144 rc=255 507253ms FAILED adb logcat -v threadtime -T 12-02 00:29:42.529 | stderr:
00:38:11.653 end   pid=8731 rc=255 308697ms FAILED adb -s emulator-5554 shell am instrument -r -w com.ditchoom.socket.quic.quiche.test/com.ditchoom.socket.quic.HeapCheckedTestRunner | stderr:
00:38:11.868 end   pid=14092 rc=1 25ms FAILED adb -s emulator-5554 shell am get-current-user | stderr: adb.real: device offline
EOF
if out=$(engine_lost_adb_link "$tmp/boot-then-run.txt"); then
  bad "the lane's own boot-time 255s, before any engine session, were reported as the engine's" "$out"
else
  ok "255s before the engine's first adb version belong to no session and are not reported"
fi
if out=$(instrumentation_lost_adb_link "$tmp/boot-then-run.txt") && grep -q 'pid=8731 rc=255 .* shell am instrument ' <<<"$out" \
  && [ "$(wc -l <<<"$out")" -eq 1 ]; then
  ok "an am instrument that ended 255 is reported as a link lost mid-run, and only it"
else
  bad "an am instrument that ended 255 was not reported alone" "$out"
fi
for clean in "$tmp/survived.txt" "$fixtures/adb-journal.txt" "$tmp/missing.txt"; do
  if out=$(instrumentation_lost_adb_link "$clean"); then
    bad "a journal whose instrumentation did not end 255 was reported as a link lost mid-run ($clean)" "$out"
  else
    ok "no am instrument ended 255 in $(basename "$clean"): not reported"
  fi
done

# The guard, over a fake adb whose `shell lose` ends 255 as the real one did.
diag="$tmp/diag"
cat >"$tmp/adb.real" <<EOF2
#!/usr/bin/env bash
[ -n "\${ADB_TRACE:-}" ] && echo "trace-line for \$*" >&2
while [ "\$1" = "-s" ]; do shift 2; done
case "\$1 \${2:-}" in
  "shell lose") echo "stdout-of-lose"; exit 255 ;;
  "shell echo") echo ok; exit 0 ;;
  "get-state "*) echo device; exit 0 ;;
  "get-state") echo device; exit 0 ;;
  "devices -l") echo "emulator-5554 device"; exit 0 ;;
  "shell fine") echo "fine"; exit 0 ;;
  "shell slowfine") touch "$tmp/slowfine.started"; while [ ! -e "$tmp/slowfine.go" ]; do sleep 0.1; done; exit 0 ;;
  *) echo "unexpected: \$*" >&2; exit 99 ;;
esac
EOF2
chmod +x "$tmp/adb.real"
sed -e "s#@REAL_ADB@#$tmp/adb.real#" -e "s#@DIAG_DIR@#$diag#" \
  -e "s#@STALL_S@#20#" -e "s#@RETRY_S@#20#" "$guard_src" >"$tmp/adb"
chmod +x "$tmp/adb"

out=$("$tmp/adb" -s emulator-5554 shell lose 2>"$tmp/err"); rc=$?
if [ "$rc" = "255" ] && [ "$out" = "stdout-of-lose" ] && [ ! -s "$tmp/err" ]; then
  ok "the engine still sees the command's status, stdout and (empty) stderr"
else
  bad "the guard changed what the engine sees" "rc=$rc out=$out err=$(cat "$tmp/err")"
fi

for _ in $(seq 60); do
  [ -e "$diag/adb-link-loss-1.txt" ] && grep -q 'adb shell echo ok, traced' "$diag/adb-link-loss-1.txt" && break
  sleep 1
done
report="$diag/adb-link-loss-1.txt"
for want in 'adb ended with status 255: adb -s emulator-5554 shell lose' '--- adb get-state ---' '--- adb devices -l ---' \
  '--- adb shell echo ok ---' '--- adb server processes' '--- emulator processes' 'trace-line for' '[exit 0]' \
  'attempt 5: exit' '--- device: kernel log' '--- device: logcat, every buffer'; do
  if grep -qF -- "$want" "$report" 2>/dev/null; then ok "the capture holds: $want"; else bad "the capture lacks: $want" "$(cat "$report" 2>/dev/null)"; fi
done
if grep -q 'ADB_TRACE' "$diag/adb-journal.txt"; then bad "trace output reached the journal"; else ok "no trace output in the journal"; fi

"$tmp/adb" -s emulator-5554 shell fine >/dev/null 2>&1
if [ -e "$diag/adb-link-loss-2.txt" ]; then bad "a command that succeeded produced a capture"; else ok "a successful command produces no capture"; fi

for want in '--- host: load, CPU pressure, emulator threads by CPU ---' '--- device: CPU pressure, adbd threads, busiest threads ---'; do
  if grep -qF -- "$want" "$report"; then ok "the capture holds: $want"; else bad "the capture lacks: $want"; fi
done

# One drop ends every command riding the link at once: those are lines in one capture.
diag2="$tmp/diag2"
sed -e "s#@REAL_ADB@#$tmp/adb.real#" -e "s#@DIAG_DIR@#$diag2#" \
  -e "s#@STALL_S@#20#" -e "s#@RETRY_S@#20#" "$guard_src" >"$tmp/adb2"
chmod +x "$tmp/adb2"
"$tmp/adb2" -s emulator-5554 shell lose >/dev/null 2>&1 &
"$tmp/adb2" -s emulator-5554 shell lose second >/dev/null 2>&1 &
wait
for _ in $(seq 60); do
  grep -q 'adb shell echo ok, traced' "$diag2/adb-link-loss-1.txt" 2>/dev/null && break
  sleep 1
done
captures=$(find "$diag2" -name 'adb-link-loss-*.txt' | wc -l | tr -d ' ')
if [ "$captures" = "1" ] && grep -q 'also ended with status 255: adb -s emulator-5554 shell lose' "$diag2/adb-link-loss-1.txt"; then
  ok "two commands ended by the same drop make one capture that names both"
else
  bad "the same drop made $captures capture(s), or the second command is missing" "$(head -3 "$diag2"/adb-link-loss-*.txt 2>/dev/null)"
fi

# The drop's lock holds whatever coreutils the runner ships. Ubuntu 26.04's mkdir (uutils before
# 2026-08, uutils/coreutils#13970) exits 0 when another process created the directory first, so two
# commands both "took" a mkdir lock and wrote over each other's capture (run 47686142295). The shims
# below model that mkdir and hold the first opener inside its decision until a second one arrives
# (2 s at most), so a lock that lets both in fails every time, not one run in many.
shims="$tmp/shims"
mkdir -p "$shims" "$tmp/barrier"
real_mkdir=$(command -v mkdir)
real_date=$(command -v date)
cat >"$shims/mkdir" <<EOF2
#!/usr/bin/env bash
"$real_mkdir" "\$@" 2>/dev/null && exit 0
rc=\$?
[ -d "\${!#}" ] && exit 0
exit "\$rc"
EOF2
cat >"$shims/date" <<EOF2
#!/usr/bin/env bash
if [ "\${2:-}" = "+%FT%TZ" ]; then
  : >"$tmp/barrier/\$\$"
  for _ in \$(seq 20); do [ "\$(ls "$tmp/barrier" | wc -l)" -ge 2 ] && break; sleep 0.1; done
fi
exec "$real_date" "\$@"
EOF2
chmod +x "$shims/mkdir" "$shims/date"
diag5="$tmp/diag5"
sed -e "s#@REAL_ADB@#$tmp/adb.real#" -e "s#@DIAG_DIR@#$diag5#" \
  -e "s#@STALL_S@#20#" -e "s#@RETRY_S@#20#" "$guard_src" >"$tmp/adb5"
chmod +x "$tmp/adb5"
PATH="$shims:$PATH" "$tmp/adb5" -s emulator-5554 shell lose >/dev/null 2>&1 &
PATH="$shims:$PATH" "$tmp/adb5" -s emulator-5554 shell lose second >/dev/null 2>&1 &
wait
for _ in $(seq 60); do
  grep -q 'adb shell echo ok, traced' "$diag5/adb-link-loss-1.txt" 2>/dev/null && grep -q 'also ended' "$diag5/adb-link-loss-1.txt" && break
  sleep 1
done
captures=$(find "$diag5" -name 'adb-link-loss-*.txt' | wc -l | tr -d ' ')
if [ "$captures" = "1" ] && [ "$(grep -c '^adb ended with status 255' "$diag5/adb-link-loss-1.txt")" = "1" ] &&
  grep -q 'also ended with status 255: adb -s emulator-5554 shell lose' "$diag5/adb-link-loss-1.txt"; then
  ok "two commands racing for the drop's lock open one capture even where mkdir succeeds on an existing directory"
else
  bad "both racing commands took the drop's lock ($captures capture(s))" "$(head -3 "$diag5"/adb-link-loss-*.txt 2>/dev/null)"
fi

# A drop ends when the link is seen healthy again, not after some seconds: a command that succeeds
# between two failures closes the first drop, however quickly the second follows.
diag3="$tmp/diag3"
sed -e "s#@REAL_ADB@#$tmp/adb.real#" -e "s#@DIAG_DIR@#$diag3#" \
  -e "s#@STALL_S@#20#" -e "s#@RETRY_S@#20#" "$guard_src" >"$tmp/adb3"
chmod +x "$tmp/adb3"
"$tmp/adb3" -s emulator-5554 shell lose >/dev/null 2>&1
"$tmp/adb3" -s emulator-5554 shell lose again >/dev/null 2>&1
"$tmp/adb3" -s emulator-5554 shell fine >/dev/null 2>&1
"$tmp/adb3" -s emulator-5554 shell lose later >/dev/null 2>&1
for _ in $(seq 60); do
  [ -e "$diag3/adb-link-loss-2.txt" ] && break
  sleep 1
done
if [ -e "$diag3/adb-link-loss-2.txt" ] && grep -q 'shell lose later' "$diag3/adb-link-loss-2.txt" &&
  grep -q 'also ended with status 255: adb -s emulator-5554 shell lose again' "$diag3/adb-link-loss-1.txt" &&
  [ ! -e "$diag3/adb-link-loss-3.txt" ]; then
  ok "a failure after the link was seen healthy is a drop of its own; one before it joins the first"
else
  bad "drops were grouped by something other than the link coming back" "$(ls "$diag3")"
fi

# A command that began before the drop and succeeds after it says nothing about the link now.
diag4="$tmp/diag4"
sed -e "s#@REAL_ADB@#$tmp/adb.real#" -e "s#@DIAG_DIR@#$diag4#" \
  -e "s#@STALL_S@#20#" -e "s#@RETRY_S@#20#" "$guard_src" >"$tmp/adb4"
chmod +x "$tmp/adb4"
"$tmp/adb4" -s emulator-5554 shell slowfine >/dev/null 2>&1 &
slow=$!
for _ in $(seq 50); do [ -e "$tmp/slowfine.started" ] && break; sleep 0.1; done
"$tmp/adb4" -s emulator-5554 shell lose >/dev/null 2>&1
touch "$tmp/slowfine.go"
wait "$slow"
"$tmp/adb4" -s emulator-5554 shell lose again >/dev/null 2>&1
for _ in $(seq 60); do
  grep -q 'adb shell echo ok, traced' "$diag4/adb-link-loss-1.txt" 2>/dev/null && break
  sleep 1
done
if [ "$(find "$diag4" -name 'adb-link-loss-*.txt' | wc -l | tr -d ' ')" = "1" ]; then
  ok "a success of a command begun before the drop does not end the drop"
else
  bad "a command begun before the drop ended it" "$(ls "$diag4")"
fi

echo "---"
echo "$pass passed, $fail failed"
[ "$fail" -eq 0 ]
