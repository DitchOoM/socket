#!/usr/bin/env bash
# Runs on the Windows host's WSL side (sent over ssh by lane-windows.sh): cross-builds, with MinGW, the two files
# review.yaml's build-windows takes from build-linux.yaml's natives job, from the commit's source archive:
#   <out>/quiche_jni.dll          the test variant (-DQJ_ABORT_REPORTER), as the quiche-windows-test-natives artifact
#   <out>/win-rwlock-selftest/    wrapped.exe + control.exe, as the win-rwlock-selftest artifact
# The cargo and link steps are the ones in build-linux.yaml ("Windows x64 JNI"): keep them in step with it.
#
#   win-natives.sh <source archive .tgz> <out dir>
set -euo pipefail

archive=${1:?source archive}
out=${2:?out dir}
base=$HOME/ditchoom-gate
wt=$base/natives-wt
export PATH="$HOME/.cargo/bin:$PATH"
export JAVA_HOME=${JAVA_HOME:-/usr/lib/jvm/java-21-openjdk-amd64}

mkdir -p "$wt" "$out"
tmp=$(mktemp -d "$base/natives-tmp.XXXXXX")
trap 'rm -rf "$tmp"' EXIT
tar xzf "$archive" -C "$tmp"
# Our own warm checkout: source files follow the commit, build outputs and Gradle state stay.
rsync -a --delete --exclude='build/' --exclude='/.gradle/' --exclude='/.kotlin/' "$tmp/" "$wt/"
cd "$wt"

# The patched quiche source, stamped with this commit's patch digest (build-linux.yaml: gradle_required prepareQuicheSource).
./gradlew :quic-quiche:prepareQuicheSource -PlinuxTargets=false --no-configuration-cache --max-workers="${GATE_MAX_WORKERS:-8}" --console=plain
rec=quic-quiche/build/quiche-source.properties
QUICHE_DIR=$(sed -n 's/^dir=//p' "$rec")
QUICHE_DIGEST=$(sed -n 's/^digest=//p' "$rec")
if [ -z "$QUICHE_DIGEST" ] || [ "$(cat "$QUICHE_DIR/.socket-patch-digest" 2>/dev/null)" != "$QUICHE_DIGEST" ]; then
  echo "unprepared quiche source: $QUICHE_DIR is not stamped with this commit's patch digest" >&2
  exit 1
fi

JNI_SRC="$wt/quic-quiche/src/jni/quiche_jni.c"
QUICHE_H="$wt/quic-quiche/libs/quiche/include"

link_windows_dll() { # <libquiche.a> <out dll> [extra cflags]
  local lib=$1 dll=$2
  shift 2
  mkdir -p "${dll%/*}"
  x86_64-w64-mingw32-gcc -shared -Wall \
    -static-libgcc -static-libstdc++ \
    -Wl,--export-all-symbols \
    "$(.github/scripts/win-rwlock-selftest.sh flags)" \
    "$@" -o "$dll" "$JNI_SRC" \
    -I"${JAVA_HOME}/include" -I"${JAVA_HOME}/include/linux" \
    -I"$QUICHE_H" \
    -Wl,--whole-archive "$lib" -Wl,--no-whole-archive \
    -lws2_32 -lcrypt32 -lntdll -luserenv -lbcrypt -lsynchronization -lm \
    -Wl,-Bstatic -lstdc++ -lpthread -Wl,-Bdynamic
  x86_64-w64-mingw32-strip --strip-all "$dll"
  python3 -I .github/scripts/check-native-exports.py --library "$dll" \
    --carries jni-quiche,ffm-quiche --tool x86_64-w64-mingw32-objdump
}

# boring-sys' bindgen runs libclang against the MinGW sysroot, whose malloc.h includes <mm_malloc.h>, a header only clang's own
# resource directory carries; libclang here does not find that directory by itself, so it is named. (Skipped when set.)
if [ -z "${BINDGEN_EXTRA_CLANG_ARGS_x86_64_pc_windows_gnu:-}" ]; then
  clang_inc=$(dirname "$(ls /usr/lib/llvm-*/lib/clang/*/include/mm_malloc.h 2>/dev/null | sort | tail -1)")
  [ "$clang_inc" = . ] || export BINDGEN_EXTRA_CLANG_ARGS_x86_64_pc_windows_gnu="-I$clang_inc"
fi
# The cargo profile every quiche native build takes (quic-quiche/build.gradle.kts `quicheCargoProfile`): fat LTO over the Rust
# crates and panic=abort. Features are the shipped set: no qlog (the shipped library has none; a stub keeps the symbol).
CARGO_PROFILE_RELEASE_LTO=fat CARGO_PROFILE_RELEASE_PANIC=abort \
CARGO_TARGET_X86_64_PC_WINDOWS_GNU_LINKER=x86_64-w64-mingw32-gcc \
  cargo build --release --package quiche \
  --target x86_64-pc-windows-gnu --no-default-features \
  --features ffi,boringssl-boring-crate \
  --manifest-path "$QUICHE_DIR/Cargo.toml"
lib=$(find "$QUICHE_DIR/target/x86_64-pc-windows-gnu/release" -name libquiche.a | head -1)
[ -n "$lib" ] || { echo "no libquiche.a under $QUICHE_DIR/target/x86_64-pc-windows-gnu/release" >&2; exit 1; }

rm -f "$out/quiche_jni.dll"
link_windows_dll "$lib" "$out/quiche_jni.dll" -DQJ_ABORT_REPORTER
.github/scripts/assert-windows-abort-reporter.sh present "$out/quiche_jni.dll"
.github/scripts/win-rwlock-selftest.sh build "$out/win-rwlock-selftest"
echo "windows natives ready: $(du -h "$out/quiche_jni.dll" | cut -f1) quiche_jni.dll"
