#!/usr/bin/env bash
#
# Gathers the flight recordings failed instrumented core tests wrote into the Android Gradle plugin's pulled additional
# test output, lists the coroutines suspended in their heap dumps and compresses the dumps (sourced by
# android-emulator-tests.sh; nothing runs on source).
#
#   core_flight_gather <root> <out-dir>   every module's pulled core-flight/ under <out-dir>, manifests concatenated
#
# A failed recorded test on a device writes its files under core-flight/ in the instrumentation's additionalTestOutputDir
# (TestFlights.android.kt), which the plugin pulls to
# <module>/build/outputs/connected_android_test_additional_output/<variant>/connected/<device>/ before it uninstalls the
# test app. A manifest line names its files as core-flight/<TestClass>/<file>, so with <out-dir> at the repository's
# core-flight/ they stay where the line says. Never fails the job.

core_flight_gather() { # <root> <out-dir>
  local root="$1" out="$2" pulled
  mkdir -p "$out" && out="$(cd "$out" && pwd)" || return 0
  while IFS= read -r -d '' pulled; do
    (cd "$pulled" && find . -type f ! -name manifest.jsonl -print0 | while IFS= read -r -d '' file; do
      mkdir -p "$out/$(dirname "$file")"
      cp "$file" "$out/$file"
    done) || true
    if [ -f "$pulled/manifest.jsonl" ]; then cat "$pulled/manifest.jsonl" >>"$out/manifest.jsonl"; fi
  done < <(find "$root" -maxdepth 8 -path '*/build/outputs/connected_android_test_additional_output/*/core-flight' -type d -print0 2>/dev/null)
  # A run's files can reach here twice (the plugin's pull and core_flight_repull_device): one manifest line each.
  if [ -f "$out/manifest.jsonl" ]; then
    awk '!seen[$0]++' "$out/manifest.jsonl" >"$out/manifest.jsonl.tmp" && mv "$out/manifest.jsonl.tmp" "$out/manifest.jsonl"
  fi
  echo "core flight recordings: $(find "$out" -name '*.trace' 2>/dev/null | wc -l | tr -d ' ') trace file(s) among $(find "$out" -type f ! -name manifest.jsonl 2>/dev/null | wc -l | tr -d ' ') file(s) -> $out"
  if [ -n "$(find "$out" -type f ! -name manifest.jsonl -print -quit 2>/dev/null)" ] && [ ! -s "$out/manifest.jsonl" ]; then
    echo "::warning title=Core flight recordings have no manifest::Recordings were gathered under core-flight/ but no manifest line names them: the plugin's pull was cut short before it reached manifest.jsonl, or no test wrote one. The files are uploaded all the same."
  fi
}

#   core_flight_repull_device <dest>   the device's own core-flight/ directories, under <dest>/<package>/core-flight
#
# The plugin pulls the additional test output file by file, manifest.jsonl last (it sorts after every test class), and a
# run the lane stops mid-pull leaves the recordings without it. The device still holds the directory until the plugin
# uninstalls the test app, so the lane reads it again before it gathers: <dest> is under a
# connected_android_test_additional_output variant directory, where core_flight_gather looks. Never fails the job.
#
# The directory is found by name under both places the instrumentation's additional output lands: /sdcard/Android/media/<pkg>/
# (API 30 and up) and /sdcard/Android/data/<pkg>/ (API 29 and below, where media is not the runner's output directory), so
# an API 29 run's recordings are pulled as an API 35 run's are.
core_flight_device_dirs() {
  timeout 20 adb shell 'find /sdcard/Android/media /sdcard/Android/data -maxdepth 5 -type d -name core-flight 2>/dev/null' 2>/dev/null || true
}

core_flight_repull_device() { # <dest>
  local dest="$1" dir pkg
  while IFS= read -r dir; do
    dir="${dir%$'\r'}"
    [ -n "$dir" ] || continue
    pkg="${dir#/sdcard/Android/}"
    pkg="${pkg#*/}"
    pkg="${pkg%%/*}"
    mkdir -p "$dest/$pkg" || continue
    timeout 300 adb pull "$dir" "$dest/$pkg/" >/dev/null 2>&1 || true
  done < <(core_flight_device_dirs)
  return 0
}

#   core_flight_follow_device <dest> [interval-s]   every interval, core_flight_repull_device when the device's files changed
#
# The plugin uninstalls the test app, and with it the device's copy of the directory, when its connected task ends, which is
# before the lane's single repull after the run: a failed test of an earlier module, or one the plugin's pull missed, was
# gone by then (the API 29 red left only logcat and the XML). Run in the background beside the tests (the caller kills it
# and runs one last repull); it pulls only when a listing of the device's flight files differs from the last pull's. Never
# fails the job.
core_flight_follow_device() { # <dest> [interval-s]
  local dest="$1" interval="${2:-20}" seen="" now
  while true; do
    now=$(timeout 20 adb shell 'find /sdcard/Android/media /sdcard/Android/data -maxdepth 7 -path "*core-flight*" -type f -exec ls -l {} + 2>/dev/null' 2>/dev/null | cksum || true)
    if [ -n "$now" ] && [ "$now" != "$seen" ]; then
      seen="$now"
      core_flight_repull_device "$dest" || true
    fi
    sleep "$interval"
  done
}

# The analyzer the lane runs over the gathered heap dumps; a test swaps in its own.
CORE_FLIGHT_ANALYZER="${CORE_FLIGHT_ANALYZER:-./gradlew -q :hprof-suspended:analyzeHeapDumps}"

