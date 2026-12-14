#!/usr/bin/env bash
# Dry run on a simulator: the same sources the phone runs, built for the simulator, against the walk server.
#   SIM=<simulator udid> ./sim.sh build|run [minutes]|pull <dir>|stop
# SIM is required (create your own simulator; never reuse another run's). Not for a walk: a simulator has
# the Mac's network, so there is no handoff to record, only the probe's own files and lines.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
. "$ROOT/quic-quiche/device-probe/walk-server.sh"
: "${SIM:?SIM=<simulator udid> required}"
BUNDLE="com.ditchoom.quicprobe"
SDD="${SDD:-/tmp/qp-sim-dd}"
cmd="${1:-run}"
case "$cmd" in
  build)
    export JAVA_HOME="${JAVA_HOME:-$(find ~/.gradle/jdks/eclipse_adoptium-21-aarch64-os_x.2 -name Home -type d | head -1)}"
    # -PquicheQlog=true: as device/build-install.sh, the probe's own library carries qlog.
    (cd "$ROOT" && ./gradlew :ios-probe:linkDebugFrameworkIosSimulatorArm64 -PquicheQlog=true --no-configuration-cache -q ${GRADLE_FLAGS:-})
    # The generated project lives beside Sources (its framework path is relative to it); build-install.sh regenerates the device one.
    sed 's#iosArm64#iosSimulatorArm64#g' "$ROOT/ios-probe/iosApp/project.yml" > "$ROOT/ios-probe/iosApp/project-sim.yml"
    (cd "$ROOT/ios-probe/iosApp" && xcodegen generate --spec project-sim.yml >/dev/null && rm -f project-sim.yml)
    xcodebuild -project "$ROOT/ios-probe/iosApp/QuicProbe.xcodeproj" -scheme QuicProbe -configuration Debug -sdk iphonesimulator \
      -destination "id=$SIM" -derivedDataPath "$SDD" CODE_SIGNING_ALLOWED=NO \
      FRAMEWORK_SEARCH_PATHS="$ROOT/ios-probe/build/bin/iosSimulatorArm64/debugFramework" build 2>&1 | grep -E "error:|BUILD SUCCEEDED|BUILD FAILED" | head -5
    xcrun simctl boot "$SIM" 2>/dev/null || true
    xcrun simctl bootstatus "$SIM" -b >/dev/null
    xcrun simctl install "$SIM" "$SDD/Build/Products/Debug-iphonesimulator/QuicProbe.app"
    ;;
  run)
    walk_server_require SERVER_HOST SERVER_PORT
    for s in location-always motion notifications; do xcrun simctl privacy "$SIM" grant "$s" "$BUNDLE" 2>/dev/null || true; done
    xcrun simctl launch --terminate-running-process "$SIM" "$BUNDLE" -host "$SERVER_HOST" -port "$SERVER_PORT" -minutes "${2:-10}" -autostart 1
    ;;
  pull)
    rm -rf "${2:?dir}"; mkdir -p "$2"
    data="$(xcrun simctl get_app_container "$SIM" "$BUNDLE" data)"; cp -R "$data/Documents/." "$2/"; [ -d "$data/Library/keys" ] && cp -R "$data/Library/keys" "$2/keys" || true
    ;;
  stop) xcrun simctl terminate "$SIM" "$BUNDLE" ;;
  *) echo "usage: SIM=<udid> $0 build|run [minutes]|pull <dir>|stop" >&2; exit 2 ;;
esac
