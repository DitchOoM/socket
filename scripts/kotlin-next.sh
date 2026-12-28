#!/usr/bin/env bash
# Tries the next Kotlin early, so that the day it becomes stable the libraries can switch at once.
#
#   scripts/kotlin-next.sh [--force] [--keep] [--version V] [--steps a,b,c]
#   scripts/kotlin-next.sh --newest CURRENT [--stable] [--same-major] < versions     (the ordering, for the script's test)
#
# No LLM, no push, no secret. Asks Maven Central (and Google's Maven for the Android Gradle plugin) for the newest Kotlin above the one in
# gradle/libs.versions.toml (alpha, beta, RC or stable; dev/eap/titan builds are not candidates) and for the newest stable KSP, Poko,
# coroutines, ktlint plugin and Android Gradle plugin of the SAME MAJOR as ours (a new major is a decision, not a try). It writes them into a
# THROWAWAY checkout of the current head (a git worktree, removed afterwards) and runs, each with its own log and result, going on after a red:
#
#   poko      :outcome compiles with the Poko plugin (every module uses it); when it is red the steps after it run without Poko
#   plugin    our compiler plugin (build-logic/ownership) builds and its own tests pass          scripts/ownership-checks.sh --prepare
#   ownership the ownership checks compile every target with the plugin: a report is an error. The head passes with the current Kotlin, so
#             "the same reports" is "none"; a report that appears with the new compiler is a difference
#   compile   the library compiles on JVM, Android, JS, wasmJs, macOS, iOS (no plugin)
#   abi       updateKotlinAbi in the checkout; every changed line of every api/ dump is named
#   jvmtest   :sans-io :io :tcp :quic-quiche jvmTest
#   alloc     their allocation gates (jvmAllocationTest, jvmAllocationC1Test, coreAllocationTest)
#
# Prints one table: step, result, seconds, first error. Exit codes: 0 nothing newer, already tried or all green; 1 something red; 2 could not
# try (no answer from Maven, no checkout, no slot to build in). The version and commit that were tried are remembered in
# $KOTLIN_NEXT_HOME/tried (default ~/.cache/kotlin-next): the same version at the same commit does nothing, --force tries again.
#
# Environment: KOTLIN_NEXT_WRAP  words put before every build command (a queue of the machine, for example); an exit 75 of it is "no slot" (exit 2)
#              KOTLIN_NEXT_MAVEN, KOTLIN_NEXT_GOOGLE, KOTLIN_NEXT_PORTAL  base URLs (file:// works)
#              KOTLIN_NEXT_GRADLE_ARGS  default "--no-scan --no-watch-fs --max-workers=2"
#              KOTLIN_NEXT_STEPS  the same as --steps
set -uo pipefail

root="$(cd "$(dirname "$0")/.." && pwd)"
MAVEN="${KOTLIN_NEXT_MAVEN:-https://repo.maven.apache.org/maven2}"
GOOGLE="${KOTLIN_NEXT_GOOGLE:-https://dl.google.com/dl/android/maven2}"
PORTAL="${KOTLIN_NEXT_PORTAL:-https://plugins.gradle.org/m2}"
home="${KOTLIN_NEXT_HOME:-$HOME/.cache/kotlin-next}"
GARGS="${KOTLIN_NEXT_GRADLE_ARGS---no-scan --no-watch-fs --max-workers=2}"
# shellcheck disable=SC2206
WRAP=(${KOTLIN_NEXT_WRAP:-})

# Version ordering: major.minor.patch, then Alpha < Beta < RC < stable, then the number (RC < RC2). Anything else (dev, eap, titan, M1) is no
# candidate. Reads versions on stdin; prints the newest above CURRENT, nothing when there is none.
newest() {
  python3 -I "$root/scripts/kotlin_next_versions.py" "$@"
}

