#!/usr/bin/env bash
# Builds the release knbench executable of one commit, with the harness dropped in and left uncommitted on that commit.
#
#   scripts/native-bench/build.sh <macosArm64|linuxX64> <git ref> <label> <out dir> [timeout seconds, default 3300]
#
# macosArm64 builds on this Mac in a detached worktree of <ref> under <out dir>/wt-<label>; linuxX64 builds on the Linux box
# named by $KNB_LINUX_HOST (an ssh alias) through scripts/alien-run.sh, from a throwaway local commit of <ref> + the harness
# (never pushed). The result is <out dir>/<label>-<target>.kexe (the Linux one is copied back from the box as well as left in
# ~/knb on it). Logs: <out dir>/build-<label>-<target>.log.
set -euo pipefail
target="${1:?target}"; ref="${2:?ref}"; label="${3:?label}"; out="${4:?out dir}"; limit="${5:-3300}"
repo="$(cd "$(dirname "$0")/../.." && pwd)"
mkdir -p "$out"; out="$(cd "$out" && pwd)"
wt="$out/wt-$label-$target"
log="$out/build-$label-$target.log"
git -C "$repo" worktree prune
[ -e "$wt" ] || git -C "$repo" worktree add -q --detach "$wt" "$ref"
"$repo/scripts/native-bench/apply-harness.sh" "$wt" > /dev/null
case "$target" in
  macosArm64)
    (cd "$wt" && timeout "$limit" ./gradlew :benchmark-native:linkReleaseExecutableMacosArm64 -PlinuxTargets=false --console=plain) > "$log" 2>&1
    cp "$wt/benchmarks/native/build/bin/macosArm64/releaseExecutable/knbench.kexe" "$out/$label-$target.kexe"
    ;;
  linuxX64)
    host="${KNB_LINUX_HOST:?set KNB_LINUX_HOST to the ssh alias of the Linux box}"
    # A throwaway commit on top of <ref>: alien-run.sh ships a commit, not a working tree.
    (cd "$wt" && git add -A benchmarks/native settings.gradle.kts && git -c user.name=knbench -c user.email=knbench@localhost commit -q --no-verify -m "knbench harness on $label" || true)
    sha="$(git -C "$wt" rev-parse HEAD)"
    rm -f "$out/$label-$target.kexe"
    (cd "$wt" && PREPUSH_HOST="$host" timeout "$limit" "$repo/scripts/alien-run.sh" --artifact "benchmarks/native/build/bin/linuxX64/releaseExecutable/knbench.kexe=$out/$label-$target.kexe" "$sha" -- :benchmark-native:linkReleaseExecutableLinuxX64 -PappleTargets=false --no-scan --no-configuration-cache ${KNB_GRADLE_ARGS:-}) > "$log" 2>&1
    # alien-run.sh removes its copy of the tree when the run ends, so it brings the binary back itself (--artifact).
    [ -s "$out/$label-$target.kexe" ] || { echo "build: linuxX64 knbench.kexe did not come back; see $log" >&2; exit 1; }
    ;;
  *) echo "build: unknown target $target" >&2; exit 2 ;;
esac
echo "$out/$label-$target.kexe"
