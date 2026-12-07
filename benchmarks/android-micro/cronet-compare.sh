#!/usr/bin/env bash
# This library against Cronet on one device, rounds interleaved (odd rounds ours first, even rounds Cronet first). Each
# (stack, protocol) runs in its own process (CronetCompare), so each stack's memory is its own.
#
#   ANDROID_SERIAL=<device> benchmarks/android-micro/cronet-compare.sh <outdir> <host> [rounds=2] [base port=9443]
#
# The server is a stock one both stacks reach, serving <root>/www/1k and /10m (cronet-compare-caddy.py writes the Caddy
# configs): base = TLS h1/h2/h3 with tickets, base+1 = the same with a 1 s idle timeout (resumed connects), base+2 =
# session tickets off (cold connects), base+3 = cleartext h1/h2c. <host> is how the device reaches it (127.0.0.1 for a
# server on the device itself); it is never written to a committed file.
#
# Cronet's HTTP/3 refuses a certificate that does not chain to a public root (ERR_QUIC_CERT_ROOT_NOT_KNOWN, see the
# note in CompareClients.kt), so the h3 row is this library's alone here. SKIP_BUILD=1 reuses the installed APK.
# Needs exactly one adb server; refuses a Samsung device. Writes <outdir>/cc-*.txt and <outdir>/progress.txt.
set -euo pipefail
out=${1:?usage: cronet-compare.sh <outdir> <host> [rounds] [base port]}
host=${2:?usage: cronet-compare.sh <outdir> <host> [rounds] [base port]}
rounds=${3:-2}
base=${4:-9443}
: "${ANDROID_SERIAL:?set ANDROID_SERIAL to the device to measure}"
export ANDROID_SERIAL
here=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$here/../.." && pwd)
pkg=com.ditchoom.socket.benchmark.android.test
runner=$pkg/androidx.benchmark.junit4.AndroidBenchmarkRunner
mkdir -p "$out"

maker=$(adb shell getprop ro.product.manufacturer | tr -d '\r' | tr 'A-Z' 'a-z')
[ "$maker" = samsung ] && { echo "refusing a Samsung device" >&2; exit 2; }
echo "device: $(adb shell getprop ro.product.model | tr -d '\r') sdk $(adb shell getprop ro.build.version.sdk | tr -d '\r')" | tee "$out/device.txt"

if [ "${SKIP_BUILD:-0}" != 1 ]; then
  (cd "$root" && ./gradlew --no-scan :benchmark-android:assembleReleaseAndroidTest -PappleTargets=false -PlinuxTargets=false) > "$out/build.log" 2>&1
  adb install -r -t "$root/benchmarks/android-micro/build/outputs/apk/androidTest/release/benchmark-android-release-androidTest.apk" > /dev/null
  adb shell cmd package compile -f -m speed "$pkg" > /dev/null
fi

thermal() { adb shell dumpsys thermalservice | tr -d '\r' | grep -m1 -i "thermal status" || true; }

one() { # <round> <stack> <proto> <tls> <port offset> <phases> <connect kinds> <tcp transport>
  local tag=r$1-$2-$3-$4-p$5-$8
  echo "$(date +%T) $tag $(thermal)" | tee -a "$out/progress.txt"
  # A run that outlives its windows by minutes has hung: its watchdog has logged every thread's stack, so stop it.
  timeout "${RUN_TIMEOUT:-300}" adb shell am instrument -w -r -e class com.ditchoom.socket.benchmark.android.CronetCompare \
    -e host "$host" -e port $((base + $5)) -e resumePort $((base + 1)) -e coldPort $((base + 2)) \
    -e stack "$2" -e proto "$3" -e tls "$4" -e phases "$6" -e connectKinds "$7" -e tcp "$8" -e androidx.benchmark.profiling.mode none \
    "$runner" < /dev/null > "$out/cc-$tag.txt" 2>&1 || {
    echo "TIMEOUT or failure" >> "$out/cc-$tag.txt"
    adb logcat -d -s CronetCompare > "$out/logcat-$tag.txt" 2>&1 || true
    adb shell am force-stop "$pkg" || true
  }
  grep -h "stream=CC\|Error in\|Exception" "$out/cc-$tag.txt" | sed 's/INSTRUMENTATION_STATUS: stream=//' | head -12 || true
}

# <stacks> <protocol> <tls> <port offset> <phases> <connect kinds> [tcp: default|loop, ours only]. TLS rows need the
# a5/tls-fixes records fix (a Go server's ticket in the handshake flight, and bulk unwrap); on bare alpha05 use the
# tickets-off server (offset 2) without bulk. ROWS="..." (newline separated) replaces these.
default_rows="ours,cronet h1 false 3 lat,bulk,c64 -
ours,cronet h1 true 0 lat,bulk,c64,connect cold,resumed
ours,cronet h2 true 0 lat,bulk,c64,connect cold,resumed
ours h1 true 0 lat,bulk,c64 - loop
ours h2 true 0 lat,bulk,c64 - loop
ours h3 true 0 lat,bulk,c64,connect cold,resumed
ours h2 false 3 lat,bulk,c64 -"
mapfile -t rows <<< "${ROWS:-$default_rows}"
for r in $(seq 1 "$rounds"); do
  for row in "${rows[@]}"; do
    read -r stacks proto tls offset phases kinds tcp <<< "$row"
    order=$stacks
    [ $((r % 2)) -eq 0 ] && order=$(echo "$stacks" | awk -F, "{for (i = NF; i > 0; i--) printf \"%s%s\", \$i, (i > 1 ? \",\" : \"\")}")
    for s in ${order//,/ }; do one "$r" "$s" "$proto" "$tls" "$offset" "$phases" "$kinds" "${tcp:-default}"; done
  done
done
echo "$(date +%T) done $(thermal)" | tee -a "$out/progress.txt"