if [ "${1:-}" = --newest ]; then
  [ $# -ge 2 ] || { echo "kotlin-next: --newest needs the current version" >&2; exit 2; }
  cur="$2"
  shift 2
  newest "$cur" "$@"
  exit 0
fi

force=0 keep=0 forced_version="" steps="${KOTLIN_NEXT_STEPS:-}"
while [ $# -gt 0 ]; do
  case "$1" in
    --force) force=1 ;;
    --keep) keep=1 ;;
    --version) forced_version="${2:?--version needs a value}"; shift ;;
    --steps) steps="${2:?--steps needs a list}"; shift ;;
    *) echo "kotlin-next: unknown argument $1" >&2; exit 2 ;;
  esac
  shift
done

could_not() { echo "kotlin-next: could not try: $*" >&2; exit 2; }
versions_of() { # versions_of <url of maven-metadata.xml>
  curl -fsS -m 90 --retry 2 "$1" | grep -o '<version>[^<]*' | sed 's/<version>//'
}
toml="$root/gradle/libs.versions.toml"
toml_get() { sed -n "s/^$1 = \"\\(.*\\)\"/\\1/p" "$toml" | head -1; }
props_get() { sed -n "s/^$1=\\(.*\\)/\\1/p" "$root/gradle.properties" | head -1; }

current="$(toml_get kotlin)"
[ -n "$current" ] || could_not "no kotlin = \"...\" in gradle/libs.versions.toml"
commit="$(git -C "$root" rev-parse HEAD 2>/dev/null)" || could_not "$root is no git checkout"

if [ -n "$forced_version" ]; then
  target="$forced_version"
else
  all="$(versions_of "$MAVEN/org/jetbrains/kotlin/kotlin-gradle-plugin/maven-metadata.xml")" || could_not "no answer from $MAVEN"
  [ -n "$all" ] || could_not "no versions of kotlin-gradle-plugin at $MAVEN"
  target="$(printf '%s\n' "$all" | newest "$current")"
  if [ -z "$target" ]; then echo "kotlin-next: nothing newer than Kotlin $current"; exit 0; fi
fi
mkdir -p "$home"
if [ "$force" = 0 ] && grep -qxF "$target $commit" "$home/tried" 2>/dev/null; then
  echo "kotlin-next: Kotlin $target at ${commit:0:10} was tried already ($home/tried); --force tries again"
  exit 0
fi

# The versions that go with it: the newest stable of our own major.
pick() { # pick <name> <current> <metadata url>
  local list
  list="$(versions_of "$3")" || return 1
  local n
  n="$(printf '%s\n' "$list" | newest "$2" --stable --same-major)"
  printf '%s\n' "${n:-$2}"
}
changes=()
change() { [ "$2" = "$3" ] || changes+=("$1 $2 -> $3"); } # change <label> <old> <new>
ksp_now="$(toml_get ksp)"; agp_now="$(toml_get androidGradlePlugin)"; ktlint_now="$(toml_get ktlint)"
coro_now="$(toml_get kotlinxCoroutines)"; poko_now="$(props_get pokoVersion)"
ksp_new="$(pick ksp "$ksp_now" "$MAVEN/com/google/devtools/ksp/symbol-processing-gradle-plugin/maven-metadata.xml")" || could_not "no answer for KSP"
agp_new="$(pick agp "$agp_now" "$GOOGLE/com/android/tools/build/gradle/maven-metadata.xml")" || could_not "no answer for the Android Gradle plugin"
ktlint_new="$(pick ktlint "$ktlint_now" "$PORTAL/org/jlleitschuh/gradle/ktlint-gradle/maven-metadata.xml")" || could_not "no answer for the ktlint plugin"
coro_new="$(pick coroutines "$coro_now" "$MAVEN/org/jetbrains/kotlinx/kotlinx-coroutines-core/maven-metadata.xml")" || could_not "no answer for coroutines"
poko_new="$poko_now"
[ -z "$poko_now" ] || poko_new="$(pick poko "$poko_now" "$MAVEN/dev/drewhamilton/poko/poko-gradle-plugin/maven-metadata.xml")" || could_not "no answer for Poko"
change ksp "$ksp_now" "$ksp_new"
change androidGradlePlugin "$agp_now" "$agp_new"
change ktlint "$ktlint_now" "$ktlint_new"
change kotlinxCoroutines "$coro_now" "$coro_new"
change pokoVersion "$poko_now" "$poko_new"
# atomicfu: this repository does not use the plugin (nothing in the catalog), so there is nothing to move.

