#!/usr/bin/env bash
#
# scripts/baseline-profile.sh classify: what a failed generation's log says decides whether an emulator that did not come up is made again
# (and, after the last attempt, ends in `no profile`) or the failure is the workload's and is final. A log of the workload's own failure
# that also mentions the emulator is the workload's: content outranks the emulator, so a wrong profile is never excused as infrastructure.
set -uo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
script="$(cd "$here/../../.." && pwd)/scripts/baseline-profile.sh"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

expect() { # <expected> <log text>
  printf '%s\n' "$2" > "$work/log"
  got="$(bash "$script" classify "$work/log")"
  [ "$got" = "$1" ] || { echo "FAIL: expected $1, got $got for: $2"; exit 1; }
}
expect emulator "Unable to start emulator: timed out"
expect emulator "Timed out waiting for the emulator to boot"
expect emulator "emulator: ERROR: x86 emulation currently requires hardware acceleration"
expect emulator "Failed to download the system image"
expect content  "the workload failed: h2 GET /first: ConnectException"
expect content  "java.lang.IllegalStateException: the workload failed: h3 step; emulator: ERROR: audio"
expect content  "e: file:///x/HttpWorkload.kt:1:1 Unresolved reference 'foo'"
expect content  "no rule for :http2 in the profile"
expect other    "Some unrelated message"
echo "PASS baseline-profile-classify"
