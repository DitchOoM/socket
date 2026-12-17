#!/usr/bin/env bash
# What a hung process on the emulator was doing, taken before the run that waits for it is ended.
#
#   android-hang-dump.sh <out-dir> <label> <package> [<package>...]
#
# For every live process of each package: SIGQUIT, which makes ART write every Java thread's stack into the log (the caller's
# `adb logcat -d` after this holds it, so call this first), and debuggerd's native backtrace of every thread, in
# <out-dir>/native-threads-<label>-<pid>.txt. Needs root on the device, which the `default` images give (`adb root`). Each adb call
# is bounded, and nothing here fails: a device that cannot answer costs the dump and not the capture after it.
set -uo pipefail

out=${1:?out dir}
label=${2:?label}
shift 2
[ "$#" -gt 0 ] || { echo "usage: $0 <out-dir> <label> <package>..." >&2; exit 2; }
mkdir -p "$out"

timeout 30 adb root > /dev/null 2>&1 || true
for pkg in "$@"; do
  for pid in $(timeout 15 adb shell pidof "$pkg" 2> /dev/null | tr -d '\r'); do
    echo "hang dump: $pkg pid $pid"
    timeout 15 adb shell kill -3 "$pid" > /dev/null 2>&1 || true
    timeout 60 adb shell debuggerd -b "$pid" > "$out/native-threads-$label-$pid.txt" 2>&1 || true
  done
done
# ART writes the stacks from its own signal-catcher thread.
sleep "${HANG_DUMP_SETTLE:-5}"
exit 0
