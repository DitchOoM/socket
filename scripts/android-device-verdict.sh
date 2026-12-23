# shellcheck shell=bash
# Sourced by scripts/android-emulator-tests.sh. A module whose run Gradle calls incomplete because the adb link broke, while the
# device ran every test to its end: scripts/android-device-verdict.py decides from the device's own log, and these two
# functions say what follows for the lane. No test runs a second time for it.

# Succeeds, printing the tests of module $1 whose end Gradle did not hear, when the device's log $2 and the adb journal $3 show
# that it ran them all and none failed. $4: where the device's lines go. The log is streamed and its reader may just be starting
# again after the break, so a refusal is asked again for $5 seconds (default 30); no answer in that time stays a refusal.
device_vouches() {
  local module="$1" logcat="$2" journal="$3" evidence="$4" left="${5:-30}" here
  here="$(dirname "${BASH_SOURCE[0]}")"
  # Only a run that adb itself broke is asked about at all, so an ordinary failure waits for nothing.
  grep -qE ' rc=255 .* FAILED adb .* shell am instrument ' "$journal" 2>/dev/null || return 1
  while :; do
    if python3 -I "$here/android-device-verdict.py" --results "$module/build/outputs/androidTest-results/connected/debug" \
      --logcat "$logcat" --journal "$journal" --evidence "$evidence"; then
      return 0
    fi
    [ "$left" -gt 0 ] || return 1
    sleep 5
    left=$((left - 5))
  done
}

# Succeeds when the connected-test tasks of the modules on stdin, one per line, are exactly the tasks that Gradle's output $1 says
# failed: nothing else made the build red.
only_these_modules_failed() {
  local failed vouched
  failed=$(grep -oE '^> Task [^ ]+ FAILED' "$1" 2>/dev/null | awk '{ print $3 }' | sort -u)
  vouched=$(sed -E '/^$/d; s#/#:#g; s#^\.$##; s#^(.+)$#:\1#; s#$#:connectedDebugAndroidTest#' | sort -u)
  [ -n "$failed" ] && [ "$failed" = "$vouched" ]
}
