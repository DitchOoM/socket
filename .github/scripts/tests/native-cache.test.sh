#!/usr/bin/env bash
#
# Tests for scripts/native-cache.sh: the key moves with every input of a quiche native (a native source file, Cargo.lock,
# a quiche pin, a quiche-native-inputs region, rustc, cargo, the JDK) and with nothing else; a restore of one key never
# serves another key's bytes; a corrupted unit is rejected; save merges and never overwrites; a unit without a build
# marker is not saved. Uses a copy of the real input files, so a rename of one of them fails here.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
repo="$(cd "$here/../../.." && pwd)"
script="$repo/scripts/native-cache.sh"
tmp="$(cd "$(mktemp -d)" && pwd -P)"
trap 'rm -rf "$tmp"' EXIT
pass=0 fail=0
check() { if [ "$2" -eq 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; fail=$((fail + 1)); fi; }

mkdir -p "$tmp/nojava"; printf '#!/bin/sh\nexit 0\n' >"$tmp/nojava/java"; chmod +x "$tmp/nojava/java"
# Tool shims first on PATH: rustup cannot answer, so the script falls back to the rustc/cargo found on PATH.
bin="$tmp/bin"; mkdir -p "$bin"
printf '#!/bin/sh\nexit 1\n' >"$bin/rustup"
printf '#!/bin/sh\n[ -n "${FAKE_SILENT:-}" ] && exit 0\necho "rustc ${FAKE_RUSTC:-1.0.0}"\n' >"$bin/rustc"
printf '#!/bin/sh\necho "cargo ${FAKE_CARGO:-1.0.0}"\n' >"$bin/cargo"
chmod +x "$bin"/*
export PATH="$bin:$PATH"
jdk="$tmp/jdk"; mkdir -p "$jdk"; printf 'JAVA_VERSION="25"\nIMPLEMENTOR="X"\n' >"$jdk/release"
export JAVA_HOME="$jdk" GATE_NATIVE_CACHE_DIR="$tmp/cache"

mkco() { # <dir>: the files quiche-native-inputs.sh reads, from the real tree
  mkdir -p "$1"
  (cd "$repo" && git ls-files .github/scripts/quiche-native-inputs.sh gradle/libs.versions.toml quic-quiche/build.gradle.kts settings.gradle.kts rust-toolchain.toml native-toolchains.properties gradle/native-toolchains.gradle.kts \
      quic-quiche/cargo quic-quiche/src/jni quic-quiche/src/nativeInterop quic-quiche/src/qnetMain quic-quiche/libs/quiche/include quic-quiche-sim/src/jni quic-quiche/patches \
    | tar -cf - -T -) | tar -xf - -C "$1"
}
key() { "$script" key "$1" 2>/dev/null; }

a="$tmp/a"; mkco "$a"
k0="$(key "$a")"
check "key is a 32-hex digest" "$([ "${#k0}" -eq 32 ] && echo 0 || echo 1)"
check "key is stable" "$([ "$(key "$a")" = "$k0" ] && echo 0 || echo 1)"
b="$tmp/other/place/b"; mkco "$b"
check "key does not depend on the checkout path" "$([ "$(key "$b")" = "$k0" ] && echo 0 || echo 1)"

moves() { # <name> <relative file> <sed expression>
  local c="$tmp/c-$RANDOM"; mkco "$c"
  sed -i.bak "$3" "$c/$2" && rm -f "$c/$2.bak"
  if cmp -s "$c/$2" "$a/$2"; then check "$1 (edit applied)" 1; return; fi
  check "$1 moves the key" "$([ "$(key "$c")" != "$k0" ] && [ -n "$(key "$c")" ] && echo 0 || echo 1)"
}
jni="$(cd "$a" && ls quic-quiche/src/jni/*.c | head -1)"
moves "a JNI shim source line" "$jni" '1s/^/\/\* x \*\/ /'
moves "Cargo.lock" quic-quiche/cargo/Cargo.lock '1s/$/ /'
moves "the quiche pin" gradle/libs.versions.toml '/^quiche[[:space:]]*=/s/"\([^"]*\)"/"\1.1"/'
moves "the quiche sha pin" gradle/libs.versions.toml '/^quicheSha256[[:space:]]*=/s/"\(.\)/"0\1/'
moves "a native-inputs region" quic-quiche/build.gradle.kts '/\/\/ region quiche-native-inputs/{n;s/$/ /;}'
moves "a quiche patch" "quic-quiche/patches/$(grep -v '^#' "$a/quic-quiche/patches/series" | head -1 | cut -d' ' -f1)" '$s/$/ /'
moves "the boringssl plugin version" settings.gradle.kts '/boringsslPluginVersion/s/$/ /'
moves "the quiche header" quic-quiche/libs/quiche/include/quiche.h '1s/$/ /'

noop="$tmp/noop"; mkco "$noop"; echo "unrelated" >"$noop/README.md"; mkdir -p "$noop/tcp/src"; echo "x" >"$noop/tcp/src/A.kt"
check "an unrelated file does not move the key" "$([ "$(key "$noop")" = "$k0" ] && echo 0 || echo 1)"
moves "the Rust pin (rust-toolchain.toml)" rust-toolchain.toml 's/channel = "\([^"]*\)"/channel = "\1.1"/'
check "the key does not ask the machine's rustc" "$([ "$(FAKE_RUSTC=2.0.0 key "$a")" = "$k0" ] && [ "$(FAKE_CARGO=2.0.0 key "$a")" = "$k0" ] && echo 0 || echo 1)"
printf 'JAVA_VERSION="26"\n' >"$tmp/jdk2.release"; mkdir -p "$tmp/jdk2"; mv "$tmp/jdk2.release" "$tmp/jdk2/release"
check "the JDK moves the key" "$([ "$(JAVA_HOME="$tmp/jdk2" key "$a")" != "$k0" ] && echo 0 || echo 1)"
JAVA_HOME="" PATH="$tmp/nojava:$PATH" "$script" key "$a" >/dev/null 2>&1; rc=$?
check "a toolchain that cannot answer yields no key, not a short one" "$([ "$rc" -ne 0 ] && echo 0 || echo 1)"

unit() { # <checkout> <content tag>
  local u="$1/quic-quiche/libs/quiche/macos-arm64/lib"; mkdir -p "$u"
  echo "marker" >"$u/.built-0.0-test"; echo "lib $2" >"$u/libquiche.a"
}
unit "$a" one
"$script" save "$a" >/dev/null 2>&1
check "save stores the unit" "$([ -f "$tmp/cache/$k0/units/quic-quiche/libs/quiche/macos-arm64/lib/libquiche.a" ] && echo 0 || echo 1)"

r="$tmp/r"; mkco "$r"
"$script" restore "$r" >/dev/null 2>&1
check "restore into a fresh checkout gives the same bytes" "$(cmp -s "$a/quic-quiche/libs/quiche/macos-arm64/lib/libquiche.a" "$r/quic-quiche/libs/quiche/macos-arm64/lib/libquiche.a" && [ -f "$r/quic-quiche/libs/quiche/macos-arm64/lib/.built-0.0-test" ] && [ ! -e "$r/quic-quiche/libs/quiche/macos-arm64/MANIFEST.sha256" ] && echo 0 || echo 1)"

d="$tmp/d"; mkco "$d"; sed -i.bak '1s/$/ /' "$d/quic-quiche/cargo/Cargo.lock"; rm -f "$d/quic-quiche/cargo/Cargo.lock.bak"
"$script" restore "$d" >/dev/null 2>&1
check "a checkout with one changed input gets nothing" "$([ ! -e "$d/quic-quiche/libs/quiche/macos-arm64" ] && echo 0 || echo 1)"
e="$tmp/e"; mkco "$e"; sed -i.bak 's/channel = "\([^"]*\)"/channel = "\1.1"/' "$e/rust-toolchain.toml"; rm -f "$e/rust-toolchain.toml.bak"; "$script" restore "$e" >/dev/null 2>&1
check "a changed compiler gets nothing" "$([ ! -e "$e/quic-quiche/libs/quiche/macos-arm64" ] && echo 0 || echo 1)"

# Corruption: flip a byte in the cached binary.
echo "tampered" >>"$tmp/cache/$k0/units/quic-quiche/libs/quiche/macos-arm64/lib/libquiche.a"
f="$tmp/f"; mkco "$f"; out="$("$script" restore "$f" 2>&1)"
check "a unit that fails its manifest is rejected" "$([ ! -e "$f/quic-quiche/libs/quiche/macos-arm64" ] && printf '%s' "$out" | grep -q 'fails its manifest' && echo 0 || echo 1)"
rm -rf "$tmp/cache/$k0/units/quic-quiche/libs/quiche/macos-arm64"

# Merge: a second checkout adds a file and its different libquiche.a does not replace the first.
unit "$a" one; "$script" save "$a" >/dev/null 2>&1
g="$tmp/g"; mkco "$g"; unit "$g" two; echo "shim" >"$g/quic-quiche/libs/quiche/macos-arm64/lib/libquiche_jni.dylib"; echo m >"$g/quic-quiche/libs/quiche/macos-arm64/lib/.jni-built-0.0"
"$script" save "$g" >/dev/null 2>&1
h="$tmp/h"; mkco "$h"; "$script" restore "$h" >/dev/null 2>&1
check "save merges: the shim is added, the first libquiche.a is kept" "$([ -f "$h/quic-quiche/libs/quiche/macos-arm64/lib/libquiche_jni.dylib" ] && grep -q 'lib one' "$h/quic-quiche/libs/quiche/macos-arm64/lib/libquiche.a" && echo 0 || echo 1)"

# A unit with no build marker is a half-built folder: not saved.
rm -rf "$tmp/cache"; i="$tmp/i"; mkco "$i"; mkdir -p "$i/quic-quiche/libs/quiche/ios-arm64/lib"; echo x >"$i/quic-quiche/libs/quiche/ios-arm64/lib/libquiche.a"
"$script" save "$i" >/dev/null 2>&1
check "a unit without a marker is not saved" "$([ ! -e "$tmp/cache/$k0/units" ] && echo 0 || echo 1)"

# The build writes generated files into folders the key reads: save under the key taken before the build.
rm -rf "$tmp/cache"; j="$tmp/j"; mkco "$j"
"$script" restore "$j" "$tmp/j.key" >/dev/null 2>&1; unit "$j" built
echo "generated" >"$j/quic-quiche/libs/quiche/include/generated.h"
check "a generated file in an input folder moves the key" "$([ "$(key "$j")" != "$k0" ] && echo 0 || echo 1)"
"$script" save "$j" "$tmp/j.key" >/dev/null 2>&1
check "save under the key taken before the build" "$([ "$(cat "$tmp/j.key")" = "$k0" ] && [ -f "$tmp/cache/$k0/units/quic-quiche/libs/quiche/macos-arm64/lib/libquiche.a" ] && echo 0 || echo 1)"
rm -f "$tmp/j.key"; rm -rf "$tmp/cache"; "$script" save "$j" "$tmp/j.key" >/dev/null 2>&1
check "save without a key file content saves nothing" "$([ ! -d "$tmp/cache" ] && echo 0 || echo 1)"

# A checkout with no quiche (buffer, mqtt): nothing happens, exit 0.
n="$tmp/n"; mkdir -p "$n"; "$script" restore "$n" >/dev/null 2>&1; check "a repo without quiche is left alone" "$?"

echo "$pass passed, $fail failed"
[ "$fail" -eq 0 ]
