#!/usr/bin/env bash
# Tests for .github/scripts/verify-quiche-jvm-natives.sh: a complete set of artifacts passes, and each thing it
# exists to catch fails. The natives are 64-byte ELF, Mach-O and PE headers, which is all file(1) reads.
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
verify="$here/../verify-quiche-jvm-natives.sh"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

fail=0
report() { if [ "$2" = 0 ]; then echo "ok   $1"; else echo "FAIL $1"; cat "$work/out"; fail=1; fi; }

# repository <dir>: every artifact of version 1.0.0, as a release stages them.
repository() {
  rm -rf "$1"
  python3 -I - "$1" <<'PY'
import os, struct, sys, zipfile

repo = os.path.join(sys.argv[1], "com", "ditchoom")


def elf(machine):
    return b"\x7fELF\x02\x01\x01" + bytes(9) + struct.pack("<HHI", 3, machine, 1) + bytes(40)


def macho(cpu):
    return struct.pack("<IIIIIIII", 0xFEEDFACF, cpu, 0, 6, 0, 0, 0, 0)


pe = b"MZ" + bytes(58) + struct.pack("<I", 64) + b"PE\0\0" + struct.pack("<HHIIIHH", 0x8664, 0, 0, 0, 0, 240, 0x2022)
pe += struct.pack("<H", 0x20B) + bytes(238)
so = ["libquiche.so", "libquiche_jni.so"]
dylib = ["libquiche.dylib", "libquiche_jni.dylib"]
tcpnat = {"linux-x64": "libditchoom_tcpnat.so", "linux-arm64": "libditchoom_tcpnat.so",
          "macos-x64": "libditchoom_tcpnat.dylib", "macos-arm64": "libditchoom_tcpnat.dylib"}
qnet = {"linux-x64": "libditchoom_qnet.so", "linux-arm64": "libditchoom_qnet.so",
        "macos-x64": "libditchoom_qnet.dylib", "macos-arm64": "libditchoom_qnet.dylib"}
platforms = {
    "linux-x64": (elf(62), so),
    "linux-arm64": (elf(183), so),
    "macos-x64": (macho(0x01000007), dylib),
    "macos-arm64": (macho(0x0100000C), dylib),
    "windows-x64": (pe, ["quiche_jni.dll"]),
}


def path(artifact, extension):
    directory = os.path.join(repo, artifact, "1.0.0")
    os.makedirs(directory, exist_ok=True)
    return os.path.join(directory, "%s-1.0.0.%s" % (artifact, extension))


for platform, (binary, names) in platforms.items():
    with zipfile.ZipFile(path("quic-quiche-natives-" + platform, "jar"), "w") as jar:
        for name in names:
            jar.writestr("META-INF/native/%s/%s" % (platform, name), binary)
    with open(path("quic-quiche-natives-" + platform, "pom"), "w") as pom:
        if platform in qnet:
            pom.write("<artifactId>udp-natives-%s</artifactId>\n" % platform)
    if platform in qnet:
        with zipfile.ZipFile(path("udp-natives-" + platform, "jar"), "w") as jar:
            jar.writestr("META-INF/native/%s/%s" % (platform, qnet[platform]), binary)
    if platform in tcpnat:
        with zipfile.ZipFile(path("tcp-natives-" + platform, "jar"), "w") as jar:
            jar.writestr("META-INF/native/%s/%s" % (platform, tcpnat[platform]), binary)
with open(path("quic-quiche-natives-all", "pom"), "w") as pom:
    for platform in platforms:
        pom.write("<artifactId>quic-quiche-natives-%s</artifactId>\n" % platform)
with open(path("udp-natives-all", "pom"), "w") as pom:
    for platform in qnet:
        pom.write("<artifactId>udp-natives-%s</artifactId>\n" % platform)
with open(path("tcp-natives-all", "pom"), "w") as pom:
    for platform in tcpnat:
        pom.write("<artifactId>tcp-natives-%s</artifactId>\n" % platform)
with zipfile.ZipFile(path("quic-jvm", "jar"), "w") as jar:
    jar.writestr("com/ditchoom/quic/quiche/QuicheApi.class", b"x")
PY
}

