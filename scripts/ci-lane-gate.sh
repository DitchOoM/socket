#!/usr/bin/env bash
# The CI lanes' Gradle tasks for the modules a change touches, run here before the push.
#
#   scripts/ci-lane-gate.sh [--base REF] [--lanes checks,quic] [--all] [--dry-run] [-- extra gradle args]
#
# It asks the same planner CI's `plan` job runs (.github/scripts/affected-modules.py, the Gradle project graph) which modules
# the change reaches (committed, staged, unstaged and new files, against --base, default origin/a9/assemble or origin/main),
# then runs the tasks of the same legs build-linux.yaml runs, kept to those modules:
#   checks   the Linux checks legs (core, quic, http): .github/scripts/linux-checks-shards.sh is the one list CI also reads.
#            On a macOS host the Linux/K-N-only tasks (linuxX64*) are left out and said so; run it on a Linux rig for them.
#   quic     :quic-quiche:jvmTest on the default backend, when the plan turns the QUIC lanes on
#            (CI's other legs: -PquicheJvmBackend=jni|ffm -PjvmTestLauncher=21|17; pass them after `--`).
# A change that CI would run in full (build logic, Gradle files, workflows, scripts, the root module, an integrate/main branch)
# runs every leg's whole list. --dry-run prints the Gradle command lines and runs nothing. Exit status: Gradle's.
set -uo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"
cd "$root" || exit 2

base=""; lanes="checks,quic"; all=0; dry=0; extra=()
while [ $# -gt 0 ]; do
  case "$1" in
    --base) base="$2"; shift 2 ;;
    --lanes) lanes="$2"; shift 2 ;;
    --all) all=1; shift ;;
    --dry-run) dry=1; shift ;;
    --) shift; extra=("$@"); break ;;
    -h|--help) sed -n '2,16p' "$0"; exit 0 ;;
    *) echo "unknown argument $1" >&2; exit 2 ;;
  esac
done
if [ -z "$base" ]; then
  for c in origin/a9/assemble origin/main; do git rev-parse -q --verify "$c" >/dev/null && { base="$c"; break; }; done
fi
branch="$(git rev-parse --abbrev-ref HEAD)"

files=()
while IFS= read -r f; do [ -n "$f" ] && files+=("$f"); done < <({ git diff --name-only "$base"; git ls-files -o --exclude-standard; } | sort -u)
vopt=(); [ -n "${ORG_GRADLE_PROJECT_version:-}" ] || vopt=(-Pversion=0.0.0-gate)
if [ "$all" -eq 1 ]; then
  plan="$(python3 .github/scripts/affected-modules.py --root . --files build.gradle.kts)"
else
  [ "${#files[@]}" -gt 0 ] || { echo "no changes against $base"; exit 0; }
  plan="$(python3 .github/scripts/affected-modules.py --root . --files "${files[@]}" --ref "$branch")" || { echo "the planner failed: running everything"; plan="$(python3 .github/scripts/affected-modules.py --root . --files build.gradle.kts)"; }
fi
get() { printf '%s\n' "$plan" | sed -n "s/^$1=//p"; }
full="$(get full)"; echo "plan: full=$full  $(get reason | cut -c1-200)"
modules=" $(get modules | tr ',' ' ') "
host="$(uname -s)"
rc=0
run() { echo "+ ./gradlew $*"; [ "$dry" -eq 1 ] || ./gradlew "$@"; }

case ",$lanes," in *,checks,*)
  for s in $(python3 - "$(get checks_shards)" <<'PY'
import json, sys
print(" ".join(json.loads(sys.argv[1])))
PY
  ); do
    tasks=()
    for t in $(.github/scripts/linux-checks-shards.sh tasks "$s"); do
      m="${t%:*}"; [ -n "$m" ] || m=":"
      [ "$full" = true ] || case "$modules" in *" $m "*) ;; *) continue ;; esac
      if [ "$host" != Linux ]; then case "$t" in *:linuxX64Test) continue ;; esac; fi
      tasks+=("$t")
    done
    [ "${#tasks[@]}" -gt 0 ] || { echo "leg $s: nothing for these modules"; continue; }
    [ "$host" = Linux ] || echo "leg $s: linuxX64 tasks left out on $host (run this on a Linux rig for them)"
    echo "== checks leg: $s"
    run "${tasks[@]}" -PquicEchoAllArches=true --continue "${vopt[@]}" "${extra[@]}" || rc=1
  done ;;
esac
case ",$lanes," in *,quic,*)
  if [ "$(get quic_lanes)" = true ]; then
    echo "== quic: :quic-quiche:jvmTest (default backend)"
    run :quic-quiche:jvmTest -PlinuxTargets=false --continue "${vopt[@]}" "${extra[@]}" || rc=1
  else
    echo "== quic: not affected"
  fi ;;
esac
exit "$rc"
