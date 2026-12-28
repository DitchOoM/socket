#!/usr/bin/env bash
# The ownership checks (build-logic/ownership) over every module: builds the checkers, runs their tests, and compiles the main sources of
# every target this machine compiles, a report being an error.
#
#   scripts/ownership-checks.sh [--log FILE] [compile tasks or Gradle options...]     check (default tasks: every target of this machine)
#   scripts/ownership-checks.sh --prepare                                             build and test the checkers only; prints their folder
#
# The checkers are kept in ${OWNERSHIP_HOME:-~/.cache/ownership-checks}/<key>, the key being their sources and the versions they are built
# against. They are put there only after their tests passed, so a folder that exists is a checked one. The path is the same for every checkout
# of a machine: a gate passes it to its own build (gate-snapshot.sh), whose compile results then stay usable from the build cache.
#
# Here nothing comes from a cache: each compilation runs, and the checkers write a note for it (its task and module). A compile task
# without its note, or a run with none, fails: a check that did not run is not a pass.
set -euo pipefail

root="$(cd "$(dirname "$0")/.." && pwd)"
checkers="$root/build-logic/ownership"
die() { echo "ownership-checks: $*" >&2; exit 2; }

sum() { if command -v sha256sum >/dev/null 2>&1; then sha256sum "$@"; else shasum -a 256 "$@"; fi; }

prepare() { # prints the folder of the checkers
  local key home folder new
  key="$({
    cd "$checkers"
    find src build.gradle.kts settings.gradle.kts ownership.txt -type f | LC_ALL=C sort | while IFS= read -r f; do sum "$f"; done
    grep -E '^(kotlin|kotlinxCoroutines|buffer) = ' "$root/gradle/libs.versions.toml"
  } | sum | cut -c1-16)"
  home="${OWNERSHIP_HOME:-$HOME/.cache/ownership-checks}"
  folder="$home/$key"
  if [ ! -f "$folder/ownership.jar" ]; then
    java "$root/scripts/OwnershipNamesCheck.java" "$root" >&2 || die "ownership.txt names something that is not there"
    "$root/gradlew" -p "$checkers" --no-scan --no-watch-fs jar test >&2 || die "the checkers do not build, or a test of theirs failed"
    mkdir -p "$home"
    new="$(mktemp -d "$home/.new.XXXXXX")"
    cp "$checkers/build/libs/ownership.jar" "$checkers/ownership.txt" "$new/"
    # Another gate may have put the same one there meanwhile.
    mv "$new" "$folder" 2>/dev/null || true
    [ ! -d "$new" ] || rm -rf "${new:?}"
    rm -rf "${folder:?}/$(basename "$new")"
    [ -f "$folder/ownership.jar" ] || die "could not keep the checkers in $folder"
  fi
  printf '%s\n' "$folder"
}

if [ "${1:-}" = --prepare ]; then prepare; exit 0; fi
log=""
if [ "${1:-}" = --log ]; then [ $# -ge 2 ] || die "--log needs a file"; log="$2"; shift 2; fi

java "$root/scripts/OwnershipNamesCheck.java" "$root"
folder="$(prepare)"
tasks=0
for a in "$@"; do case "$a" in -* | */*) ;; *) tasks=1 ;; esac; done # a path is an option's value
if [ "$tasks" = 0 ]; then
  set -- "$@" compileKotlinJvm compileDebugKotlinAndroid compileKotlinJs compileKotlinWasmJs
  if [ "$(uname -s)" = Darwin ]; then set -- "$@" compileKotlinMacosArm64 compileKotlinIosArm64; else set -- "$@" compileKotlinLinuxX64; fi
fi
if [ -z "${ANDROID_HOME:-}" ] && [ -d "$HOME/Library/Android/sdk" ]; then export ANDROID_HOME="$HOME/Library/Android/sdk"; fi
work="$(mktemp -d)"
trap 'rm -rf "${work:?}"' EXIT
mkdir "$work/notes"
[ -n "$log" ] || log="$work/log"
rc=0
cd "$root"
./gradlew --init-script "$checkers/check.init.gradle" "-Pownership.home=$folder" "-Pownership.notes=$work/notes" \
  --no-build-cache --no-configuration-cache --no-scan --no-watch-fs -Pkotlin.incremental=false --continue "$@" >"$log" 2>&1 || rc=$?
grep -E '\[(LAUNCH_WITHOUT_END|LOST_ON_CANCEL|SHIELD_RAISES|NOT_GIVEN_BACK|UNDELIVERED_ELEMENT|ATOMIC_START|FLOW_OF_TAKEN|UNDRAINED|TOLD_TOO_EARLY)\]' "$log" | grep '^[ew]: ' | sort -u || true
if [ "$rc" -ne 0 ]; then
  grep -A 12 'went wrong' "$log" | head -60 || true
  echo "ownership-checks: FAILED"
  exit 1
fi
count="$(find "$work/notes" -type f | wc -l | tr -d ' ')"
[ "$count" -gt 0 ] || die "nothing was compiled with the checkers"
for t in "$@"; do
  case "$t" in -* | */*) continue ;; esac
  n="$(find "$work/notes" -type f -name "*${t##*:}" | wc -l | tr -d ' ')"
  [ "$n" -gt 0 ] || die "$t compiled nothing with the checkers"
  echo "ownership-checks: ${t##*:}: $n modules"
done
echo "ownership-checks: $count compilations, no report"
