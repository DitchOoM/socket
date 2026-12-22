#!/usr/bin/env bash
# A machine-wide, content-addressed cache of the quiche native libraries, so a fresh checkout (every gate-snapshot run
# is one) does not clone quiche and run cargo three times (production, simulation, diagnostic) to get bytes an earlier
# checkout already produced.
#
#   scripts/native-cache.sh key     <checkout>   print the key
#   scripts/native-cache.sh restore <checkout> [keyfile]   copy every cached unit that fits this key into the checkout;
#                                                           writes the key to keyfile
#   scripts/native-cache.sh save    <checkout> [keyfile]   add the checkout's finished units to the cache (merge, never
#                                                           overwrite) under the key in keyfile (taken BEFORE the build:
#                                                           the build writes generated files into folders the key reads)
#
# The key is a SHA-256 over
#   * .github/scripts/quiche-native-inputs.sh (the digest CI already keys its native caches on: the quiche pins, the
#     `quiche-native-inputs` regions of quic-quiche/build.gradle.kts, Cargo.lock, every native source file by path and
#     content, the boringssl plugin version),
#   * the toolchain that turns those inputs into bytes: rustc -vV and cargo -V of the cargo Gradle will find, the C
#     compiler (xcrun clang / cc), the Xcode and SDK version on macOS, the JDK that provides the JNI headers, the NDK
#     versions, the OS and CPU,
#   * this script's FORMAT string.
# A change to any of those moves the key; nothing else does. No toolchain answer is allowed to be empty: the script
# fails rather than hash less than it should (a stale hit is the failure this guards against).
#
# Layout: <cache>/<key>/units/<checkout-relative unit path>/ with a MANIFEST of every file's SHA-256 inside; a unit is
# one platform folder (quic-quiche/libs/quiche/macos-arm64, quic-quiche-sim/libs/quiche-sim/macos-arm64, ...). A restore
# verifies the manifest and copies through a temporary name, so a damaged or half-written unit is a miss, never a hit.
# Gradle's own markers (`.built-<quiche>-<patch digest>`) are a second guard: a restored unit whose marker does not name
# this build's quiche version and patch digest is rebuilt by the task as before.
# The cache holds the newest GATE_NATIVE_CACHE_KEEP (default 4) keys; older ones are removed by `save`.
# Location: ${GATE_NATIVE_CACHE_DIR:-$HOME/.cache/socket-native-cache}.
set -uo pipefail

FORMAT="native-cache-v1"
cache="${GATE_NATIVE_CACHE_DIR:-$HOME/.cache/socket-native-cache}"
keep="${GATE_NATIVE_CACHE_KEEP:-4}"

die() { echo "native-cache: $*" >&2; exit 2; }
sha() { if command -v sha256sum >/dev/null 2>&1; then sha256sum; else shasum -a 256; fi; }

# Parent folders whose immediate sub-folders are units.
unit_parents() {
  printf '%s\n' quic-quiche/libs/quiche quic-quiche-sim/libs/quiche-sim quic-quiche-diag/libs/quiche-diag \
    quic-quiche/src/androidMain/jniLibs
}

cmd_out() { # <what> <command...>: stdout of the command, fatal when it fails or prints nothing
  local what="$1"; shift
  local out
  out="$("$@" 2>&1)" || die "toolchain answer unavailable: $what ($*)"
  [ -n "$out" ] || die "toolchain answer empty: $what"
  printf '%s\n' "$out"
}

toolchain() {
  # The cargo Gradle uses: rustup's, else the first on PATH (quic-quiche/build.gradle.kts rustToolchain).
  local rustc cargo
  if command -v rustup >/dev/null 2>&1 && rustc="$(rustup which rustc 2>/dev/null)" && [ -x "$rustc" ]; then
    cargo="$(dirname "$rustc")/cargo"
  else
    rustc="$(command -v rustc)" || die "rustc not found"
    cargo="$(command -v cargo)" || die "cargo not found"
  fi
  echo "format $FORMAT"
  echo "uname $(uname -sm)"
  cmd_out rustc "$rustc" -vV
  cmd_out cargo "$cargo" -V
  case "$(uname -s)" in
    Darwin)
      cmd_out xcodebuild xcodebuild -version
      cmd_out clang xcrun clang --version
      cmd_out sdk xcrun --sdk macosx --show-sdk-version
      if xcrun --sdk iphoneos --show-sdk-version >/dev/null 2>&1; then cmd_out iossdk xcrun --sdk iphoneos --show-sdk-version; fi
      ;;
    *)
      cmd_out cc "${CC:-cc}" --version
      ;;
  esac
  local jh="${JAVA_HOME:-}"
  if [ -n "$jh" ] && [ -f "$jh/release" ]; then echo "java $(grep -E '^(JAVA_VERSION|IMPLEMENTOR|IMPLEMENTOR_VERSION)=' "$jh/release" | tr '\n' ' ')"
  else cmd_out java java -version; fi
  local sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
  if [ -n "$sdk" ] && [ -d "$sdk/ndk" ]; then echo "ndk $(ls "$sdk/ndk" | LC_ALL=C sort | tr '\n' ' ')"; else echo "ndk none"; fi
}

compute_key() { # <checkout>
  local co="$1" inputs
  [ -x "$co/.github/scripts/quiche-native-inputs.sh" ] || return 3 # a repo without quiche: nothing to cache
  inputs="$("$co/.github/scripts/quiche-native-inputs.sh")" || die "quiche-native-inputs.sh failed in $co"
  [ -n "$inputs" ] || die "quiche-native-inputs.sh printed nothing"
  local tc
  tc="$(toolchain)" || exit $?
  { printf 'inputs %s\n' "$inputs"; printf '%s\n' "$tc"; } | sha | cut -c1-32
}

