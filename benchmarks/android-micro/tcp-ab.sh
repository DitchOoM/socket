#!/usr/bin/env bash
# TCP on Android: the owned loop against NIO2, on one device, rounds interleaved (odd rounds nio2 first, even loop
# first). Per round and transport: TcpBenchmarks (Microbenchmark: roundTrip64/1024, burst16), the many-connection
# echo (64, 128, 256), and the screen-off idle windows (16 connections, and 0 as the floor).
#
#   ANDROID_SERIAL=<device> benchmarks/android-micro/tcp-ab.sh <outdir> [rounds=4] [idle seconds=180]
#
# Pass bar (owner, 12-06): loop/nio2 >= 1.3 on throughput, <= 0.85 on round-trip p50, ranges not overlapping;
# idle wakeups per minute with loop no worse than NIO2's, and the device still suspends (awake_fraction well below 1).
# Needs exactly one adb server; refuses a Samsung device. Writes <outdir>/summary.txt (tcp-ab-summary.py).
set -euo pipefail
out=${1:?usage: tcp-ab.sh <outdir> [rounds] [idle seconds]}
rounds=${2:-4}
idle_s=${3:-180}
: "${ANDROID_SERIAL:?set ANDROID_SERIAL to the device to measure}"
export ANDROID_SERIAL
here=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$here/../.." && pwd)
pkg=com.ditchoom.socket.benchmark.android.test
runner=$pkg/androidx.benchmark.junit4.AndroidBenchmarkRunner
cls=com.ditchoom.socket.benchmark.android
mkdir -p "$out"

maker=$(adb shell getprop ro.product.manufacturer | tr -d '\r' | tr 'A-Z' 'a-z')
[ "$maker" = samsung ] && { echo "refusing a Samsung device" >&2; exit 2; }
echo "device: $(adb shell getprop ro.product.model | tr -d '\r') sdk $(adb shell getprop ro.build.version.sdk | tr -d '\r')" | tee "$out/device.txt"

(cd "$root" && ./gradlew --no-scan :benchmark-android:installReleaseAndroidTest -PappleTargets=false -PlinuxTargets=false) > "$out/build.log" 2>&1
# Microbenchmark refuses a JIT-only app (NOT-AOT-COMPILED); the connected Gradle task does this step itself.
adb shell cmd package compile -f -m speed "$pkg" > /dev/null
uid=$(adb shell pm list packages -U "$pkg" | tr -d '\r' | awk -F'uid:' '/^package:/{print $2; exit}')
[ -n "$uid" ] || { echo "could not find the uid of $pkg" >&2; exit 2; }

thermal() { adb shell dumpsys thermalservice | tr -d '\r' | grep -m1 -i "thermal status" || true; }
restore() {
  adb shell dumpsys deviceidle unforce > /dev/null || true
  adb shell dumpsys battery reset > /dev/null || true
  adb shell input keyevent KEYCODE_WAKEUP || true
}
trap restore EXIT

instrument() { # <log> <class[#method]> [extra -e args...]
  local log=$1 target=$2
  shift 2
  adb shell am instrument -w -r -e class "$target" "$@" "$runner" > "$log" 2>&1
}

micro() { # <round> <backend> <Class>
  local tag=r$1-$2
  echo "$(date +%T) $tag micro $(thermal)" | tee -a "$out/progress.txt"
  adb shell rm -rf "/sdcard/Android/media/$pkg" || true
  # No method-tracing pass: it adds nothing to the timing and is where this module's ART SIGSEGV lived.
  instrument "$out/micro-$tag.txt" "$cls.$3" -e androidx.benchmark.profiling.mode none
  adb pull "/sdcard/Android/media/$pkg" "$out/micro-$tag" > /dev/null 2>&1 || true
}

load() { # <round> <backend> <Class>
  local tag=r$1-$2
  echo "$(date +%T) $tag many $(thermal)" | tee -a "$out/progress.txt"
  instrument "$out/many-$tag.txt" "$cls.$3#many64,$cls.$3#many128,$cls.$3#many256"
}

idle() { # <round> <backend> <Class> <method>
  local tag=r$1-$2-$4 log=$out/idle-r$1-$2-$4.txt
  echo "$(date +%T) $tag $(thermal)" | tee -a "$out/progress.txt"
  adb shell input keyevent KEYCODE_WAKEUP
  instrument "$log" "$cls.$3#$4" &
  local ip=$!
  until grep -q "what=idle-ready" "$log" 2>/dev/null; do
    kill -0 $ip 2> /dev/null || { echo "$tag: the test ended before it was ready" | tee -a "$out/progress.txt"; return; }
    sleep 1
  done
  adb shell dumpsys battery unplug
  adb shell input keyevent KEYCODE_SLEEP
  adb shell dumpsys deviceidle force-idle > /dev/null
  sleep "$idle_s"
  # Who holds the CPU awake at the end of the window: the test's own uid must hold no wake lock.
  adb shell dumpsys power | tr -d '\r' | sed -n '/Wake Locks: size/,/^$/p' > "$out/idle-r$1-$2-$4-wakelocks.txt"
  held=0
  grep -q "uid=$uid " "$out/idle-r$1-$2-$4-wakelocks.txt" && held=1
  echo "TCPAB what=wakelock backend=$2 conns=${4#idle} held_by_test=$held" > "$out/idle-r$1-$2-$4-wakelock.txt"
  adb shell am broadcast -a com.ditchoom.socket.benchmark.android.IDLE_END -p "$pkg" > /dev/null
  wait $ip || true
  restore
}

for r in $(seq 1 "$rounds"); do
  if [ $((r % 2)) = 1 ]; then order="nio2 loop"; else order="loop nio2"; fi
  for b in $order; do
    if [ $b = nio2 ]; then c=Nio2; else c=Loop; fi
    micro "$r" "$b" "${c}TcpBenchmarks"
    load "$r" "$b" "${c}TcpLoadAndIdle"
    idle "$r" "$b" "${c}TcpLoadAndIdle" idle16
    idle "$r" "$b" "${c}TcpLoadAndIdle" idle0
  done
done
python3 "$here/tcp-ab-summary.py" "$out" | tee "$out/summary.txt"
