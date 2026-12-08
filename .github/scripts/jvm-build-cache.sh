#!/usr/bin/env bash
#
# Hands Gradle build-cache entries from one job of a run to others (build-apple.yaml: `jvm-compile` -> the `JVM quiche` legs).
#
#   jvm-build-cache.sh stage <marker file> <dest dir>   copy the entries written since the marker was made
#   jvm-build-cache.sh install <src dir>                copy entries into the local build cache, never over an existing one
#
# Only entries the build STORED are staged (newer than the marker): the restored Gradle cache already holds the older ones in
# every job, and the whole directory can be gigabytes of Kotlin/Native output the legs never read. An entry is named by the
# hash of its task's inputs, so a stale or foreign one is never used: it just does not match. Lock and GC files are left out.
# GRADLE_BUILD_CACHE_DIR overrides ~/.gradle/caches/build-cache-1 (tests).
set -euo pipefail

bc="${GRADLE_BUILD_CACHE_DIR:-$HOME/.gradle/caches/build-cache-1}"
mode="${1:?usage: jvm-build-cache.sh stage <marker> <dest> | install <src>}"

case "$mode" in
  stage)
    marker="${2:?marker file}"
    dest="${3:?dest dir}"
    [ -f "$marker" ] || { echo "::error::jvm-build-cache: marker $marker does not exist"; exit 1; }
    [ -d "$bc" ] || { echo "::error::jvm-build-cache: no build cache at $bc"; exit 1; }
    mkdir -p "$dest"
    find "$bc" -type f -newer "$marker" ! -name '*.lock' ! -name 'gc.properties' -print0 |
      while IFS= read -r -d '' f; do
        cp -p "$f" "$dest/${f#"$bc"/}"
      done
    n=$(find "$dest" -type f | wc -l | tr -d ' ')
    [ "$n" -gt 0 ] || { echo "::error::jvm-build-cache: the build stored no entries; nothing to hand over"; exit 1; }
    echo "staged $n build-cache entries, $(du -sh "$dest" | cut -f1)"
    ;;
  install)
    src="${2:?src dir}"
    [ -d "$src" ] || { echo "jvm-build-cache: no $src; nothing to install"; exit 1; }
    mkdir -p "$bc"
    before=$(find "$bc" -type f | wc -l | tr -d ' ')
    # Not `cp -n`: BSD cp exits 1 when it skips an existing file.
    (cd "$src" && find . -type f -print0) |
      while IFS= read -r -d '' f; do
        [ -e "$bc/$f" ] && continue
        mkdir -p "$(dirname "$bc/$f")"
        cp -p "$src/$f" "$bc/$f"
      done
    after=$(find "$bc" -type f | wc -l | tr -d ' ')
    echo "installed $((after - before)) build-cache entries ($(find "$src" -type f | wc -l | tr -d ' ') offered)"
    ;;
  *)
    echo "usage: jvm-build-cache.sh stage <marker> <dest> | install <src>" >&2
    exit 2
    ;;
esac
