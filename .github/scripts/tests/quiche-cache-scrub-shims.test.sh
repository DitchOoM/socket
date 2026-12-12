#!/usr/bin/env bash
# Tests for .github/scripts/quiche-cache-scrub-shims.sh: every shim output goes, every libquiche output stays.
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
script="$here/../quiche-cache-scrub-shims.sh"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

fail=0
report() { # report <description> <0|1>
  if [ "$2" = 0 ]; then echo "ok   $1"; else echo "FAIL $1"; fail=1; fi
}
gone() { if [ ! -e "$work/$1" ]; then report "removes $1" 0; else report "removes $1" 1; fi; }
kept() { if [ -e "$work/$1" ]; then report "keeps $1" 0; else report "keeps $1" 1; fi; }

# A restored tree as each cache family holds it.
mk() { mkdir -p "$(dirname "$work/$1")"; echo x > "$work/$1"; }
for f in \
  linux-x64/lib/libquiche.so linux-x64/lib/libquiche.a linux-x64/lib/libquiche_jni.so \
  linux-x64/lib/libditchoom_qnet.so linux-x64/lib/.qnet-built-0123456789abcdef \
  macos-arm64/lib/libditchoom_qnet.dylib macos-arm64/lib/.qnet-built-0123456789abcdef \
  linux-x64/lib/.built-0.29.3-qlog-jvm-0123456789ab linux-x64/lib/.jni-built-0.29.3 \
  macos-arm64/lib/libquiche.dylib macos-arm64/lib/libquiche.a macos-arm64/lib/libquiche_jni.dylib \
  macos-arm64/lib/.built-0.29.3-qlog-0123456789ab macos-arm64/lib/.built-0.29.3-qlog-jvm-0123456789ab \
  macos-arm64/lib/.jni-built-0.29.3 ios-arm64/lib/libquiche.a ios-arm64/lib/.bssl-vendored \
  sim/lib/libquiche_sim.dylib sim/lib/libquiche_sim_jni.dylib sim/lib/libquiche_sim_pin.dylib \
  sim/lib/.built-0.29.3-qlog-jvm-0123456789abSim sim/lib/.jni-built-0.29.3; do
  mk "$f"
done

out=$(bash "$script" "$work/linux-x64" "$work/macos-arm64/lib" "$work/ios-arm64/lib" "$work/sim/lib" "$work/not-restored")

gone linux-x64/lib/libquiche_jni.so
gone linux-x64/lib/libditchoom_qnet.so
gone linux-x64/lib/.qnet-built-0123456789abcdef
gone macos-arm64/lib/libditchoom_qnet.dylib
gone macos-arm64/lib/.qnet-built-0123456789abcdef
gone linux-x64/lib/.jni-built-0.29.3
gone macos-arm64/lib/libquiche_jni.dylib
gone macos-arm64/lib/.jni-built-0.29.3
gone sim/lib/libquiche_sim_jni.dylib
gone sim/lib/libquiche_sim_pin.dylib
gone sim/lib/.jni-built-0.29.3
kept linux-x64/lib/libquiche.so
kept linux-x64/lib/libquiche.a
kept linux-x64/lib/.built-0.29.3-qlog-jvm-0123456789ab
kept macos-arm64/lib/libquiche.dylib
kept macos-arm64/lib/libquiche.a
kept macos-arm64/lib/.built-0.29.3-qlog-0123456789ab
kept macos-arm64/lib/.built-0.29.3-qlog-jvm-0123456789ab
kept ios-arm64/lib/libquiche.a
kept ios-arm64/lib/.bssl-vendored
kept sim/lib/libquiche_sim.dylib
kept sim/lib/.built-0.29.3-qlog-jvm-0123456789abSim

if grep -q 'scrubbed 11 shim file(s)' <<<"$out"; then report "counts what it removed" 0; else report "counts what it removed" 1; fi
if grep -q 'not-restored: absent' <<<"$out"; then report "an absent directory is a miss, not an error" 0; else report "an absent directory is a miss, not an error" 1; fi
if bash "$script" >/dev/null 2>&1; then report "no argument is a usage error" 1; else report "no argument is a usage error" 0; fi

exit "$fail"
