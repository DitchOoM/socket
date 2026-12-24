#!/usr/bin/env bash
# What a small read and append cost an app through :file on a phone, three ways compiled:
#
#   ANDROID_HOME=... benchmarks/android-app/file-compare.sh <serial> <out folder> [rounds] [ops]
#
#   verify         no AOT code: a cold app after an update, worst case
#   speed-profile  what a user gets: only what the baseline profiles name is compiled
#   speed          everything compiled: the upper bound
#
# Build :benchmark-android-app:assembleRelease first (R8, not debuggable), and before it the library of the ways that call the kernel themselves:
#
#   $ANDROID_HOME/ndk/<version>/toolchains/llvm/prebuilt/<host>/bin/aarch64-linux-android28-clang -O2 -shared -fPIC -Wl,-z,max-page-size=16384 \
#     -o benchmarks/android-app/src/main/jniLibs/arm64-v8a/libfilenow.so benchmarks/android-app/src/main/cpp/filenow.c
#
# The app is in the foreground with the screen on. The compiled state is
# asked of the package manager and written beside the rows, as are the temperature and the CPU's frequencies while it runs.
# KIND, ONLY, CASES and MODES choose what is measured (FileActivity). Nothing stays on the phone.
set -euo pipefail
serial="$1"; out="$2"; rounds="${3:-9}"; ops="${4:-300}"
adb="${ANDROID_HOME:?}/platform-tools/adb"
here="$(cd "$(dirname "$0")" && pwd)"
apk="${APK:-$here/build/outputs/apk/release/benchmark-android-app-release.apk}"
package=com.ditchoom.benchmark.app
modes="${MODES:-verify speed-profile speed}"
shell() { "$adb" -s "$serial" shell "$@" </dev/null; }
mkdir -p "$out"
screen="$(shell dumpsys power | grep -o 'mWakefulness=[A-Za-z]*' | head -1)"
trap 'shell am force-stop $package; "$adb" -s "$serial" uninstall $package >/dev/null; [ "$screen" = mWakefulness=Awake ] || shell input keyevent KEYCODE_SLEEP' EXIT
"$adb" -s "$serial" install -r "$apk" >/dev/null

run() { # <mode> <caller> <pause> <ops>
  local name="$1-$2-$3" row="$out/$1-$2-$3"
  shell am force-stop $package
  shell input keyevent KEYCODE_WAKEUP
  sleep 2
  "$adb" -s "$serial" logcat -c
  echo "before $(shell dumpsys battery | grep -m1 temperature)" >"$row.state"
  shell am start -n $package/.FileActivity --es caller "$2" --ei rounds "$rounds" --ei ops "$4" --ei pause "$3" ${ONLY:+--es only "$ONLY"} --es kind "${KIND:-ways}" >/dev/null
  local waited=0
  while ! "$adb" -s "$serial" logcat -d -s FILEBENCH:I | grep -q ' END '; do
    shell 'cat /sys/devices/system/cpu/cpufreq/policy*/scaling_cur_freq | tr "\n" " "; echo' >>"$row.state"
    [ $((waited += 1)) -lt 600 ] || { echo "$name did not end" >&2; return 1; }
    sleep 1
  done
  echo "after $(shell dumpsys battery | grep -m1 temperature) $(shell dumpsys activity activities | grep -m1 -E 'topResumedActivity|ResumedActivity')" >>"$row.state"
  "$adb" -s "$serial" logcat -d -v raw -s FILEBENCH:I >"$row.txt"
  tail -1 "$row.txt"
}

for mode in $modes; do
  shell cmd package compile --reset $package >/dev/null
  # What the store does at an install: hands the package manager the profile in the APK.
  shell am broadcast -a androidx.profileinstaller.action.INSTALL_PROFILE $package/androidx.profileinstaller.ProfileInstallReceiver |
    grep -o 'result=[0-9]*' >"$out/$mode.dexopt"
  shell cmd package compile -m "$mode" -f $package >>"$out/$mode.dexopt"
  shell dumpsys package dexopt | grep -A 3 "\[$package\]" | tee -a "$out/$mode.dexopt"
  for case in ${CASES:-default:0 default:5 main:0 main:5}; do
    pause="${case#*:}"
    run "$mode" "${case%:*}" "$pause" "$([ "$pause" = 0 ] && echo "$ops" || echo "$((ops / 3))")"
  done
done
