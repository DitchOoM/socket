#!/usr/bin/env bash
# Lane "android": android_integration.yaml's android-emulator job (the instrumented tests of every module plus :quic-quiche's)
# on an arm64 emulator of our own, on this Mac.
#   quick     API 29, `connectedAndroidTest` of every module without the quic-echo harness (its tests skip), no audit
#   standard  API 29, the CI step's own body (scripts/android-emulator-tests.sh: connectedAndroidTest + :quic-quiche:connectedAndroidTest)
#             with the quic-echo harness up, then CI's audit-android-quic-harness.py
#   full      standard on API 29, 35 and 36 (one fresh emulator each, one after the other)
# CI runs x86_64 images under KVM; this Mac runs arm64-v8a images (the natives are built for arm64-v8a: quicheAndroidAbis).
#
# The AVD is created here, every run, from the system image, and deleted at the end: no snapshot is saved or loaded
# (-no-snapshot; memory android-avd-snapshot-cache-poisoning), and a run never inherits another's state. The emulator listens on
# a console port of its own and every adb call is pinned to its serial (ANDROID_SERIAL), so other emulators and devices on this
# Mac are never addressed. Only the emulator process this lane started is stopped, by its pid.
# The QUIC echo harness CI brings up in docker (quic-echo on 14433/udp) runs here as the same jar on the host's loopback: the
# emulator reaches it as 10.0.2.2:14433, the address the docker contract names.
set -uo pipefail
# shellcheck source=lib.sh
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
gate_load_config
mkdir -p "$GATE_LANE_DIR/results"
started=$SECONDS

export ANDROID_HOME=${GATE_ANDROID_SDK:-${ANDROID_HOME:-$HOME/Library/Android/sdk}}
export ANDROID_SDK_ROOT=$ANDROID_HOME
export PATH="$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$ANDROID_HOME/cmdline-tools/latest/bin:$PATH"
[ -x "$ANDROID_HOME/emulator/emulator" ] || { gate_verdict error "no Android emulator under $ANDROID_HOME"; exit 1; }

apis=(29)
[ "$GATE_MODE" = full ] && apis=(29 35 36)
[ -n "${GATE_ANDROID_APIS:-}" ] && read -r -a apis <<< "${GATE_ANDROID_APIS//,/ }"

wt=$(gate_checkout android)
cd "$wt" || exit 1
gate_clean_results "$wt"
export ORG_GRADLE_PROJECT_version=0.0.0-gate ORG_GRADLE_PROJECT_linuxTargets=false ORG_GRADLE_PROJECT_quicheAndroidAbis=arm64-v8a
export QUIC_TEST_TIME_SCALE=3
unset GITHUB_ACTIONS
[ -n "${GATE_JAVA_HOME:-}" ] && export JAVA_HOME=$GATE_JAVA_HOME
trap 'gate_run_cleanups' EXIT
trap 'gate_log interrupted; exit 143' TERM INT

pick_image() { # <api> -> the installed system image package (installs one when none is)
  local api=$1 tag
  for tag in default google_apis; do
    if [ -d "$ANDROID_HOME/system-images/android-$api/$tag/arm64-v8a" ]; then echo "system-images;android-$api;$tag;arm64-v8a"; return 0; fi
  done
  for tag in default google_apis; do
    if yes | sdkmanager --install "system-images;android-$api;$tag;arm64-v8a" >> "$GATE_LANE_DIR/sdkmanager.log" 2>&1 \
      && [ -d "$ANDROID_HOME/system-images/android-$api/$tag/arm64-v8a" ]; then
      echo "system-images;android-$api;$tag;arm64-v8a"; return 0
    fi
  done
  return 1
}

