#!/usr/bin/env bash
#
# Gathers the flight recordings failed instrumented core tests wrote into the Android Gradle plugin's pulled additional
# test output (sourced by android-emulator-tests.sh; nothing runs on source).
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
  echo "core flight recordings: $(find "$out" -name '*.trace' 2>/dev/null | wc -l | tr -d ' ') file(s) -> $out"
}
