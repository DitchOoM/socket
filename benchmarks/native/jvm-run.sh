#!/usr/bin/env bash
# knbench on the JVM: same arguments as the Kotlin/Native executable (--list, --bench, --serve, ...). JAVA_HOME or `java` on PATH.
# KNB_JAVA_OPTS adds JVM options (e.g. -Dquiche.jvm.backend=jni is the library's own switch, not set here: the jar picks FFM on 21+).
D="$(cd "$(dirname "$0")" && pwd)"
JAVA=java; [ -n "${JAVA_HOME:-}" ] && JAVA="$JAVA_HOME/bin/java"
exec "$JAVA" --enable-native-access=ALL-UNNAMED --add-opens java.base/java.nio=ALL-UNNAMED ${KNB_JAVA_OPTS:-} \
  -cp "$D/natives:$D/jars/*" com.ditchoom.benchmark.native.KnBenchJvm "$@"