#   core_flight_analyze_heaps <root> <out-dir> <api>   <method>.suspended.txt beside each gathered .hprof
#
# Runs tools/hprof-suspended over <out-dir>, with every test APK under <root> as the source of the continuations' debug
# metadata. Only when a heap dump was gathered. Its own failure is its own annotation: it never changes the test outcome.
core_flight_analyze_heaps() { # <root> <out-dir> <api>
  local root="$1" out="$2" api="$3" apks
  [ -n "$(find "$out" -name '*.hprof' -type f 2>/dev/null | head -1)" ] || return 0
  out="$(cd "$out" && pwd)"
  apks=$(find "$root" -maxdepth 8 -path '*/build/outputs/apk/androidTest/*' -name '*.apk' -type f 2>/dev/null | sort | while IFS= read -r apk; do
    printf '%s,' "$(cd "$(dirname "$apk")" && pwd)/$(basename "$apk")"
  done)
  # shellcheck disable=SC2086 # the analyzer is a command line
  if ! (cd "$root" && $CORE_FLIGHT_ANALYZER "-PheapDir=$out" "-PheapClasses=${apks%,}") >"$out/heap-analyzer.log" 2>&1; then
    echo "::error title=Heap dump analyzer failed (API ${api})::The suspended coroutines of the failed tests' heap dumps were not listed; the test failures stand on their own. Analyzer output: core-flight/heap-analyzer.log (artifact core-flight-android-api${api})"
  fi
  return 0
}

#   core_flight_compress_heaps <out-dir>   gzip each gathered .hprof, its manifest lines renamed to match
core_flight_compress_heaps() { # <out-dir>
  local out="$1" hprof raw
  while IFS= read -r -d '' hprof; do
    raw=$(wc -c <"$hprof" | tr -d ' ')
    gzip -f "$hprof" || continue
    echo "heap dump: ${hprof#"$out"/} ${raw} bytes, $(wc -c <"$hprof.gz" | tr -d ' ') gzipped"
  done < <(find "$out" -name '*.hprof' -type f -print0 2>/dev/null)
  if [ -f "$out/manifest.jsonl" ]; then
    sed 's/\.hprof"/.hprof.gz"/g' "$out/manifest.jsonl" >"$out/manifest.jsonl.tmp" && mv "$out/manifest.jsonl.tmp" "$out/manifest.jsonl"
  fi
  return 0
}

#   core_flight_pull_stalled <pkg> <pid> <device-dir> <running-test> <dest>
#
# Before the lane kills a hung run, what the device gives without the app's help, under <dest>/device/core-flight/ where
# core_flight_gather finds it: the instrumentation's additional test output (<device-dir>, holding the files the
# in-process stall watch wrote), the test process's heap (`am dumpheap`, analyzed and gzipped as a failed test's is),
# and the ART thread dump `kill -3` left in /data/anr. A manifest line names the lane's files for <running-test>
# (`method(Class)`, as TestRunner logs it), with "stalled":"lane". Never fails the job.
core_flight_pull_stalled() { # <pkg> <pid> <device-dir> <running-test> <dest>
  local pkg="$1" pid="$2" device="$3" running="$4" dest="$5"
  local out heap size last="" method class files=""
  mkdir -p "$dest" || return 0
  if [ -n "$device" ]; then timeout 60 adb pull "$device" "$dest/device" >/dev/null 2>&1 || true; fi
  out="$dest/device/core-flight"
  mkdir -p "$out/lane-stall" || return 0
  # `am dumpheap` returns before the dump is written: wait until its size holds still.
  heap="/data/local/tmp/$pkg.stalled.hprof"
  timeout 15 adb shell "rm -f $heap; am dumpheap $pid $heap" >/dev/null 2>&1 || true
  for _ in $(seq 1 30); do
    size=$(timeout 5 adb shell "stat -c %s $heap 2>/dev/null" 2>/dev/null | tr -d '\r' || true)
    if [ -n "$size" ] && [ "$size" != "0" ] && [ "$size" = "$last" ]; then break; fi
    last=$size
    sleep "${CORE_FLIGHT_HEAP_POLL_S:-2}"
  done
  if timeout 180 adb pull "$heap" "$out/lane-stall/$pkg.hprof" >/dev/null 2>&1 && [ -s "$out/lane-stall/$pkg.hprof" ]; then
    files="\"core-flight/lane-stall/$pkg.hprof\""
  else
    rm -f "$out/lane-stall/$pkg.hprof"
  fi
  # shellcheck disable=SC2016 # expanded on the device
  if timeout 20 adb shell 'cat "$(ls -t /data/anr/* | head -1)"' >"$out/lane-stall/$pkg.art-stacks.txt" 2>/dev/null &&
    [ -s "$out/lane-stall/$pkg.art-stacks.txt" ]; then
    files="${files:+$files,}\"core-flight/lane-stall/$pkg.art-stacks.txt\""
  else
    rm -f "$out/lane-stall/$pkg.art-stacks.txt"
  fi
  method="${running%%(*}"
  class="${running#*(}"
  class="${class%)}"
  echo "{\"test\":\"${class##*.}.${method}\",\"lane\":\"lane-stall\",\"stalled\":\"lane\",\"files\":[${files}]}" >>"$out/manifest.jsonl"
  echo "stalled run's device evidence: $(find "$dest" -type f | wc -l | tr -d ' ') file(s) -> $dest"
  return 0
}
