#!/bin/zsh
# Measurement only. Builds the APKs (D8 default / D8 flag off / R8 plain / R8 dontoptimize) from run.sh's output dir.
# Usage: android.sh <run.sh out dir>
set -e
OUT=${1:?run.sh out dir}; cd $OUT
SDK=~/Library/Android/sdk; BT=$SDK/build-tools/36.0.0; AJ=$SDK/platforms/android-36/android.jar
G=~/.gradle/caches/modules-2/files-2.1
STD=$(ls $G/org.jetbrains.kotlin/kotlin-stdlib/2.5.0/*/kotlin-stdlib-2.5.0.jar)
R8=$(ls $G/com.android.tools/r8/9.1.31/*/r8-9.1.31.jar)
export JAVA_HOME=${JAVA_HOME:-$(/usr/libexec/java_home)}
cat > AndroidManifest.xml <<'XML'
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="tailcall.m">
  <uses-sdk android:minSdkVersion="28" android:targetSdkVersion="34"/>
  <application android:label="tailcall" android:debuggable="false">
    <activity android:name="drv.TailActivity" android:exported="true"/>
  </application>
</manifest>
XML
[ -f ks.jks ] || keytool -genkeypair -keystore ks.jks -storepass android -keypass android -alias k -keyalg RSA -keysize 2048 -validity 100 -dname "CN=tailcall" 2>/dev/null
mk() { # name  (dex dir must exist: dex-$name/classes.dex)
  local n=$1
  $BT/aapt2 link -o $n-unsigned.apk -I $AJ --manifest AndroidManifest.xml --min-sdk-version 28 --target-sdk-version 34
  (cd dex-$n && zip -q -j ../$n-unsigned.apk classes*.dex)
  $BT/zipalign -f 4 $n-unsigned.apk $n-aligned.apk
  $BT/apksigner sign --ks ks.jks --ks-pass pass:android --out $n.apk $n-aligned.apk
}
d8() { java -cp $R8 com.android.tools.r8.D8 --release --min-api 28 --lib $AJ --output dex-$1 ${@:2} 2>&1 | grep -v "^Info" || true; }
mkdir -p dex-d8-default dex-d8-off dex-r8-plain dex-r8-dontopt
d8 d8-default user-default.jar lib.jar driver.jar $STD
d8 d8-off user-off.jar lib.jar driver.jar $STD
r8() { local n=$1; shift; local pg=(); for p in $@; do pg+=(--pg-conf $p); done
  java -cp $R8 com.android.tools.r8.R8 --release --min-api 28 --lib $AJ --pg-conf base.pro $pg --output dex-$n user-default.jar lib.jar driver.jar $STD 2>&1 | grep -v "^Info\|^Warning" | head -5 || true; }
r8 r8-plain; r8 r8-dontopt dontopt.pro
for n in d8-default d8-off r8-plain r8-dontopt; do ls dex-$n; mk $n; done
ls -la *.apk | grep -v "unsigned\|aligned"
