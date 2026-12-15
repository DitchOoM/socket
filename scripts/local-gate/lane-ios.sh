#!/usr/bin/env bash
# Lane "ios": build-apple.yaml's kn-tests iOS simulator shards, on this Mac, in a simulator of our own that is BOOTED
# and named to Gradle by UDID (IOS_SIMULATOR_BOOTED_UDID), exactly as the CI shard does. Without it Kotlin/Native spawns the
# test "standalone", name resolution fails inside the process and every public-endpoint test skips and reads green
# (memory: ios-sim-local-dns-needs-booted-udid). KGP hands the test binary only SIMCTL_CHILD_* variables (simctl-drops-the-environment);
# the root build forwards the ones it needs.
#   quick     :tcp and :udp iosSimulatorArm64Test
#   standard  both CI shards: ":quic-quiche:iosSimulatorArm64Test" and "iosSimulatorArm64Test -x :quic-quiche:iosSimulatorArm64Test"
#   full      standard + the tvOS and watchOS simulator shards; a shard whose simulator runtime is not installed is NOT RUN
#             (named in the verdict and junit-summary.md; the verdict is then "incomplete", never "passed")
# The simulator is created, booted and, at the end, shut down and deleted by this lane; no other device is touched.
set -uo pipefail
# shellcheck source=lib.sh
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
gate_load_config
mkdir -p "$GATE_LANE_DIR/results"
started=$SECONDS

# The newest runtime of the major CI's macos-26 image carries (26), else the newest installed.
rt=$(xcrun simctl list runtimes -j | python3 -I -c '
import json, sys
rts = [r for r in json.load(sys.stdin)["runtimes"] if r.get("isAvailable") and "iOS" in r["identifier"]]
rts.sort(key=lambda r: [int(x) for x in r["version"].split(".")])
pick = [r for r in rts if r["version"].startswith("26.")] or rts
print(pick[-1]["identifier"] if pick else "")')
[ -n "$rt" ] || { gate_verdict error "no iOS simulator runtime installed"; exit 1; }
devtype=$(xcrun simctl list devicetypes -j | python3 -I -c '
import json, sys
t = [d for d in json.load(sys.stdin)["devicetypes"] if d["name"] == "iPhone 17"]
print(t[0]["identifier"] if t else "com.apple.CoreSimulator.SimDeviceType.iPhone-17")')
name="ditchoom-gate-${GATE_COMMIT:0:8}-$$"
udid=$(xcrun simctl create "$name" "$devtype" "$rt") || { gate_verdict error "simctl create failed"; exit 1; }
sim_cleanup() { xcrun simctl shutdown "$udid" >/dev/null 2>&1; xcrun simctl delete "$udid" >/dev/null 2>&1; }
gate_on_cleanup sim_cleanup
trap 'gate_run_cleanups' EXIT
trap 'gate_log interrupted; exit 143' TERM INT
gate_log "simulator $name $udid ($rt)"
xcrun simctl boot "$udid" || { gate_verdict error "simctl boot failed"; exit 1; }
xcrun simctl bootstatus "$udid" -b > "$GATE_LANE_DIR/bootstatus.log" 2>&1 || { gate_verdict error "simulator did not boot"; exit 1; }
gate_log "booted: $(xcrun simctl list devices | grep "$udid")"

wt=$(gate_checkout ios)
cd "$wt" || exit 1
gate_clean_results "$wt"
export IOS_SIMULATOR_BOOTED_UDID=$udid
export ORG_GRADLE_PROJECT_version=0.0.0-gate QUIC_TEST_TIME_SCALE=3 HARNESS_DISABLED=true
unset GITHUB_ACTIONS
[ -n "${GATE_JAVA_HOME:-}" ] && export JAVA_HOME=$GATE_JAVA_HOME
common=(--no-daemon -Pkotlin.compiler.execution.strategy=in-process --console=plain -Psocket.skipNativeMetadata=true --no-configuration-cache)
retry=.github/scripts/gradle-retry.sh
export GRADLE_RETRY_COMMAND=./gradlew

rc=0
not_run=()
# Whether a simulator runtime of this platform ("tvOS", "watchOS") is installed and usable. A shard without one cannot start:
# Xcode reports it as a build failure, which it is not, so the lane names the shard as NOT RUN instead of running it.
have_runtime() {
  xcrun simctl list runtimes -j 2>/dev/null | python3 -I -c '
import json, sys
want = sys.argv[1]
rts = json.load(sys.stdin).get("runtimes", [])
sys.exit(0 if any(r.get("isAvailable") and want in r.get("identifier", "") for r in rts) else 1)' "$1"
}
run_shard() { # <name> <link tasks> <test tasks> [test args]
  local n=$1 link=$2 tasks=$3
  shift 3
  gate_log "=== shard: $n"
  if [ -n "$link" ]; then
    # shellcheck disable=SC2086
    bash $retry $link "${common[@]}" "--max-workers=$(gate_gradle_workers)" || { rc=1; gate_log "link failed: $n"; return; }
  fi
  # shellcheck disable=SC2086
  bash $retry $tasks "${common[@]}" "$@" || { rc=1; gate_log "tests failed: $n"; }
}
case "$GATE_MODE" in
  quick)
    run_shard "quick (tcp, udp)" "" ":tcp:iosSimulatorArm64Test :udp:iosSimulatorArm64Test" --max-workers=1 --continue ;;
  *)
    run_shard "iOS simulator (quiche)" ":quic-quiche:linkDebugTestIosSimulatorArm64" ":quic-quiche:iosSimulatorArm64Test" --max-workers=1 --continue
    run_shard "iOS simulator" "linkDebugTestIosSimulatorArm64 -x :quic-quiche:linkDebugTestIosSimulatorArm64" "iosSimulatorArm64Test -x :quic-quiche:iosSimulatorArm64Test" --max-workers=1 --continue
    if [ "$GATE_MODE" = full ]; then
      if have_runtime tvOS; then
        run_shard "tvOS simulator" "" "tvosSimulatorArm64Test" --continue
      else
        gate_log "NOT RUN: tvOS simulator (no tvOS simulator runtime is installed)"
        not_run+=("tvOS simulator")
      fi
      if have_runtime watchOS; then
        run_shard "watchOS simulator" "" "watchosSimulatorArm64Test" --continue
      else
        gate_log "NOT RUN: watchOS simulator (no watchOS simulator runtime is installed)"
        not_run+=("watchOS simulator")
      fi
    fi ;;
