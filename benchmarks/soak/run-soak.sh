#!/bin/zsh
# Runs the soak: a server process and a client process on loopback, each at nice 10 on three processors, each with a hard time limit.
#
#   benchmarks/soak/run-soak.sh <jdk-home> <log-dir> <time-limit-seconds> [key=value ...]
#
# Each key=value becomes -Dsoak.<key>=<value> for both programs (phases, phaseSecs, quiesceSecs, longTcp, longTls, longQuic, think,
# tcpRate, tlsRate, quicRate, workers, bounce, idleSecs, heartbeats, serverNoDelay, capture=site for allocation sites of leaked buffers, tcpSendKiB=N for a fixed TCP send buffer). The class path comes from
# `./gradlew :benchmark-soak:soakClasspath -PsoakOut=<file>`, written to <log-dir>/classpath.txt before this runs.
# Both programs run the flight recorder (default settings, a disk ring of 250 MB) and write what they see of a stall to <log-dir>/cap-NN.
# A load note of the machine is written every minute to <log-dir>/load.txt.
# Exit status: 0 no failure judged, 2 failures judged (see <log-dir>/summary.txt), 3 the client did not finish in time, 4 the kernel's connection list cannot be read from this shell (macOS: it does not show the soak's own listeners; nothing was run).
set -u
JDK=$1; LOGS=$2; LIMIT=$3; shift 3
ROOT=${0:A:h:h:h}
mkdir -p $LOGS
CP=$(tr '\n' ':' < $LOGS/classpath.txt)
PROPS=()
for kv in "$@"; do PROPS+=("-Dsoak.${kv}"); done
JVM=(-XX:ActiveProcessorCount=3 -Xmx1g -XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=$LOGS --enable-native-access=ALL-UNNAMED --add-opens java.base/java.nio=ALL-UNNAMED)
COMMON=(-Dsoak.logDir=$LOGS -Dsoak.certDir=$ROOT/quic-quiche/testcerts "${PROPS[@]}")
jfr() { echo "-XX:FlightRecorderOptions=repository=$LOGS/jfr-$1" "-XX:StartFlightRecording=name=soak,disk=true,maxsize=250m,maxage=30m,dumponexit=false,settings=default"; }
nice -n 10 $JDK/bin/java "${JVM[@]}" "${COMMON[@]}" ${=$(jfr server)} "-Xlog:gc*:file=$LOGS/server-gc.log" -cp "$CP" com.ditchoom.soak.SoakServer > $LOGS/server.log 2>&1 &
SERVER=$!
sleep 3
nice -n 10 $JDK/bin/java "${JVM[@]}" "${COMMON[@]}" -Dsoak.serverPid=$SERVER ${=$(jfr client)} "-Xlog:gc*:file=$LOGS/client-gc.log" -cp "$CP" com.ditchoom.soak.SoakClient > $LOGS/client.log 2>&1 &
CLIENT=$!
echo "server pid $SERVER client pid $CLIENT limit ${LIMIT}s" | tee $LOGS/pids.txt
# a load note every minute, for as long as the client runs (and never past the limit)
( end=$(( $(date +%s) + LIMIT )); while kill -0 $CLIENT 2>/dev/null && [ $(date +%s) -lt $end ]; do
    echo "$(date +%T) $(uptime | sed 's/.*load averages*: //') | machine cpu sum $(ps -A -o %cpu= | awk '{s+=$1} END {printf "%.0f%%", s}') of 3600% | ours: $(ps -o %cpu= -p $SERVER $CLIENT | tr '\n' ' ')" >> $LOGS/load.txt
    sleep 55
  done ) &
LOADER=$!
# the hard limit: only these ids are ever stopped
( sleep $LIMIT; kill -9 $CLIENT $SERVER 2>/dev/null ) &
KILLER=$!
wait $CLIENT; RC=$?
kill $KILLER $LOADER 2>/dev/null
sleep 2
kill -9 $SERVER 2>/dev/null
rm -rf $LOGS/jfr-server $LOGS/jfr-client
[ $RC -eq 137 ] && RC=3
echo "client exit $RC" | tee -a $LOGS/pids.txt
exit $RC