work="$home/work/${target//[^A-Za-z0-9._-]/_}"
logs="$home/logs/${target//[^A-Za-z0-9._-]/_}-${commit:0:10}"
rm -rf "$logs"
mkdir -p "$logs"
if [ -e "$work" ]; then git -C "$root" worktree remove --force "$work" >/dev/null 2>&1 || rm -rf "$work"; fi
mkdir -p "$(dirname "$work")"
git -C "$root" worktree add --detach "$work" "$commit" >"$logs/checkout.log" 2>&1 || could_not "git worktree add failed: $(tail -1 "$logs/checkout.log")"
cleanup() { if [ "$keep" = 0 ]; then git -C "$root" worktree remove --force "$work" >/dev/null 2>&1 || rm -rf "$work"; git -C "$root" worktree prune; fi; }
trap cleanup EXIT
if [ -n "$(git -C "$root" status --porcelain --untracked-files=no)" ]; then echo "kotlin-next: note: $root has uncommitted changes; only the commit ${commit:0:10} is tried" >&2; fi

setv() { perl -pi -e "s/^$1 = \".*\"/$1 = \"$2\"/" "$work/gradle/libs.versions.toml"; }
setv kotlin "$target"; setv ksp "$ksp_new"; setv androidGradlePlugin "$agp_new"; setv ktlint "$ktlint_new"; setv kotlinxCoroutines "$coro_new"
[ -z "$poko_now" ] || perl -pi -e "s/^pokoVersion=.*/pokoVersion=$poko_new/" "$work/gradle.properties"
[ "$(sed -n 's/^kotlin = "\(.*\)"/\1/p' "$work/gradle/libs.versions.toml" | head -1)" = "$target" ] || could_not "could not write Kotlin $target into the catalog"

if [ -z "${ANDROID_HOME:-}" ] && [ -d "$HOME/Library/Android/sdk" ]; then export ANDROID_HOME="$HOME/Library/Android/sdk"; fi
nopoko=()
run() { "${WRAP[@]+"${WRAP[@]}"}" "$@"; }
gradle() { run ./gradlew $GARGS --continue ${nopoko[@]+"${nopoko[@]}"} "$@"; }

first_error() { # first_error <log>
  local l
  l="$(grep -m1 -E '^e: |^error: |error: |\[[A-Z_]+\] ' "$1" 2>/dev/null)"
  case "$l" in *FileAnalysisException*) c="$(grep -m1 '^Caused by: ' "$1" 2>/dev/null)"; [ -z "$c" ] || l="$c" ;; esac # a checker or plugin that throws: say what threw
  [ -n "$l" ] || l="$(grep -m1 -A1 'What went wrong' "$1" 2>/dev/null | tail -1)"
  [ -n "$l" ] || l="$(grep -m1 -E 'FAILED|FAIL' "$1" 2>/dev/null)"
  [ -n "$l" ] || l="$(grep -v '^[[:space:]]*$' "$1" 2>/dev/null | tail -1)"
  printf '%s' "$l" | sed -E 's/^[[:space:]]+//' | cut -c1-140
}
table="$logs/table.tsv"
: >"$table"
noslot=0
step() { # step <id> <command...>
  local id="$1" t0 rc res err
  shift
  if [ -n "$steps" ] && [[ ",$steps," != *",$id,"* ]]; then return 0; fi
  t0=$(date +%s)
  (cd "$work" && "$@") >"$logs/$id.log" 2>&1
  rc=$?
  if [ "$rc" = 0 ]; then res=green; err=""
  elif [ "$rc" = 75 ]; then res="not run"; err="no slot to build in (exit 75)"; noslot=1
  else res=RED; err="$(first_error "$logs/$id.log")"; fi
  printf '%s\t%s\t%s\t%s\n' "$id" "$res" "$(( $(date +%s) - t0 ))" "$err" >>"$table"
}

