#!/usr/bin/env bash
#
# Tests for scripts/android-process-death.sh: a test process that died is named from the saved logcat.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
# shellcheck source=scripts/android-process-death.sh
source "$here/../../../scripts/android-process-death.sh"
fixtures="$here/fixtures/api24-abort"
pass=0
fail=0
ok() { echo "ok: $1"; pass=$((pass + 1)); }
bad() { echo "FAIL: $1"; shift; for l in "$@"; do printf '    %s\n' "$l"; done; fail=$((fail + 1)); }

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

out=$(named_process_deaths "$fixtures/logcat.txt")
for want in 'com.ditchoom.quic.test' 'SIGABRT' 'quic-loop-0' 'pid 3757' \
  'mark_sweep.cc:413] Tried to mark 0xebadde09 not contained by any spaces' \
  'theServersRoutingTableIsAProjectionOfQuichesSourceIds(com.ditchoom.quic.quiche.AndroidSourceIdReadbackTests)'; do
  if grep -qF -- "$want" <<<"$out"; then ok "the report names: $want"; else bad "the report lacks: $want" "$out"; fi
done
if grep -qF 'captureWifiAndAirplaneFlap' <<<"$out"; then
  bad "the last test of ANOTHER process was named" "$out"
else
  ok "the last test is the dead process's own"
fi
if [ "$(wc -l <<<"$out" | tr -d ' ')" = "1" ]; then ok "one death is one line"; else bad "one death was not one line" "$out"; fi

# A death with no native crash recorded (killed from outside): named, with no signal claimed.
grep -v 'Fatal signal\|DEBUG' "$fixtures/logcat.txt" >"$tmp/killed.txt"
out=$(named_process_deaths "$tmp/killed.txt")
if grep -qF 'com.ditchoom.quic.test' <<<"$out" && grep -qF 'no native crash' <<<"$out" && ! grep -qF SIG <<<"$out"; then
  ok "a death without a native crash says so and claims no signal"
else
  bad "a death without a native crash was misreported" "$out"
fi

# Nothing died: nothing is reported (and a missing file is nothing too).
grep -v 'Fatal signal\|DEBUG\|has died' "$fixtures/logcat.txt" >"$tmp/clean.txt"
if named_process_deaths "$tmp/clean.txt" | grep -q .; then bad "a clean logcat reported a death"; else ok "a clean logcat reports nothing"; fi
if named_process_deaths "$tmp/missing.txt" | grep -q .; then bad "a missing logcat reported a death"; else ok "a missing logcat reports nothing"; fi

# Every line is its kind, a tab, then the description; the test APK's process is ours.
out=$(named_process_deaths "$fixtures/logcat.txt")
if [ "$(cut -f1 <<<"$out")" = "ours" ]; then ok "a death of com.ditchoom.* is kind ours"; else bad "our process was not kind ours" "$out"; fi

# A platform binary's crash is named from libc's own `pid N (cmd)`, its thread cut at its `)`: kind other.
cmdfix="$here/fixtures/api28-cmd-exit/logcat.txt"
out=$(named_process_deaths "$cmdfix")
want=$'other\tcmd crashed with SIGSEGV on thread Binder:3284_1 (pid 3284); last test started: none'
if [ "$out" = "$want" ]; then ok "a platform binary's crash is named from libc's line"; else bad "the cmd crash was misreported" "$out"; fi

# Bluetooth's orderly exit when airplane mode turns it off is a death of another process: an error, not ours.
out=$(named_process_deaths "$here/fixtures/api35-bluetooth-airplane/logcat.txt")
want=$'other\tcom.android.bluetooth died with no native crash recorded (pid 1009); last test started: none'
if [ "$out" = "$want" ]; then ok "the Bluetooth stack's exit is kind other"; else bad "the Bluetooth exit was misreported" "$out"; fi

# report_process_deaths: only a process of ours fails the run; each death is still annotated.
gh_escape() { printf '%s' "$1"; }
out=$(report_process_deaths "$fixtures/logcat.txt" 24)
status=$?
if [ "$status" = "1" ] && grep -qF '::error title=Our process died (API 24)::com.ditchoom.quic.test crashed with SIGABRT' <<<"$out"; then
  ok "a crash of our test process fails the run"
else
  bad "a crash of our test process did not fail the run (status $status)" "$out"
fi
out=$(report_process_deaths "$tmp/killed.txt" 24)
status=$?
if [ "$status" = "1" ] && grep -qF 'Our process died' <<<"$out"; then
  ok "our process dying with no native crash fails the run"
else
  bad "our process killed from outside did not fail the run (status $status)" "$out"
fi
cat "$cmdfix" "$here/fixtures/api35-bluetooth-airplane/logcat.txt" >"$tmp/platform.txt"
out=$(report_process_deaths "$tmp/platform.txt" 28)
status=$?
if [ "$status" = "0" ] && grep -qF '::error title=Process died (API 28)::cmd crashed with SIGSEGV' <<<"$out" &&
  grep -qF '::error title=Process died (API 28)::com.android.bluetooth died' <<<"$out"; then
  ok "platform deaths are annotated and leave the run's verdict to its tests"
else
  bad "platform deaths were misreported (status $status)" "$out"
fi
cat "$tmp/platform.txt" "$fixtures/logcat.txt" >"$tmp/mixed.txt"
if report_process_deaths "$tmp/mixed.txt" 28 >/dev/null; then
  bad "our crash among platform deaths did not fail the run"
else
  ok "our crash among platform deaths still fails the run"
fi

# A process of ours that ends itself on purpose (:file's StrictCaseService kills its own process after each answer) is named by its
# exact name and is no failure; the same name crashing with a signal, and any other process of ours, still fails the run.
strict="$here/fixtures/api29-strictcase-kill/logcat.txt"
out=$(named_process_deaths "$strict")
if [ "$(cut -f1 <<<"$out" | sort -u)" = "expected" ] && [ "$(wc -l <<<"$out" | tr -d ' ')" = "4" ]; then
  ok "the strict-case process's own end is kind expected"
else
  bad "the strict-case deaths were not all kind expected" "$out"
fi
out=$(report_process_deaths "$strict" 29)
status=$?
if [ "$status" = "0" ] && ! grep -qF '::error' <<<"$out" && grep -qF '::notice title=Process ended on purpose (API 29)::com.ditchoom.file.test:strictcase' <<<"$out"; then
  ok "the strict-case process ending itself neither annotates an error nor fails the run"
else
  bad "the strict-case process ending itself was reported as a failure (status $status)" "$out"
fi
sed 's/com\.ditchoom\.file\.test:strictcase (pid 3689)/com.ditchoom.file.test:other (pid 3689)/' "$strict" >"$tmp/other.txt"
if report_process_deaths "$tmp/other.txt" 29 >/dev/null; then bad "another process of ours dying like it did not fail the run"; else ok "another process of ours dying the same way still fails the run"; fi
{ cat "$strict"; echo '12-24 01:30:20.000  3689  3700 F libc    : Fatal signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0x0 in tid 3700 (main), pid 3689 (com.ditchoom.file.test:strictcase)'; } >"$tmp/crash.txt"
if report_process_deaths "$tmp/crash.txt" 29 >/dev/null; then bad "the strict-case process crashing with a signal did not fail the run"; else ok "the strict-case process crashing with a signal still fails the run"; fi

echo "---"
echo "$pass passed, $fail failed"
[ "$fail" -eq 0 ]
