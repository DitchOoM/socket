#!/usr/bin/env bash
#
# The baseline profile as a build product: one script that CI (.github/workflows/baseline-profile.yaml) and a person at a desk both run.
#
#   scripts/baseline-profile.sh generate <out-dir>    run the benchmark app's workload on a Gradle-managed emulator, record the profile, split it
#                                                     by module, and leave the bundle (<out-dir>/<artifactId>/baseline-prof.txt, manifest.tsv)
#   scripts/baseline-profile.sh classify <log-file>   print what a failed generation's log says: `emulator` (the emulator did not start or the
#                                                     system image could not be had: infrastructure), `content` (the workload or the profile
#                                                     is wrong) or `other`
#
# Exit status of generate: 0 the bundle is in <out-dir>; 3 the emulator is unavailable (provisioning or boot failed on every attempt,
# <out-dir>/NONE.txt says why: no profile was made, and nothing is wrong with the code); 1 anything else (a failed step of the workload, an
# empty or wrong profile, a compile error: never retried, never excused).
#
# Retries are for infrastructure only: Maven Central refusing a fetch (gradle-retry.sh), the SDK download (android-sdk-emulator.sh install),
# and an emulator that did not come up (this script: up to BASELINE_PROFILE_EMULATOR_ATTEMPTS, default 3, after cleaning the managed
# device). A log that shows the workload or the profile failing is never run again: it is the answer.
#
# Environment: ANDROID_HOME (the SDK), JAVA_HOME. BASELINE_PROFILE_GRADLE_ARGS adds Gradle arguments (the natives' -P flags in CI).
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/.." && pwd)"

# The emulator or its system image could not be had. Gradle's and the emulator's own words, anchored on the emulator or the device so a
# test's own message never matches.
EMULATOR_PATTERN='(Unable to (start|launch|boot) (the )?emulator|(emulator|device).*(failed to (start|boot|launch)|did not (start|boot)|never (started|booted))|Timed out waiting for (the )?(emulator|device)|Failed to (start|launch|boot|create) (the )?(emulator|virtual device|AVD)|emulator: ERROR|device (is )?offline|no (devices/emulators|emulators|devices) found|Failed to (download|install) (the )?system image|Unable to (download|install) (the )?system[- ]image|Gradle Managed Device.*(failed|timed out)|ManagedVirtualDevice.*(failed|timed out)|INSTALL_FAILED_[A-Z_]+|java\.net\.(SocketTimeout|UnknownHost)Exception.*(dl\.google\.com|maven\.google\.com))'
# The workload or the profile is wrong, or the build is: whatever else the log shows, this is the answer and not a thing to run again.
CONTENT_PATTERN='(the workload (failed|did not finish)|failed: |FAILURES!|tests completed, [0-9]+ failed|Execution failed for task|error: |e: file://|Compilation error|no rule for |Unresolved reference|There were failing tests)'

classify() { # <log>
  local log="$1"
  # A content failure outranks an infrastructure word in the same log: an emulator that ran the workload and reported its failure is content.
  if grep -qE 'the workload (failed|did not finish)|no rule for |e: file://|Unresolved reference|There were failing tests|tests completed, [0-9]+ failed' "$log"; then
    echo content
  elif grep -qiE "$EMULATOR_PATTERN" "$log"; then
    echo emulator
  elif grep -qE "$CONTENT_PATTERN" "$log"; then
    echo content
  else
    echo other
  fi
}

abi_of_host() {
  case "$(uname -m)" in
    x86_64 | amd64) echo x86_64 ;;
    arm64 | aarch64) echo arm64-v8a ;;
    *) echo "::error::no Android emulator ABI for $(uname -m)" >&2; return 1 ;;
  esac
}