manifest() { # <dir>: sha256 of every file but the manifest itself, sorted by path
  (cd "$1" && find . -type f ! -name MANIFEST.sha256 | LC_ALL=C sort | while IFS= read -r f; do printf '%s  %s\n' "$(sha <"$f" | cut -d' ' -f1)" "$f"; done)
}

copy_tree() { # <from> <to>
  if [ "$(uname -s)" = Darwin ]; then cp -cR "$1" "$2" 2>/dev/null || cp -R "$1" "$2"; else cp -R --reflink=auto "$1" "$2" 2>/dev/null || cp -R "$1" "$2"; fi
}

cmd="${1:-}"; co="${2:-}"; keyfile="${3:-}"
[ -n "$cmd" ] && [ -d "$co" ] || die "usage: native-cache.sh key|restore|save <checkout>"
co="$(cd "$co" && pwd -P)"

if [ "$cmd" = save ] && [ -n "$keyfile" ]; then
  [ -s "$keyfile" ] || { echo "native-cache: no key was taken before the build, nothing saved"; exit 0; }
  key="$(cat "$keyfile")"; rc=0
else key="$(compute_key "$co")"; rc=$?; fi
case "$key" in *[!0-9a-f]*) key="" ;; esac
if [ "$rc" -eq 3 ]; then [ "$cmd" = key ] && exit 3; exit 0; fi # no quiche here: nothing to cache
if [ "$rc" -ne 0 ] || [ -z "$key" ]; then
  [ "$cmd" = key ] && exit 2
  echo "native-cache: no key, cache off for this run (see the message above)" >&2
  exit 0
fi
dir="$cache/$key"
[ "$cmd" = restore ] && [ -n "$keyfile" ] && echo "$key" >"$keyfile"

case "$cmd" in
  key) echo "$key" ;;
  restore)
    [ -d "$dir/units" ] || { echo "native-cache: miss (key $key)"; exit 0; }
    touch "$dir" 2>/dev/null
    hit=0 bad=0
    while IFS= read -r parent; do
      [ -d "$dir/units/$parent" ] || continue
      for u in "$dir/units/$parent"/*/; do
        [ -d "$u" ] || continue
        u="${u%/}"; rel="${u#"$dir/units/"}"
        [ -e "$co/$rel" ] && continue # the checkout already has it (tracked file or an earlier restore)
        if [ "$(manifest "$u" | sha)" != "$(sha <"$u/MANIFEST.sha256")" ]; then echo "native-cache: unit $rel fails its manifest, ignored"; bad=$((bad + 1)); continue; fi
        tmp="$co/$rel.restoring.$$"
        mkdir -p "$(dirname "$co/$rel")"
        if copy_tree "$u" "$tmp" && rm -f "$tmp/MANIFEST.sha256" && mv "$tmp" "$co/$rel"; then hit=$((hit + 1)); else rm -rf "$tmp"; bad=$((bad + 1)); fi
      done
    done < <(unit_parents)
    echo "native-cache: key $key restored $hit unit(s), $bad rejected"
    ;;
  save)
    saved=0
    while IFS= read -r parent; do
      [ -d "$co/$parent" ] || continue
      for u in "$co/$parent"/*/; do
        [ -d "$u" ] || continue
        u="${u%/}"; rel="${u#"$co/"}"
        # A unit is saved only when a marker says a build finished in it.
        find "$u" -maxdepth 2 \( -name '.built-*' -o -name '.jni-built-*' \) | grep -q . || continue
        dest="$dir/units/$rel"
        mkdir -p "$(dirname "$dest")"
        tmp="$dest.new.$$"
        rm -rf "$tmp"
        if [ -d "$dest" ]; then copy_tree "$dest" "$tmp" || { rm -rf "$tmp"; continue; }; rm -f "$tmp/MANIFEST.sha256"; else mkdir -p "$tmp"; fi
        # Merge: files the cached unit already has are kept (both builds are valid; a marker stays with its binary).
        (cd "$u" && find . -type f | while IFS= read -r f; do
          [ -e "$tmp/$f" ] || { mkdir -p "$tmp/$(dirname "$f")"; cp -p "$f" "$tmp/$f"; }
        done)
        manifest "$tmp" >"$tmp/MANIFEST.sha256"
        old="$dest.old.$$"
        [ -d "$dest" ] && mv "$dest" "$old"
        if mv "$tmp" "$dest"; then rm -rf "$old"; saved=$((saved + 1)); else [ -d "$old" ] && mv "$old" "$dest"; rm -rf "$tmp"; fi
      done
    done < <(unit_parents)
    if [ "$saved" -gt 0 ]; then
      { echo "format $FORMAT"; toolchain; } >"$dir/toolchain.txt" 2>/dev/null
      echo "$key" >"$dir/KEY"
    fi
    # Keep the newest $keep keys.
    n=0
    for k in $(ls -t "$cache" 2>/dev/null); do
      [ -d "$cache/$k/units" ] || continue
      n=$((n + 1))
      [ "$n" -gt "$keep" ] && rm -rf "${cache:?}/$k"
    done
    echo "native-cache: key $key saved $saved unit(s)"
    ;;
  *) die "unknown command $cmd" ;;
esac
