#!/usr/bin/env bash
# Install the test APK built by `./gradlew :quic-quiche:assembleDebugAndroidTest` and PROVE it
# is the one on the device by sha256 — a stale APK validates the old code and reports it fixed.
# BUILD IT WITH -PquicheQlog=true: the shipped quiche has no qlog (the probe would run, say "qlog unavailable" in every
# trace, and record nothing frame-level). The Android natives of a probe build carry qlog; a release build never sets it.
set -euo pipefail
. "$(dirname "$0")/common.sh"
APK="${1:-$(dirname "$0")/../build/outputs/apk/androidTest/debug/quic-quiche-debug-androidTest.apk}"
[ -f "$APK" ] || { echo "no APK at $APK"; exit 1; }
local_sha=$(shasum -a 256 "$APK" | cut -d' ' -f1)
adbs install -r -t "$APK"
path=$(adbs shell pm path "$PKG" | sed 's/^package://' | tr -d '\r')
device_sha=$(adbs shell sha256sum "$path" | cut -d' ' -f1 | tr -d '\r')
echo "local  $local_sha"
echo "device $device_sha"
[ "$local_sha" = "$device_sha" ] && echo "INSTALL PROVEN" || { echo "INSTALL MISMATCH"; exit 1; }
adbs shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS || true
adbs shell pm grant "$PKG" android.permission.ACCESS_LOCAL_NETWORK || true
# READ_PHONE_STATE is what makes the OS-NET line carry the radio's registration state and its
# bearer. Without it those two say NotReported and the rest of the record still lands.
adbs shell pm grant "$PKG" android.permission.READ_PHONE_STATE || true