esac

gate_collect_results "$wt" "$GATE_LANE_DIR/results"
status=success; [ "$rc" = 0 ] || status=failure
gate_junit "$GATE_LANE_DIR/results" "K/N iOS simulator" ios "$status"
[ "${#not_run[@]}" = 0 ] || python3 -I "$(dirname "${BASH_SOURCE[0]}")/not-run.py" named "$GATE_LANE_DIR/junit-summary.json" "simulator runtime not installed" "${not_run[@]}"
skips=$(python3 -I -c "import json;print(json.load(open('$GATE_LANE_DIR/junit-summary.json'))['totals']['skipped'])" 2>/dev/null || echo ?)
jv=$(python3 -I -c "import json;print(json.load(open('$GATE_LANE_DIR/junit-summary.json'))['verdict'])" 2>/dev/null || echo none)
# CI's iOS shards skip nothing (run 48847395058: 0 of 3265): a skip here means the simulator lacks the network again.
verdict=passed
[ "$jv" = passed ] || verdict=failed
if [ "$skips" != 0 ] && [ "$GATE_MODE" != quick ]; then verdict=failed; jv="$jv, $skips skipped (CI: 0)"; fi
# A shard that did not run is not a pass: the lane is incomplete (not passed), and names what it did not run.
if [ "${#not_run[@]}" != 0 ]; then
  names=$(printf '%s, ' "${not_run[@]}"); names=${names%, }
  [ "$verdict" = passed ] && verdict=incomplete
  jv="$jv; NOT RUN: $names (simulator runtime not installed)"
fi
gate_verdict "$verdict" "$jv; booted simulator $name; $((SECONDS - started))s"