generate() { # <out-dir>
  local out="${1:?usage: baseline-profile.sh generate <out-dir>}"
  local attempts="${BASELINE_PROFILE_EMULATOR_ATTEMPTS:-3}" attempt log status abi
  : "${ANDROID_HOME:?ANDROID_HOME is not set}"
  abi="$(abi_of_host)" || return 1
  rm -rf "$out"
  mkdir -p "$out"
  out="$(cd "$out" && pwd)"
  log="$(mktemp "${RUNNER_TEMP:-/tmp}/baseline-profile.log.XXXXXX")"
  trap 'rm -f "$log"' RETURN
  cd "$root" || return 1

  # 1. The emulator and its system image, with the retries every emulator job here has. On an x86_64 host (CI) this is the image the managed
  # device uses; elsewhere (an Apple silicon desk) the SDK already holds the arm64 one and AGP takes it.
  if [ "$abi" = x86_64 ] && [ "${BASELINE_PROFILE_PROVISION:-yes}" = yes ]; then
    if ! bash "$here/android-sdk-emulator.sh" install 34; then
      unavailable "$out" "the Android emulator and its system image could not be installed (scripts/android-sdk-emulator.sh install 34 failed on every attempt)"
      return 3
    fi
  fi

  # 2. The generation. Everything that is not the emulator's coming up is the first attempt's answer.
  # shellcheck disable=SC2086 # BASELINE_PROFILE_GRADLE_ARGS is a list of arguments
  for attempt in $(seq 1 "$attempts"); do
    echo "baseline profile: generation, attempt $attempt of $attempts"
    status=0
    bash "$here/../.github/scripts/gradle-retry.sh" \
      :benchmark-android-app:generateReleaseBaselineProfile :benchmark-android-app:distributeBaselineProfile \
      -PappleTargets=false -PlinuxTargets=false -PquicheAndroidAbis="$abi" \
      -Pandroid.testoptions.manageddevices.emulator.gpu=swiftshader_indirect \
      --no-configuration-cache ${BASELINE_PROFILE_GRADLE_ARGS:-} 2>&1 | tee "$log"
    status=${PIPESTATUS[0]}
    [ "$status" -eq 0 ] && break
    case "$(classify "$log")" in
      emulator)
        echo "::warning title=baseline profile: the emulator did not come up (attempt $attempt of $attempts)::$(grep -m3 -iE "$EMULATOR_PATTERN" "$log" | tr '\n' ' ')"
        if [ "$attempt" -eq "$attempts" ]; then
          unavailable "$out" "the emulator did not come up on $attempts attempts: $(grep -m1 -iE "$EMULATOR_PATTERN" "$log")"
          return 3
        fi
        # A managed device a failed boot left half-made is made again.
        "$root/gradlew" :benchmark-baselineprofile:cleanManagedDevices --no-configuration-cache --no-daemon >/dev/null 2>&1 || true
        sleep $((attempt * 20))
        ;;
      *)
        echo "::error title=baseline profile: generation failed::$(grep -m3 -E "$CONTENT_PATTERN" "$log" | tr '\n' ' ')"
        return 1
        ;;
    esac
  done
  [ "$status" -eq 0 ] || return 1

  # 3. The bundle is what distributeBaselineProfile wrote: every module of the list has a non-empty profile (the task fails otherwise); here it
  # is checked once more and copied.
  local bundle="$root/benchmarks/android-app/build/baseline-profile/bundle" modules="$root/benchmarks/android-app/baseline-profile-modules.txt"
  [ -s "$bundle/manifest.tsv" ] || { echo "::error::no manifest in $bundle: distributeBaselineProfile wrote nothing"; return 1; }
  local artifact missing=0
  while read -r _ artifact; do
    [ -s "$bundle/$artifact/baseline-prof.txt" ] || { echo "::error::no profile for $artifact in $bundle"; missing=1; }
    [ "$(grep -vc '^#' "$bundle/$artifact/baseline-prof.txt" 2>/dev/null || echo 0)" -gt 0 ] || { echo "::error::the profile of $artifact has no rule"; missing=1; }
  done < <(grep -vE '^\s*(#|$)' "$modules")
  [ "$missing" -eq 0 ] || return 1
  cp -R "$bundle/." "$out/"
  echo "generated" > "$out/STATUS"
  echo "baseline profile: bundle in $out"
  cat "$out/manifest.tsv"
}

# No profile was made, and the code is not at fault: the bundle holds a note instead of profiles. A release (the caller's `require`) turns it into a failure.
unavailable() { # <out-dir> <why>
  mkdir -p "$1"
  printf '%s\n' "$2" > "$1/NONE.txt"
  echo "none" > "$1/STATUS"
  echo "::warning title=baseline profile: none was made::$2"
}

case "${1:-}" in
  generate) shift; generate "$@" ;;
  classify) classify "${2:?usage: baseline-profile.sh classify <log-file>}" ;;
  *) sed -n '3,12p' "$0" | sed 's/^# \{0,1\}//'; exit 2 ;;
esac
