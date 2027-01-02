#!/usr/bin/env bash
# CI's test-coverage check (.github/scripts/test-coverage.py: every test task the build declares is run by a workflow or listed with a reason),
# on this machine and with the command lines CI has: they are read from the workflows, so there is no second copy to forget.
#
#   scripts/test-coverage-here.sh [--listing FILE]
#
# FILE is what scripts/gate-graph.init.gradle wrote during a Gradle run (gate-snapshot.sh has one); without it the build is asked now.
# On Linux it is the Linux job's check. A Mac declares every test task but the linux* ones: it runs the Apple job's check on what it declares,
# and the Linux job's on that with the linux* tasks of the listing in .github/scripts/tests/fixtures.
# Then the checks that a split test task's parts run exactly what the one task ran, each once (CI runs them in the script-test shards of review.yaml):
# the Windows JVM legs' four parts, the iOS simulator shards, the QUIC JVM legs' tests and gates. They read the workflows and settings, no Gradle.
set -euo pipefail
cd "$(dirname "$0")/.."

die() { echo "test-coverage-here: $*" >&2; exit 2; }
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
listing=
case "${1:-}" in
  --listing) listing="${2:?--listing needs a file}" ;;
  "") ;;
  *) die "unknown option $1" ;;
esac
if [ -z "$listing" ]; then
  listing="$work/listing"
  ./gradlew help -q --init-script scripts/gate-graph.init.gradle -Dgate.graph.out="$listing" --no-configuration-cache --no-scan --no-watch-fs >"$work/gradle.log" 2>&1 ||
    { tail -30 "$work/gradle.log" >&2; die "the build did not list its tasks"; }
fi
[ -s "$listing" ] || die "no listing at $listing"

command_of() { # <workflow> <task its check answers for>: CI's command line, one line
  local lines
  lines="$(grep -E "^ *python3 -I \.github/scripts/test-coverage\.py --tasks ([A-Za-z0-9]+,)*$2(,| )" ".github/workflows/$1" | grep -v -- --alias)" || true
  [ -n "$lines" ] && [ "$(wc -l <<<"$lines")" -eq 1 ] || die "$1 has no single test-coverage.py line that answers for $2"
  echo "$lines"
}
check() { # <CI's command line> <listing>
  local -a words
  local i
  read -r -a words <<<"$1"
  for i in "${!words[@]}"; do [ "${words[$i]}" != --listing ] || words[$((i + 1))]="$2"; done
  "${words[@]}"
}

parts() { # the parts of a split task together run the whole task, each test once
  local t rc=0
  for t in windows-runs-udp-jvmtest ios-shards quiche-jvm-parts; do
    bash ".github/scripts/tests/$t.test.sh" >"$work/$t.log" 2>&1 || { cat "$work/$t.log" >&2; rc=1; }
  done
  return $rc
}

linux="$(command_of build-linux.yaml jvmTest)"
if [ "$(uname -s)" != Darwin ]; then
  status=0
  check "$linux" "$listing" || status=1
  parts || status=1
  exit "$status"
fi
apple="$(command_of build-apple.yaml macosArm64Test)"
status=0
check "$apple" "$listing" || status=1
{
  grep -vE '^task [^ ]+ (macos|ios|tvos|watchos)[A-Za-z0-9]*$' "$listing"
  grep -E '^task [^ ]+ linux[A-Za-z0-9]*$' .github/scripts/tests/fixtures/test-tasks-linux.txt
} >"$work/as-linux"
check "$linux" "$work/as-linux" || status=1
parts || status=1
exit "$status"
