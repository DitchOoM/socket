#!/usr/bin/env bash
# Fails unless the quic-quiche-natives artifacts carry every native a published platform needs, each built
# for that platform's CPU, and quic's own JVM jar carries none.
#
# Each platform has its own artifact, quic-quiche-natives-<platform>. It must hold libquiche (the FFM backend
# on JDK 21+) and libquiche_jni (the JNI backend on JDK 17-20, which NativeLibLoader extracts beside libquiche), and it
# must bring udp-natives-<platform>, which holds libditchoom_qnet (the datagram engine's library, a library of its own
# that both backends load: QnetLibrary / FFM).
# Checking for the platform's directory alone is not enough: 4.19.0-4.21.0 shipped META-INF/native/macos-x64/
# holding only libquiche.dylib, so an Intel Mac on JDK 17 failed to load quiche at all, and a directory check
# passed. The architecture is checked too, because a shim built on an arm64 host without `-arch x86_64` is an
# arm64 binary under a macos-x64 name.
#
# The expected set mirrors `natives` in quic-quiche-natives/<platform>/gradle.properties and udp-natives/<platform>/
# gradle.properties. Windows ships one self-contained quiche_jni.dll that serves both backends, and no udp-natives
# artifact (it has no libditchoom_qnet: Windows runs the JDK stack).
#
# Usage: verify-quiche-jvm-natives.sh <Maven repository> <version>
set -euo pipefail

group="${1:?usage: $0 <Maven repository> <version>}/com/ditchoom"
version="${2:?usage: $0 <Maven repository> <version>}"

# platform  file  `file(1)` must report this architecture
expected="
linux-x64    libquiche.so             x86-64
linux-x64    libquiche_jni.so         x86-64
linux-x64    libditchoom_qnet.so      x86-64
linux-x64    libditchoom_tcpnat.so    x86-64
linux-arm64  libquiche.so             aarch64
linux-arm64  libquiche_jni.so         aarch64
linux-arm64  libditchoom_qnet.so      aarch64
linux-arm64  libditchoom_tcpnat.so    aarch64
macos-x64    libquiche.dylib          x86_64
macos-x64    libquiche_jni.dylib      x86_64
macos-x64    libditchoom_qnet.dylib   x86_64
macos-x64    libditchoom_tcpnat.dylib x86_64
macos-arm64  libquiche.dylib          arm64
macos-arm64  libquiche_jni.dylib      arm64
macos-arm64  libditchoom_qnet.dylib   arm64
macos-arm64  libditchoom_tcpnat.dylib arm64
windows-x64  quiche_jni.dll           x86-64
"

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
failed=0
bad() { echo "::error::$1"; failed=1; }

jar_of() { echo "$group/$1/$version/$1-$version.jar"; }

while read -r platform lib arch; do
  [ -n "$platform" ] || continue
  case "$lib" in
    libditchoom_qnet.*) artifact="udp-natives-$platform" ;;
    libditchoom_tcpnat.*) artifact="tcp-natives-$platform" ;;
    *) artifact="quic-quiche-natives-$platform" ;;
  esac
  jar="$(jar_of "$artifact")"
  [ -f "$jar" ] || { bad "missing $artifact: no $jar"; continue; }
  f="$work/$platform-$lib"
  unzip -p "$jar" "META-INF/native/$platform/$lib" > "$f" 2>/dev/null || true
  [ -s "$f" ] || { bad "$artifact: missing META-INF/native/$platform/$lib"; continue; }
  desc="$(file -b "$f")"
  case "$desc" in
    *"$arch"*) echo "ok: $artifact/$lib ($arch)" ;;
    *) bad "$artifact: META-INF/native/$platform/$lib is not built for $arch: $desc" ;;
  esac
done <<< "$expected"

# The one that brings every platform names each of them.
all="$group/quic-quiche-natives-all/$version/quic-quiche-natives-all-$version.pom"
for platform in $(awk 'NF {print $1}' <<< "$expected" | sort -u); do
  grep -q "<artifactId>quic-quiche-natives-$platform</artifactId>" "$all" 2>/dev/null ||
    bad "quic-quiche-natives-all does not bring quic-quiche-natives-$platform"
done

# The one that brings every platform's library names each of them, and each platform's quiche artifact brings its own.
udp_all="$group/udp-natives-all/$version/udp-natives-all-$version.pom"
for platform in $(awk '$2 ~ /^libditchoom_qnet/ {print $1}' <<< "$expected" | sort -u); do
  grep -q "<artifactId>udp-natives-$platform</artifactId>" "$udp_all" 2>/dev/null ||
    bad "udp-natives-all does not bring udp-natives-$platform"
  grep -q "<artifactId>udp-natives-$platform</artifactId>" "$group/quic-quiche-natives-$platform/$version/quic-quiche-natives-$platform-$version.pom" 2>/dev/null ||
    bad "quic-quiche-natives-$platform does not bring udp-natives-$platform"
done

# The one that brings every platform's TCP send-limit library names each of them.
tcp_all="$group/tcp-natives-all/$version/tcp-natives-all-$version.pom"
for platform in $(awk '$2 ~ /^libditchoom_tcpnat/ {print $1}' <<< "$expected" | sort -u); do
  grep -q "<artifactId>tcp-natives-$platform</artifactId>" "$tcp_all" 2>/dev/null ||
    bad "tcp-natives-all does not bring tcp-natives-$platform"
done

quic="$(jar_of quic-jvm)"
if [ ! -f "$quic" ]; then
  bad "no $quic"
elif unzip -Z1 "$quic" | grep '^META-INF/native/'; then
  bad "quic-jvm carries natives; they belong to the quic-quiche-natives artifacts"
fi

[ "$failed" = 0 ] || { echo "::error::the JVM natives of $version are not publishable (see above)"; exit 1; }
echo "all published quiche natives present, each in its platform's artifact and for its architecture"
