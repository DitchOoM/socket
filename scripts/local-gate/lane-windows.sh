#!/usr/bin/env bash
# Lane "windows": review.yaml's build-windows job (JNI backend on a Windows JVM), run on the Windows host.
#   quick    the plain leg, :jvmTest :tcp:jvmTest only (no quiche natives build, no :quic-quiche:jvmTest)
#   standard the plain leg, :jvmTest :tcp:jvmTest :quic-quiche:jvmTest
#   full     standard + the JFR-ring leg + the JDK 21 test-launcher leg (CI's three matrix legs)
#
# The Windows host is reached over ssh on its WSL side (GATE_WINDOWS_HOST, from the local config). Folders it writes, all
# under %USERPROFILE%\ditchoom-gate (Windows) and ~/ditchoom-gate (WSL): jdk\ (Zulu zips), co\ (the checkout, on the
# Windows filesystem), in\ (source archive and natives), gradle-home\, natives-wt\ (WSL: the MinGW cross-build tree).
# Nothing else on the host is changed.
set -uo pipefail
# shellcheck source=lib.sh
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
gate_load_config
host=${GATE_WINDOWS_HOST:?GATE_WINDOWS_HOST (ssh alias of the Windows host) is not set; see scripts/local-gate/local-gate.env.example}
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
SSH=(ssh -o BatchMode=yes -o RemoteCommand=none -o RequestTTY=no -o ServerAliveInterval=30 -o ServerAliveCountMax=6 "$host")
PS=/mnt/c/Windows/System32/WindowsPowerShell/v1.0/powershell.exe
mkdir -p "$GATE_LANE_DIR/results"
sha12=${GATE_COMMIT:0:12}

# Stops what we started on the Windows side: processes whose command line names our folder, and nothing else.
win_cleanup() {
  [ -n "${gatedir_w:-}" ] && "${SSH[@]}" "cd /mnt/c && $PS -NoProfile -ExecutionPolicy Bypass -File '$gatedir_w\\win-cleanup.ps1'" >/dev/null 2>&1
}
trap 'gate_run_cleanups' EXIT
trap 'gate_log "interrupted"; exit 143' TERM INT
gate_on_cleanup win_cleanup

gate_log "windows lane: $GATE_MODE, $sha12 on the Windows host"
gate_archive "$GATE_LANE_DIR/src.tgz" || { gate_verdict error "git archive failed"; exit 1; }

# 1. The source to the WSL side, and (standard, full) the MinGW cross-built DLL and rwlock red test.
"${SSH[@]}" 'mkdir -p ~/ditchoom-gate/in' || { gate_verdict error "cannot reach the Windows host"; exit 1; }
"${SSH[@]}" "cat > ~/ditchoom-gate/in/src-$sha12.tgz" < "$GATE_LANE_DIR/src.tgz" || { gate_verdict error "upload failed"; exit 1; }
natives_out="\$HOME/ditchoom-gate/in/natives-$sha12"
if [ "$GATE_MODE" = quick ] && [ -z "${GATE_WIN_QUICK_NATIVES:-}" ]; then
  # quick runs no :quic-quiche test, but the leg still needs a DLL file to stage; the root and :tcp suites do not load it.
  :
else
  gate_log "cross-building quiche_jni.dll (MinGW) on the Windows host's Linux side"
  "${SSH[@]}" "GATE_MAX_WORKERS=$(gate_gradle_workers) bash -s -- ~/ditchoom-gate/in/src-$sha12.tgz $natives_out" < "$here/remote/win-natives.sh" 2>&1 | sed 's/^/[natives] /'
  [ "${PIPESTATUS[0]}" = 0 ] || { gate_verdict error "the MinGW natives build failed"; exit 1; }
fi

# 2. Stage on the Windows filesystem.
winhome=$("${SSH[@]}" "cd /mnt/c && $PS -NoProfile -Command '\$env:USERPROFILE' | tr -d '\r'")
[ -n "$winhome" ] || { gate_verdict error "cannot resolve the Windows user profile"; exit 1; }
wslhome=$("${SSH[@]}" "wslpath -u '$winhome'")
gatedir_w="$winhome\\ditchoom-gate"
gatedir_l="$wslhome/ditchoom-gate"
"${SSH[@]}" "set -e; mkdir -p '$gatedir_l/in'; rm -rf '$gatedir_l/in/natives'; cp ~/ditchoom-gate/in/src-$sha12.tgz '$gatedir_l/in/src.tgz'; if [ -d $natives_out ]; then cp -r $natives_out '$gatedir_l/in/natives'; else mkdir -p '$gatedir_l/in/natives/win-rwlock-selftest'; fi" \
  || { gate_verdict error "staging failed"; exit 1; }
"${SSH[@]}" "cat > '$gatedir_l/win-run.ps1'" < "$here/remote/win-run.ps1"
"${SSH[@]}" "cat > '$gatedir_l/win-cleanup.ps1'" < "$here/remote/win-cleanup.ps1"