group="$work/repo/com/ditchoom"
jar() { echo "$group/$1/1.0.0/$1-1.0.0.jar"; }
passes() { if bash "$verify" "$work/repo" 1.0.0 >"$work/out" 2>&1; then report "$1" 0; else report "$1" 1; fi; }
fails_with() { # fails_with <description> <text>
  if bash "$verify" "$work/repo" 1.0.0 >"$work/out" 2>&1; then report "$1 (passed, must fail)" 1; return; fi
  if grep -q -F -e "$2" "$work/out"; then report "$1" 0; else report "$1 (failed without saying '$2')" 1; fi
}

repository "$work/repo"
passes "a complete set passes"

rm -r "$group/quic-quiche-natives-macos-x64"
fails_with "a platform whose artifact was not published" "missing quic-quiche-natives-macos-x64"

repository "$work/repo"
zip -q -d "$(jar quic-quiche-natives-macos-x64)" META-INF/native/macos-x64/libquiche_jni.dylib
fails_with "an artifact without its JNI shim" "missing META-INF/native/macos-x64/libquiche_jni.dylib"

repository "$work/repo"
zip -q -d "$(jar udp-natives-linux-x64)" META-INF/native/linux-x64/libditchoom_qnet.so
fails_with "an artifact without libditchoom_qnet" "missing META-INF/native/linux-x64/libditchoom_qnet.so"

repository "$work/repo"
rm -r "$group/udp-natives-macos-arm64"
fails_with "a platform whose qnet artifact was not published" "missing udp-natives-macos-arm64"

repository "$work/repo"
: > "$group/quic-quiche-natives-linux-arm64/1.0.0/quic-quiche-natives-linux-arm64-1.0.0.pom"
fails_with "a quiche artifact that does not bring its qnet artifact" "quic-quiche-natives-linux-arm64 does not bring udp-natives-linux-arm64"

repository "$work/repo"
rm -r "$group/tcp-natives-macos-arm64"
fails_with "a platform whose tcp artifact was not published" "missing tcp-natives-macos-arm64"

repository "$work/repo"
zip -q -d "$(jar tcp-natives-linux-x64)" META-INF/native/linux-x64/libditchoom_tcpnat.so
fails_with "an artifact without libditchoom_tcpnat" "missing META-INF/native/linux-x64/libditchoom_tcpnat.so"

repository "$work/repo"
grep -v macos-x64 "$group/tcp-natives-all/1.0.0/tcp-natives-all-1.0.0.pom" > "$work/pom"
mv "$work/pom" "$group/tcp-natives-all/1.0.0/tcp-natives-all-1.0.0.pom"
fails_with "tcp-natives-all without a platform" "tcp-natives-all does not bring tcp-natives-macos-x64"

repository "$work/repo"
mkdir -p "$work/META-INF/native/macos-x64"
unzip -p "$(jar quic-quiche-natives-macos-arm64)" META-INF/native/macos-arm64/libquiche_jni.dylib \
  > "$work/META-INF/native/macos-x64/libquiche_jni.dylib"
(cd "$work" && zip -q "$(jar quic-quiche-natives-macos-x64)" META-INF/native/macos-x64/libquiche_jni.dylib)
fails_with "a library built for another CPU" "libquiche_jni.dylib is not built for x86_64"

repository "$work/repo"
grep -v windows "$group/quic-quiche-natives-all/1.0.0/quic-quiche-natives-all-1.0.0.pom" > "$work/pom"
mv "$work/pom" "$group/quic-quiche-natives-all/1.0.0/quic-quiche-natives-all-1.0.0.pom"
fails_with "-all without a platform" "does not bring quic-quiche-natives-windows-x64"

repository "$work/repo"
(cd "$work" && zip -q "$(jar quic-jvm)" META-INF/native/macos-x64/libquiche_jni.dylib)
fails_with "natives left in quic's own jar" "quic-jvm carries natives"

exit "$fail"
