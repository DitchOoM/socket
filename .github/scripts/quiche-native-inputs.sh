#!/usr/bin/env bash
# Prints one digest of everything that decides what a quiche native binary contains. Every CI cache of a
# quiche native (Linux, Android, Apple) keys on it, so the key moves when an input moves and at no other
# time. Two scopes:
#   (default) every input below: libquiche and the JNI shim built beside it. The Android cache keys on this,
#             because one Gradle task builds both there. libditchoom_qnet is not among them: it is :udp-natives', with
#             its own sources and tasks and its own artifact, so a QUIC-only change never moves it and a qnet change
#             never rebuilds quiche.
#   --lib     libquiche alone: the pins, the regions, the patches, the header, the plugin (and rustc with --rust), NOT
#             the shim / qnet / cinterop sources. The Linux, Apple and simulation caches key on this and
#             never carry a shim across runs: every restore of them runs quiche-cache-scrub-shims.sh, so
#             the shim is linked from this checkout's sources each run (seconds) and a shim-only commit
#             reuses the cached libquiche (minutes).
# The inputs:
#   * the quiche, quicheSha256 and quicheBoringCrate pins in gradle/libs.versions.toml (not the rest of
#     the catalog, which changes with every dependency bump)
#   * the `region quiche-native-inputs` regions of quic-quiche/build.gradle.kts: the patch wiring, the cargo /
#     NDK / clang invocations, the JNI shim build, the BoringSSL bundle pin.
#   * the quiche source patches: quic-quiche/patches/series and every `.patch` file under quic-quiche/patches/ (found
#     by glob, sorted by path, path included in the hash; the README and tools/ beside them are not inputs). The
#     Gradle build embeds a digest of the same regions and patches in each `.built-` marker, so a key hit always
#     carries a marker that matches.
#   * quic-quiche/cargo/Cargo.lock, the locked Rust crates of every quiche build (both scopes)
#   * EVERY file under the native source directories (--lib: only libs/quiche/include), found by glob, sorted by path, path included in the
#     hash: quic-quiche/src/jni (the quiche JNI shim's C sources),
#     quic-quiche/src/nativeInterop (cinterop .def files and headers; qnet is compiled once, into :udp's klib, and is not hashed here),
#     quic-quiche/src/qnetMain (the qnet Kotlin/Native binding),
#     quic-quiche/libs/quiche/include (the quiche C header the shims compile against) and
#     quic-quiche-sim/src/jni (the simulation library's entropy pin). A new
#     source file moves the key without anyone listing it here. Add a directory to NATIVE_DIRS when a
#     native build starts reading from a new one.
#   * the boringssl provision plugin version in settings.gradle.kts
#   * the Rust version pinned in rust-toolchain.toml (both scopes): a compiler update produces new bytes from the same sources, so a
#     version bump moves every key. The builds refuse any other rustc, so the pin is what the binary was built with.
#   * native-toolchains.properties (the Android NDK and the Xcode CI builds with) and gradle/native-toolchains.gradle.kts, which resolves them
#     (both scopes): a different NDK or Xcode produces other bytes from the same sources.
#   * with --rust, additionally the installed `rustc --version` (kept for callers that want the full string, e.g. the commit hash).
# A stale hit is the failure this guards against, so the script fails rather than hash less than it should:
# a missing input, or build.gradle.kts without exactly two balanced regions, exits non-zero.
#
# Usage: quiche-native-inputs.sh [--lib] [--rust]
# Prints the digest on stdout, and `digest=<digest>` to $GITHUB_OUTPUT when that is set.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "${QUICHE_NATIVE_INPUTS_ROOT:-$root}"

with_rust=false
scope=all
for arg in "$@"; do
  case "$arg" in
    --rust) with_rust=true ;;
    --lib) scope=lib ;;
    *) echo "unknown argument: $arg" >&2; exit 2 ;;
  esac
done

build=quic-quiche/build.gradle.kts
case "$scope" in
  all) NATIVE_DIRS=(quic-quiche/cargo quic-quiche/src/jni quic-quiche/src/nativeInterop quic-quiche/src/qnetMain quic-quiche/libs/quiche/include quic-quiche-sim/src/jni) ;;
  lib) NATIVE_DIRS=(quic-quiche/cargo quic-quiche/libs/quiche/include) ;;
