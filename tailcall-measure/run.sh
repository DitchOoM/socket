#!/bin/zsh
# Measurement only. Usage: run.sh <out-dir>. Needs the Gradle cache (kotlin 2.5.0 compiler + stdlib, r8 9.1.31).
set -e
OUT=${1:?out dir}; HERE=${0:A:h}; mkdir -p $OUT; cd $OUT
ANDROID_JAR=~/Library/Android/sdk/platforms/android-36/android.jar
G=~/.gradle/caches/modules-2/files-2.1
KC=$(ls $G/org.jetbrains.kotlin/kotlin-compiler-embeddable/2.5.0/*/kotlin-compiler-embeddable-2.5.0.jar $G/org.jetbrains.kotlin/kotlin-stdlib/2.5.0/*/kotlin-stdlib-2.5.0.jar $G/org.jetbrains.kotlin/kotlin-script-runtime/2.5.0/*/kotlin-script-runtime-2.5.0.jar $G/org.jetbrains.kotlin/kotlin-reflect/2.5.0/*/kotlin-reflect-2.5.0.jar $G/org.jetbrains.kotlin/kotlin-daemon-embeddable/2.5.0/*/kotlin-daemon-embeddable-2.5.0.jar $G/org.jetbrains.intellij.deps/trove4j/*/*/trove4j-*.jar $G/org.jetbrains/annotations/13.0/*/annotations-13.0.jar $G/org.jetbrains.kotlinx/kotlinx-coroutines-core-jvm/1.11.0/*/kotlinx-coroutines-core-jvm-1.11.0.jar | tr '\n' ':')
STD=$(ls $G/org.jetbrains.kotlin/kotlin-stdlib/2.5.0/*/kotlin-stdlib-2.5.0.jar)
R8=$(ls $G/com.android.tools/r8/9.1.31/*/r8-9.1.31.jar)
kc() { java -cp "$KC" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -nowarn "$@" 2>&1 | grep -v "^WARNING" || true; }
# lib: always our flag (wrap off)
kc -XXLanguage:-WrapContinuationForTailCallFunctions -cp $STD -d lib $HERE/lib/Lib.kt
# user: default (on) and flag off
kc -cp ${STD}:lib -d user-default $HERE/user/User.kt
kc -XXLanguage:-WrapContinuationForTailCallFunctions -cp ${STD}:lib -d user-off $HERE/user/User.kt
mkdir -p driver; javac -cp ${STD}:lib:$ANDROID_JAR -d driver $HERE/driver/Main.java $HERE/driver/TailActivity.java
for v in default off; do (cd user-$v && jar cf ../user-$v.jar .); done; (cd lib && jar cf ../lib.jar .); (cd driver && jar cf ../driver.jar .)
echo "-keep class drv.Main { public static void main(java.lang.String[]); }\n-keep class drv.TailActivity
-keep class user.** { *; }
-keep class lib.** { *; }
-dontwarn **" > base.pro
echo "-dontoptimize" > dontopt.pro
echo "-assumenosideeffects class kotlin.coroutines.jvm.internal.TailCallAsyncStackTraceEntryKt { *** wrapContinuation(...); }" > rule-ans.pro
run() { # name userjar jvmflags [extra pro]
  local name=$1 uj=$2 fl=$3
  echo "=== $name"; for sh in class-tail-send lambda-tail-send helper-tail-send; do java $=fl -cp ${uj}:lib.jar:driver.jar:${STD} drv.Main $sh; done
}
r8() { # name userjar [pro...]
  local name=$1 uj=$2; shift 2; local pg=(); for p in $@; do pg+=(--pg-conf $p); done
  java -cp $R8 com.android.tools.r8.R8 --classfile --release --lib $JAVA_HOME --lib $ANDROID_JAR --pg-conf base.pro $pg --output $name.jar $uj lib.jar driver.jar $STD 2>&1 | grep -v "^Warning\|^WARNING" | head -5 || true
}
for lane in "C2:-Xshare:auto" "C1:-XX:TieredStopAtLevel=1"; do
  ln=${lane%%:*}; fl=${lane#*:}
  echo "##### $ln"
  run "jvm-default-$ln" "user-default.jar" "$fl"
  run "jvm-off-$ln" "user-off.jar" "$fl"
  for c in "r8-plain:" "r8-rule:rule-ans.pro" "r8-dontoptimize:dontopt.pro"; do
    n=${c%%:*}; pro=${c#*:}
    r8 $n-default user-default.jar $pro; echo "=== $n (user default) $ln"; for sh in class-tail-send lambda-tail-send helper-tail-send; do java $=fl -cp $n-default.jar drv.Main $sh; done
  done
done
