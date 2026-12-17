#!/bin/zsh
# Runs the soak: a server process and a client process on loopback, each at nice 10 on three processors, each with a hard time limit.
#
#   benchmarks/soak/run-soak.sh <jdk-home> <log-dir> <time-limit-seconds> [key=value ...]
#
# Each key=value becomes -Dsoak.<key>=<value> for both programs (phases, phaseSecs, quiesceSecs, longTcp, longTls, longQuic, think,
# tcpRate, tlsRate, quicRate, workers, bounce, idleSecs, capture=site for allocation sites of leaked buffers). The class path comes from
# `./gradlew :benchmark-soak:soakClasspath -PsoakOut=<file>`, written to <log-dir>/classpath.txt before this runs.
# Exit status: 0 no failure judged, 2 failures judged (see <log-dir>/summary.txt), 3 the client did not finish in time.
set -u
JDK=$1; LOGS=$2; LIMIT=$3; shift 3
ROOT=${0:A:h:h:h}
mkdir -p $LOGS
CP=$(tr '\n' ':' < $LOGS/classpath.txt)
PROPS=()
for kv in "$@"; do PROPS+=("-Dsoak.${kv}"); done
JVM=(-XX:ActiveProcessorCount=3 -Xmx1g -XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=$LOGS --enable-native-access=ALL-UNNAMED --add-opens java.base/java.nio=ALL-UNNAMED)
COMMON=(-Dsoak.logDir=$LOGS -Dsoak.certDir=$ROOT/quic-quiche/testcerts "${PROPS[@]}")
nice -n 10 $JDK/bin/java "${JVM[@]}" "${COMMON[@]}" "-Xlog:gc*:file=$LOGS/server-gc.log" -cp "$CP" com.ditchoom.soak.SoakServer > $LOGS/server.log 2>&1 &
SERVER=$!
sleep 3
nice -n 10 $JDK/bin/java "${JVM[@]}" "${COMMON[@]}" "-Xlog:gc*:file=$LOGS/client-gc.log" -cp "$CP" com.ditchoom.soak.SoakClient > $LOGS/client.log 2>&1 &
CLIENT=$!
echo "server pid $SERVER client pid $CLIENT limit ${LIMIT}s" | tee $LOGS/pids.txt
# the hard limit: only these two ids are ever stopped
( sleep $LIMIT; kill -9 $CLIENT $SERVER 2>/dev/null ) &
KILLER=$!
wait $CLIENT; RC=$?
kill $KILLER 2>/dev/null
sleep 2
kill -9 $SERVER 2>/dev/null
[ $RC -eq 137 ] && RC=3
echo "client exit $RC" | tee -a $LOGS/pids.txt
exit $RC