# The harness: the quic-echo jar on 127.0.0.1:14433/udp, as the docker service publishes it.
start_harness() {
  # The harness certs. gen-certs.sh at older commits fails under OpenSSL 4 (Homebrew's, on this Mac): the untrusted CA has no
  # subject key identifier, which the leaf's authority key identifier needs. This checkout's script carries the fix; an older
  # commit's is replaced by it for this run only (the CI lanes use their own openssl).
  if ! bash test-harness/tls/gen-certs.sh >> "$GATE_LANE_DIR/harness.log" 2>&1; then
    gate_log "gen-certs.sh of the commit failed; retrying with the gate's copy (OpenSSL $(openssl version | cut -d' ' -f2))"
    cp "$GATE_SRC/test-harness/tls/gen-certs.sh" test-harness/tls/gen-certs.sh
    bash test-harness/tls/gen-certs.sh --force >> "$GATE_LANE_DIR/harness.log" 2>&1 || return 1
  fi
  bash .github/scripts/gradle-retry.sh :quic-quiche:quicEchoJar --no-daemon -Pkotlin.compiler.execution.strategy=in-process \
    --no-configuration-cache --console=plain >> "$GATE_LANE_DIR/harness-build.log" 2>&1 || return 1
  if lsof -nP -iUDP:14433 >/dev/null 2>&1; then gate_log "UDP 14433 is already in use on this Mac; the harness cannot start"; return 1; fi
  java --enable-native-access=ALL-UNNAMED --add-opens java.base/java.nio=ALL-UNNAMED -jar test-harness/quic-echo/quic-echo.jar \
    test-harness/quic-echo/testcerts/cert.crt test-harness/quic-echo/testcerts/cert.key 14433 >> "$GATE_LANE_DIR/harness.log" 2>&1 &
  HARNESS_PID=$!
  gate_on_cleanup "gate_kill_tree $HARNESS_PID"
  local i
  for _ in $(seq 1 60); do
    grep -q 'READY' "$GATE_LANE_DIR/harness.log" 2>/dev/null && return 0
    kill -0 "$HARNESS_PID" 2>/dev/null || return 1
    sleep 1
  done
  return 1
}