# 3. The legs. Results of each are collected into results/<leg>/ before the next leg re-uses the checkout.
legs=(plain)
[ "$GATE_MODE" = full ] && legs=(plain jfr jdk21)
tasks=full
[ "$GATE_MODE" = quick ] && tasks=quick
status=success
overall=passed
for leg in "${legs[@]}"; do
  gate_log "=== leg $leg ($tasks)"
  "${SSH[@]}" "cd /mnt/c && $PS -NoProfile -ExecutionPolicy Bypass -File '$gatedir_w\\win-run.ps1' -Sha $GATE_COMMIT -Leg $leg -Workers $(gate_gradle_workers) -Tasks $tasks${GATE_GRADLE_EXTRA:+ -ExtraArgs '$GATE_GRADLE_EXTRA'}${GATE_WIN_SKIP_RWLOCK:+ -SkipRwlockSelftest}" 2>&1 | tr -d '\r'
  rc=${PIPESTATUS[0]}
  gate_log "leg $leg exit $rc"
  [ "$rc" = 0 ] || { status=failure; overall=failed; }
  # One leg: its results sit at the top of results/ (module names as in CI). Three legs: one directory each, and one
  # summary each (junit-summary-<leg>.json) besides the aggregate junit-summary.json.
  dest="$GATE_LANE_DIR/results"; [ "${#legs[@]}" -gt 1 ] && dest="$GATE_LANE_DIR/results/$leg"
  mkdir -p "$dest"
  "${SSH[@]}" "cd '$gatedir_l/co/$sha12' && find . -path '*/build/test-results/*' -name '*.xml' -print0 | tar --null -cf - -T - 2>/dev/null" \
    | tar -xf - -C "$dest" 2>/dev/null
  if [ "${#legs[@]}" -gt 1 ]; then
    python3 -I "$GATE_SRC/.github/scripts/junit-summary.py" --root "$dest" --title "Windows JVM Tests ($leg)" --lane windows \
      --status "$([ "$rc" = 0 ] && echo success || echo failure)" --json-out "$GATE_LANE_DIR/junit-summary-$leg.json" > "$GATE_LANE_DIR/junit-summary-$leg.md" 2>/dev/null
  fi
  if [ "$leg" != "${legs[${#legs[@]}-1]}" ]; then
    "${SSH[@]}" "cd '$gatedir_l/co/$sha12' && find . -path '*/build/test-results' -type d -prune -exec rm -rf {} +" >/dev/null 2>&1
  fi
done

title="Windows JVM Tests"
[ "$GATE_MODE" = full ] && title="Windows JVM Tests (3 legs)"
gate_junit "$GATE_LANE_DIR/results" "$title" windows "$status" "-PquicheJvmBackend=jni"
# A Windows application-control policy that refuses to load quiche_jni.dll is a fault of the rig, not of the tests: every QUIC
# test fails the same way before it runs. Those test cases are reported as NOT RUN (never as passed), the fault is named, and
# any other failure stays a failure. The policy itself is the host owner's: this lane never changes or works around it.
rig_marker="An Application Control policy has blocked this file"
rig_fault=
if out=$(python3 -I "$here/not-run.py" blocked "$GATE_LANE_DIR/junit-summary.json" "$GATE_LANE_DIR/results" "$rig_marker" "QUIC tests (quiche_jni.dll blocked)" 2>>"$GATE_LANE_DIR/lane.log"); then
  read -r blocked_n other_n <<< "$out"
  if [ "${blocked_n:-0}" -gt 0 ]; then
    rig_fault="RIG FAULT: Windows blocked quiche_jni.dll (\"$rig_marker\"); $blocked_n QUIC test cases NOT RUN"
    gate_log "$rig_fault"
    # What the gradle runs failed with, beyond failing tests: a build or compile failure is not explained by the policy.
    others=$(grep -A1 'What went wrong:' "$GATE_LANE_DIR/lane.log" | grep -c 'Execution failed for task' || true)
    failing=$(grep -c 'There were failing tests' "$GATE_LANE_DIR/lane.log" || true)
    jsum=$(python3 -I -c "import json;t=json.load(open('$GATE_LANE_DIR/junit-summary.json'))['totals'];print(t['failed'])" 2>/dev/null || echo 1)
    # The failing-test tasks are all ones that hold test failures we have now classified; if none is left, the verdict is the rig's.
    if [ "$jsum" = 0 ] && [ "$others" -le "$failing" ]; then
      overall=rig-fault
    else
      overall=failed
    fi
  fi
fi
if [ -n "$rig_fault" ]; then
  detail="$rig_fault; $(python3 -I -c "import json;t=json.load(open('$GATE_LANE_DIR/junit-summary.json'))['totals'];print('%d passed, %d failed, %d skipped, %d not run'%(t['passed'],t['failed'],t['skipped'],t.get('not_run',0)))" 2>/dev/null || echo 'no summary')"
  gate_verdict "$overall" "$detail"
  exit 0
fi
jv=$(python3 -I -c "import json;print(json.load(open('$GATE_LANE_DIR/junit-summary.json'))['verdict'])" 2>/dev/null || echo none)
[ "$jv" = passed ] || overall=failed
gate_verdict "$overall" "$jv; $(python3 -I -c "import json;t=json.load(open('$GATE_LANE_DIR/junit-summary.json'))['totals'];print('%d passed, %d failed, %d skipped, %.0fs'%(t['passed'],t['failed'],t['skipped'],t['seconds']))" 2>/dev/null || echo 'no summary')"
