#!/usr/bin/env bash
# Drops the Kotlin/Native benchmark harness (benchmarks/native + its settings include) into another worktree of this repo, so
# any commit can be measured without the harness being committed on it. Usage:
#
#   scripts/native-bench/apply-harness.sh <target worktree>
#
# The harness is copied from the checkout this script lives in. It uses only the public API of :tcp and :quic-quiche, which has been
# stable across the alpha06 commits; a commit that changes it needs the harness adapted here first.
set -euo pipefail
here="$(cd "$(dirname "$0")/../.." && pwd)"
dest="${1:?usage: apply-harness.sh <target worktree>}"
[ -f "$dest/settings.gradle.kts" ] || { echo "apply-harness: $dest is not a worktree of this repo" >&2; exit 2; }
rm -rf "$dest/benchmarks/native"
mkdir -p "$dest/benchmarks"
cp -R "$here/benchmarks/native" "$dest/benchmarks/native"
rm -rf "$dest/benchmarks/native/build"
if ! grep -q 'benchmark-native' "$dest/settings.gradle.kts"; then
  printf '\ninclude(":benchmark-native")\nproject(":benchmark-native").projectDir = file("benchmarks/native")\n' >> "$dest/settings.gradle.kts"
fi
echo "harness applied to $dest"