overall=passed
for api in "${apis[@]}"; do
  ldir=$GATE_LANE_DIR/api$api
  mkdir -p "$ldir"
  gate_log "=== API $api"
  image=$(pick_image "$api") || { gate_log "no arm64 system image for API $api and none could be installed"; overall=failed; continue; }
  avd="ditchoom-gate-api$api-$$"
  port=$(python3 -I -c '
import socket
for p in range(5584, 5680, 2):
    ok = True
    for q in (p, p + 1):
        s = socket.socket()
        try: s.bind(("127.0.0.1", q))
        except OSError: ok = False
        finally: s.close()
    if ok: print(p); break')
  serial=emulator-$port
  echo no | avdmanager create avd -n "$avd" -k "$image" -d pixel_6 --force > "$ldir/avdmanager.log" 2>&1 || { gate_log "avdmanager failed (see $ldir/avdmanager.log)"; overall=failed; continue; }
  avd_cleanup() { avdmanager delete avd -n "$avd" >/dev/null 2>&1; }
  gate_on_cleanup avd_cleanup
  # CI: disk-size 4096M.
  { echo "disk.dataPartition.size=4096M"; } >> "$HOME/.android/avd/$avd.avd/config.ini"
  emulator -avd "$avd" -port "$port" -no-snapshot -no-snapshot-save -wipe-data -no-window -gpu swiftshader_indirect \
    -writable-system -noaudio -no-boot-anim -camera-back none > "$ldir/emulator.log" 2>&1 &
  emu_pid=$!
  emu_cleanup() { adb -s "$serial" emu kill >/dev/null 2>&1; sleep 3; gate_kill_tree "$emu_pid"; }
  gate_on_cleanup emu_cleanup
  export ANDROID_SERIAL=$serial
  gate_log "emulator $avd ($image) pid $emu_pid serial $serial"
  booted=0
  for _ in $(seq 1 180); do
    kill -0 "$emu_pid" 2>/dev/null || break
    if [ "$(adb -s "$serial" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ]; then booted=1; break; fi
    sleep 2
  done
  if [ "$booted" != 1 ]; then gate_log "the emulator did not boot (see $ldir/emulator.log)"; overall=failed; emu_cleanup; continue; fi
  adb -s "$serial" shell settings put global window_animation_scale 0 >/dev/null 2>&1
  adb -s "$serial" shell settings put global transition_animation_scale 0 >/dev/null 2>&1
  adb -s "$serial" shell settings put global animator_duration_scale 0 >/dev/null 2>&1
  # CI's API 29 image (x86_64 "default") sets no dalvik.vm.heapgrowthlimit, so an app's heap may grow to dalvik.vm.heapsize (512m,
  # run 49568397947); the arm64 google_apis image used here sets 48m, and a process without largeHeap (:outcome, :http3 tests)
  # then has a tenth of CI's. Match CI by clearing that property on this emulator (ours, wiped at the end) and restarting the
  # framework so the zygote reads it. API 35/36 carry the same 192m limit as CI's and are left alone.
  if [ -n "$(adb -s "$serial" shell getprop dalvik.vm.heapgrowthlimit 2>/dev/null | tr -d '\r')" ] && [ "$api" = 29 ]; then
    adb -s "$serial" root >/dev/null 2>&1; sleep 2
    adb -s "$serial" shell 'setprop dalvik.vm.heapgrowthlimit ""; stop; start' >/dev/null 2>&1
    sleep 8
    for _ in $(seq 1 90); do
      [ "$(adb -s "$serial" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ] && break
      sleep 2
    done
    gate_log "API $api: dalvik.vm.heapgrowthlimit cleared to match CI's image (heap limit now dalvik.vm.heapsize)"
  fi
  gate_log "booted in $((SECONDS - started))s (lane time)"

  rc=0
  if [ "$GATE_MODE" = quick ]; then
    bash .github/scripts/gradle-retry.sh connectedAndroidTest --no-daemon -Pkotlin.compiler.execution.strategy=in-process \
      --console=plain --no-configuration-cache -Pandroid.testInstrumentationRunnerArguments.deviceKind=emulator \
      "--max-workers=$(gate_gradle_workers)" || rc=$?
  else
    if [ -z "${HARNESS_PID:-}" ]; then start_harness || { gate_log "the quic-echo harness did not start (see $GATE_LANE_DIR/harness.log)"; overall=failed; emu_cleanup; continue; }; fi
    # What CI's `kotlin-build` and `natives` jobs do before the lanes start: the natives and the Kotlin compile and dex are
    # ready, so the test budget below counts the tests alone.
    bash .github/scripts/gradle-retry.sh :quic-quiche:buildAndroidJniArm64v8a compileDebugKotlinAndroid compileDebugAndroidTestKotlinAndroid \
      dexBuilderDebugAndroidTest :quic-quiche:compileTestKotlinJvm :quic-quiche:jvmTestProcessRes \
      --no-daemon -Pkotlin.compiler.execution.strategy=in-process --console=plain --no-configuration-cache "--max-workers=$(gate_gradle_workers)" \
      >> "$ldir/prebuild.log" 2>&1 || { gate_log "the prebuild failed (see $ldir/prebuild.log)"; overall=failed; emu_cleanup; continue; }
    export ORG_GRADLE_PROJECT_quicheAndroidNativesPrebuilt=true
    export ANDROID_LANE_INPUTS=caller
    export ANDROID_TESTS_STEP_DEADLINE=$(( $(date +%s) + ${GATE_ANDROID_TEST_MIN:-40} * 60 ))
    export ANDROID_TEST_BUDGET_S=$(( ${GATE_ANDROID_TEST_MIN:-40} * 60 ))
    bash scripts/android-emulator-tests.sh "$api" || rc=$?
  fi
  gate_log "API $api: tests exit $rc"
  if [ "$GATE_MODE" != quick ]; then
    # CI's "Audit QUIC harness coverage on Android" step: the harness-backed suites must have run, not skipped.
    python3 -I .github/scripts/audit-android-quic-harness.py --report-root quic-quiche/build/outputs/androidTest-results \
      --source-dir quic-quiche/src/androidInstrumentedTest --api-level "$api" 2>&1 | tee -a "$ldir/audit.log" || rc=1
  fi
  [ "$rc" = 0 ] || overall=failed
  mkdir -p "$GATE_LANE_DIR/results/api$api"
  gate_collect_results "$wt" "$GATE_LANE_DIR/results/api$api"
  [ -d "$wt/emulator-diagnostics" ] && cp -R "$wt/emulator-diagnostics" "$ldir/" 2>/dev/null
  gate_clean_results "$wt"
  emu_cleanup
  # The emulator and its AVD are finished with; the next API level starts fresh.
  avd_cleanup
  GATE_CLEANUPS=("${GATE_CLEANUPS[@]/emu_cleanup/true}")
  unset ANDROID_SERIAL
done

status=success; [ "$overall" = passed ] || status=failure
gate_junit "$GATE_LANE_DIR/results" "Android Emulator (API ${apis[*]})" android "$status"
jv=$(python3 -I -c "import json;print(json.load(open('$GATE_LANE_DIR/junit-summary.json'))['verdict'])" 2>/dev/null || echo none)
[ "$jv" = passed ] || overall=failed
gate_verdict "$overall" "$jv; API ${apis[*]}; arm64-v8a; $((SECONDS - started))s"
