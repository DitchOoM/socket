#!/bin/sh
# Runs the probe with the JDK at $1 (a JDK home) on the class path and then on the module path.
# Needs `./gradlew :java-probe:stageProbe` first (the jars, the compiled classes). $2 = the keystore (made here when absent).
# Exit 0 only when every check of both runs passes.
set -eu
here=$(cd "$(dirname "$0")" && pwd)
jdk=$1
out=$here/build/probe
keystore=${2:-$out/probe.p12}
[ -f "$keystore" ] || "$jdk/bin/keytool" -genkeypair -alias probe -keyalg RSA -keysize 2048 -validity 2 -dname "CN=localhost" \
  -ext "san=dns:localhost,ip:127.0.0.1" -keystore "$keystore" -storetype PKCS12 -storepass probess -keypass probess >/dev/null 2>&1
major=$("$jdk/bin/java" -XshowSettings:properties -version 2>&1 | sed -n 's/.*java.specification.version = //p')
# JDK 17 has no FFM: quiche runs through JNI, which reads direct-buffer addresses through the buffer library (java.nio must be opened to com.ditchoom.buffer, its Automatic-Module-Name since alpha10).
if [ "$major" -lt 21 ]; then
  cp_flags="--add-opens java.base/java.nio=ALL-UNNAMED"
  mp_flags="--add-opens java.base/java.nio=com.ditchoom.buffer"
else
  cp_flags="--enable-native-access=ALL-UNNAMED"
  # Every named module that calls a restricted method: the FFM tier of buffer, io-loop, network, udp and the quiche backend, and the JNI loaders.
  mp_flags="--enable-native-access=com.ditchoom.buffer,com.ditchoom.io.loop,com.ditchoom.network,com.ditchoom.udp,com.ditchoom.udp.natives,com.ditchoom.tcp,com.ditchoom.tcp.natives,com.ditchoom.quic.quiche"
fi
echo "== JDK $major, class path"
"$jdk/bin/java" $cp_flags -cp "$out/classes:$out/jars/*" -Dprobe.keystore="$keystore" probe.Slice
echo "== JDK $major, module path"
rm -rf "$out/modclasses"; mkdir -p "$out/modclasses"
# module-info.java is compiled here, against the module path, with the JDK being tested (javac --release 17 is the language level).
"$jdk/bin/javac" --release 17 --module-path "$out/jars" -d "$out/modclasses" $(find "$here/src/main/java" "$here/src/modapp" -name '*.java') 2>&1 | grep -v '^Note' || true
"$jdk/bin/java" $mp_flags --module-path "$out/jars:$out/modclasses" -Dprobe.keystore="$keystore" -m probe.app/probe.Slice
