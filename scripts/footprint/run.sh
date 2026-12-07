#!/usr/bin/env bash
# Footprint rig: what a minimal consumer of the PUBLISHED artifacts costs after shrinking.
#
#   scripts/footprint/run.sh OUTDIR [SOCKET_VERSION]            all probes, all targets
#   PROBES="tcp http" TARGETS="android js" scripts/footprint/run.sh OUTDIR 5.0.0-alpha05
#
# Probes (one tiny app each, src/<probe> in app/ and kmp/): base (empty), coro (kotlinx-coroutines only), tcp
# (ClientSocket connect + write + read), http (an HTTP/1.1 GET through com.ditchoom:http on a socket transport),
# quic (socket-quic-default), h3 (socket-http3 request). Each is measured as:
#   android  R8 + resource-shrunk release APK (arm64-v8a, minSdk 28): dex bytes, class count, method refs, .so, APK bytes
#   ios      iosArm64 release framework: framework bytes, stripped bytes, __TEXT bytes     (macOS host only)
#   js       Kotlin/JS production bundle (Node): bytes and gzip -9
# Artifacts come from Maven Central (resolved by version), so the numbers are the published ones. Needs JDK 21+
# (JAVA_HOME), ANDROID_HOME for android, Xcode for ios. Results: OUTDIR/results.txt, one `target|probe|k=v|...` line each.
# Size of one probe = its row minus the `base` row (coroutines alone is the `coro` row). Run on an idle machine; the
# numbers are deterministic, so one round is enough, but a Gradle build competes for cores with anything else running.
set -uo pipefail
here=$(cd "$(dirname "$0")" && pwd)
out=${1:?usage: run.sh OUTDIR [SOCKET_VERSION]}; mkdir -p "$out"; out=$(cd "$out" && pwd)
ver=${2:-5.0.0-alpha05}
PROBES=${PROBES:-"base coro tcp http quic h3"}
TARGETS=${TARGETS:-"android ios js"}
: "${JAVA_HOME:?set JAVA_HOME to a JDK 21+}"
res="$out/results.txt"; : > "$res"
gw() { ./gradlew -q --no-daemon -PsockV="$ver" "$@"; }

for t in $TARGETS; do
  for p in $PROBES; do
    case $t in
      android)
        : "${ANDROID_HOME:?set ANDROID_HOME}"; export ANDROID_HOME
        ( cd "$here/app" && gw assembleRelease -Pscenario=$p ) > "$out/log-android-$p.txt" 2>&1 || { echo "android|$p|FAILED (see log-android-$p.txt)" | tee -a "$res"; continue; }
        apk="$here/app/build-$p/outputs/apk/release/fpapp-release.apk"; x="$out/apkx-$p"; rm -rf "$x"; mkdir -p "$x"; unzip -qo "$apk" -d "$x"
        python3 -I - "$p" "$apk" "$x" >> "$res" <<'PY'
import sys, struct, glob, os
p, apk, d = sys.argv[1:]
tot = cls = meth = 0
for f in sorted(glob.glob(d + '/classes*.dex')):
    b = open(f, 'rb').read(); tot += len(b); meth += struct.unpack_from('<I', b, 0x58)[0]; cls += struct.unpack_from('<I', b, 0x60)[0]
so = sum(os.path.getsize(f) for f in glob.glob(d + '/lib/*/*.so'))
print(f"android|{p}|dex={tot}|classes={cls}|methodRefs={meth}|so={so}|apk={os.path.getsize(apk)}")
PY
        ;;
      ios)
        [ "$(uname)" = Darwin ] || continue
        ( cd "$here/kmp" && gw linkReleaseFrameworkIosArm64 -Pscenario=$p ) > "$out/log-ios-$p.txt" 2>&1 || { echo "ios|$p|FAILED (see log-ios-$p.txt)" | tee -a "$res"; continue; }
        f="$here/kmp/build-$p/bin/iosArm64/releaseFramework/Probe.framework/Probe"; s=$(mktemp); cp "$f" "$s"; strip -x "$s" 2>/dev/null
        echo "ios|$p|framework=$(stat -f %z "$f")|stripped=$(stat -f %z "$s")|text=$(size -m "$f" | awk '/Segment __TEXT:/{print $3}')" >> "$res"; rm -f "$s"
        ;;
      js)
        ( cd "$here/kmp" && gw jsProductionExecutableCompileSync -Pscenario=$p ) > "$out/log-js-$p.txt" 2>&1 || { echo "js|$p|FAILED (see log-js-$p.txt)" | tee -a "$res"; continue; }
        d="$here/kmp/build-$p/compileSync/js/main/productionExecutable/kotlin"
        echo "js|$p|bytes=$(cat "$d"/*.js "$d"/*.mjs 2>/dev/null | wc -c | tr -d ' ')|gzip=$(cat "$d"/*.js "$d"/*.mjs 2>/dev/null | gzip -9 | wc -c | tr -d ' ')" >> "$res"
        ;;
    esac
  done
done
cat "$res"
