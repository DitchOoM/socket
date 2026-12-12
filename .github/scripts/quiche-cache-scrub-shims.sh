#!/usr/bin/env bash
# Deletes every JNI shim and libditchoom_qnet output from restored quiche native cache directories, so a run links the shim from
# its own checkout. Run it right after every restore of a cache keyed on quiche-native-key's `lib-digest`
# (the Linux, Apple and simulation natives).
#
# Why: those caches key on libquiche's inputs alone (quiche-native-inputs.sh --lib), so one entry serves every
# commit that changes only the shim sources (src/jni: quiche_jni.c; src/qnet: qnet*). The entry was saved by some
# such commit with ITS shim beside the libquiche. Left in place, that shim (and its `.jni-built-<ver>` marker)
# would pair this run's libquiche with another commit's shim, and the Gradle shim task's guard is an mtime
# comparison, which a restore can satisfy. Deleted, the shim task finds no output and relinks it (seconds).
# What remains, libquiche and its `.built-<ver>-...-<patch digest>` marker, is exactly what the key names.
#
# Removed, in any directory under the arguments: lib*_jni.{so,dylib} (the shim, production and simulation),
# lib*_pin.{so,dylib} (the simulation's entropy pin, built by the same task from quic-quiche-sim/src/jni),
# libditchoom_qnet.{so,dylib} (the network I/O library, linked from src/qnet by its own task) and the shim task's
# `.jni-built-*` and qnet's `.qnet-built-*` markers. A directory that does not exist is a cache miss and is skipped.
#
# Usage: quiche-cache-scrub-shims.sh <dir>...
set -euo pipefail
[ "$#" -gt 0 ] || { echo "usage: quiche-cache-scrub-shims.sh <dir>..." >&2; exit 2; }

removed=0
for dir in "$@"; do
  if [ ! -d "$dir" ]; then
    echo "$dir: absent (nothing restored)"
    continue
  fi
  while IFS= read -r -d '' f; do
    rm -f "$f"
    echo "removed $f"
    removed=$((removed + 1))
  done < <(find "$dir" \( -type f -o -type l \) \( \
    -name 'lib*_jni.so' -o -name 'lib*_jni.dylib' -o \
    -name 'lib*_pin.so' -o -name 'lib*_pin.dylib' -o \
    -name 'libditchoom_qnet.so' -o -name 'libditchoom_qnet.dylib' -o \
    -name '.jni-built-*' -o -name '.qnet-built-*' \) -print0)
done
echo "scrubbed $removed shim file(s); the shims are linked from this checkout"