esac
for f in gradle/libs.versions.toml "$build" settings.gradle.kts rust-toolchain.toml native-toolchains.properties gradle/native-toolchains.gradle.kts; do
  [ -f "$f" ] || { echo "quiche-native-inputs: missing input $f" >&2; exit 1; }
done
for d in "${NATIVE_DIRS[@]}"; do
  [ -d "$d" ] || { echo "quiche-native-inputs: missing input directory $d" >&2; exit 1; }
done
native_files="$(find "${NATIVE_DIRS[@]}" -type f | LC_ALL=C sort)"
[ -n "$native_files" ] || { echo "quiche-native-inputs: no native source files found" >&2; exit 1; }
[ -f quic-quiche/patches/series ] || { echo "quiche-native-inputs: missing input quic-quiche/patches/series" >&2; exit 1; }
patch_files="$(find quic-quiche/patches -type f \( -name series -o -name '*.patch' \) | LC_ALL=C sort)"
[ "$(printf '%s\n' "$patch_files" | grep -c '\.patch$')" -gt 0 ] || { echo "quiche-native-inputs: no quiche patch files found" >&2; exit 1; }

regions="$(awk '
  { t = $0; gsub(/^[ \t]+|[ \t]+$/, "", t) }
  t == "// region quiche-native-inputs"    { if (r) bad = 1; r = 1; n++; next }
  t == "// endregion quiche-native-inputs" { if (!r) bad = 1; r = 0; next }
  r { print }
  END { if (bad || r || n != 2) { print "quiche-native-inputs: " FILENAME " needs exactly 2 balanced quiche-native-inputs regions, found " n+0 > "/dev/stderr"; exit 1 } }
' "$build")"

pins="$(grep -E '^(quiche|quicheSha256|quicheBoringCrate)[[:space:]]*=' gradle/libs.versions.toml)"
[ "$(printf '%s\n' "$pins" | wc -l | tr -d ' ')" = 3 ] || { echo "quiche-native-inputs: expected 3 quiche pins in gradle/libs.versions.toml" >&2; exit 1; }
plugin="$(grep -F 'boringsslPluginVersion' settings.gradle.kts)"
[ -n "$plugin" ] || { echo "quiche-native-inputs: no boringsslPluginVersion in settings.gradle.kts" >&2; exit 1; }
pinned_rust="$(sed -n 's/^[[:space:]]*channel[[:space:]]*=[[:space:]]*"\([^"]*\)".*/\1/p' rust-toolchain.toml)"
[ -n "$pinned_rust" ] || { echo "quiche-native-inputs: rust-toolchain.toml has no channel" >&2; exit 1; }
rust=""
if [ "$with_rust" = true ]; then
  rust="$(rustc --version)"
fi

sha() { if command -v sha256sum >/dev/null; then sha256sum; else shasum -a 256; fi; }
digest="$(
  {
    printf 'pins\n%s\n' "$pins"
    printf 'plugin\n%s\n' "$plugin"
    printf 'regions\n%s\n' "$regions"
    while IFS= read -r f; do
      printf 'patch %s %s\n' "$f" "$(sha <"$f" | cut -d' ' -f1)"
    done <<<"$patch_files"
    printf 'rust-pin\n%s\n' "$pinned_rust"
    printf 'toolchains %s %s\n' "$(sha <native-toolchains.properties | cut -d' ' -f1)" "$(sha <gradle/native-toolchains.gradle.kts | cut -d' ' -f1)"
    printf 'rust\n%s\n' "$rust"
    # Only the lib scope is named, so the full digest (and the Android key built on it) is unchanged.
    if [ "$scope" = lib ]; then printf 'scope\nlib\n'; fi
    while IFS= read -r f; do
      printf 'file %s %s\n' "$f" "$(sha <"$f" | cut -d' ' -f1)"
    done <<<"$native_files"
  } | sha | cut -c1-16
)"
echo "$digest"
if [ -n "${GITHUB_OUTPUT:-}" ]; then echo "digest=$digest" >> "$GITHUB_OUTPUT"; fi