abi_step() {
  gradle updateKotlinAbi || return $?
  git add -N . >/dev/null 2>&1
  if git diff --quiet -- '*/api/*'; then return 0; fi
  echo "ABI differences (every changed line of the dumps under api/):"
  git diff --stat -- '*/api/*'
  git diff -U0 -- '*/api/*' | grep -E '^(\+\+\+|---|[-+])'
  return 1
}
# A step is a command or a function of this script; it runs in the throwaway checkout.
step plugin run scripts/ownership-checks.sh --prepare
# Poko (a compiler plugin of someone else, on every module) is the first thing a new compiler breaks. One small module says so at once; when it
# is red, the compilations below run without Poko so that what comes after it is still seen, and the steps whose answer would be noise
# without Poko's equals/hashCode/toString (abi, jvmtest, alloc) say "n/a".
step poko gradle :outcome:compileKotlinJvm
pokoless=0
if [ -z "$steps" ] || [[ ",$steps," == *",poko,"* ]]; then
  if [ "$(awk -F'\t' '$1=="poko"{print $2}' "$table")" = RED ]; then pokoless=1; nopoko=(--init-script "$root/scripts/kotlin-next-no-poko.init.gradle"); fi
fi
skipped() { # skipped <id> <why>
  if [ -n "$steps" ] && [[ ",$steps," != *",$1,"* ]]; then return 0; fi
  printf '%s\t%s\t%s\t%s\n' "$1" "n/a" 0 "$2" >>"$table"
}
step ownership run scripts/ownership-checks.sh --log "$logs/ownership.gradle.log" --max-workers=2 ${nopoko[@]+"${nopoko[@]}"}
step compile gradle compileKotlinJvm compileDebugKotlinAndroid compileKotlinJs compileKotlinWasmJs compileKotlinMacosArm64 compileKotlinIosArm64
if [ "$pokoless" = 1 ]; then
  skipped abi "Poko does not load: the dumps would lack its members"
  skipped jvmtest "Poko does not load: equality of the value classes would fail everywhere"
  skipped alloc "Poko does not load"
else
  step abi abi_step
  step jvmtest gradle :sans-io:jvmTest :io:jvmTest :tcp:jvmTest :quic-quiche:jvmTest
  step alloc gradle :sans-io:jvmAllocationTest :sans-io:jvmAllocationC1Test :io:jvmAllocationTest :io:jvmAllocationC1Test :tcp:jvmAllocationTest :tcp:jvmAllocationC1Test :quic-quiche:coreAllocationTest :quic-quiche:jvmAllocationC1Test
fi

report="$logs/report.txt"
{
  echo "Kotlin $current -> $target at ${commit:0:10}"
  echo "moved with it: $(IFS=';'; echo "${changes[*]:-nothing else}")"
  printf '%-10s %-8s %6s  %s\n' step result secs "first error"
  while IFS=$'\t' read -r id res secs err; do printf '%-10s %-8s %6s  %s\n' "$id" "$res" "$secs" "$err"; done <"$table"
  echo "logs: $logs"
} | tee "$report"
if [ "$(grep -c . "$table")" = 0 ]; then could_not "no step ran (--steps $steps)"; fi
[ "$noslot" = 0 ] || could_not "a step found no slot to build in; nothing remembered"
printf '%s %s\n' "$target" "$commit" >>"$home/tried"
if cut -f2 "$table" | grep -qx RED; then exit 1; fi
exit 0
