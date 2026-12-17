#!/usr/bin/env bash
# scripts/reorg/migrate-consumer.py: a consumer's old socket names become the 5.0 ones, and what the map cannot
# decide is reported, not guessed.
set -euo pipefail
root=$(cd "$(dirname "$0")/../../.." && pwd)
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
fails=0
expect() { if grep -qF -- "$3" <<<"$2"; then echo "ok: $1"; else echo "FAIL: $1: no '$3' in:"; echo "$2"; fails=$((fails + 1)); fi; }

mkdir -p "$tmp/app/src" "$tmp/app/build" "$tmp/plain"
cat > "$tmp/app/src/A.kt" <<'K'
package app

import com.ditchoom.socket.ClientSocket
import com.ditchoom.socket.NetworkMonitor
import com.ditchoom.socket.open
import com.ditchoom.socket.quic.FlowControl as Window
import com.ditchoom.socket.quic.*
import com.ditchoom.socket.quic.QuicheApi
import com.ditchoom.socket.transport.NetworkId.Link
import com.ditchoom.socket.sansio.transport
import com.ditchoom.socket.transport.TcpTransport
import com.ditchoom.socket.transport.FallbackTransport
import com.ditchoom.sansio.End
import com.ditchoom.sansio.SessionWatch
import com.ditchoom.sansio.call.HandlerFailed

val x: com.ditchoom.socket.testkit.trace.TraceSink = TODO()
val notOurs = com.ditchoom.socket.NetworkMonitorOfMine
K
cat > "$tmp/app/src/C.kt" <<'K'
package app

import com.ditchoom.socket.ClientSocket
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.connectTls

suspend fun calls(port: Int, a: Int, b: String) {
    val s = ClientSocket.connect(port, "example.com", TransportConfig(connectTimeout = 5.seconds))
    ClientSocket.connect(port = 7000, hostname = "h") { socket -> socket.close() }
    ClientSocket.connectTls(443, "example.com", TlsConfig.Default) { it.close() }
    val t = ClientSocket.transport(1883, "broker", TransportConfig.LOW_LATENCY)
    val c = TransportConfig()
    val unclear = ClientSocket.connect(a, b)
    val already = ClientSocket.connect("example.com", 7000)
    val text = "ClientSocket.connect(7000, \"in a string\")"
    val tls = TlsConfig.DEFAULT
    val server = ServerSocket.allocate()
    val io = IoTuning(readBufferSize = 4096)
    val nagle = IoTuning(tcpNoDelay = true)
}
K
cat > "$tmp/app/src/Q.kt" <<'K'
package app

import com.ditchoom.socket.quic.QuicOptions

suspend fun quic(listener: QuicListener) {
    val o = QuicOptions(applicationProtocols = listOf(ApplicationProtocol.Http3), datagrams = DatagramSupport.Enabled())
    val d = o.copy(idleTimeout = 5.seconds)
    val p = point.copy(x = 1)
    listener.handleConnections { connection -> connection.close() }
    val unverified = QuicOptions.Default.withVerifyPeer(false)
}
K
cat > "$tmp/app/src/R.kt" <<'K'
package app

suspend fun reads(socket: ClientSocket) {
    val a = socket.read().getOrThrow()
    val b = socket.read(deadline)
    val c = socket.readBuffer(1.seconds)
    val d = socket.readString(deadline = 1.seconds)
    if (a is ReadResult.Data) a.buffer.freeNativeMemory()
}
K
cat > "$tmp/app/src/G.kt" <<'K'
package app

import com.ditchoom.sansio.FrameKind
import com.ditchoom.sansio.LimitExceeded
import com.ditchoom.sansio.Outcome
import com.ditchoom.sansio.ResetCode
import com.ditchoom.sansio.FailureKind
import com.ditchoom.sansio.call.Around
import com.ditchoom.sansio.call.Arounds
import com.ditchoom.http.HttpFailure
import com.ditchoom.http.client.HttpException
import com.ditchoom.http.h1.H1Violation
import com.ditchoom.http.h2.H2Rule
import com.ditchoom.socket.nio.NioClientSocket

fun failures(f: HttpFailure, end: End<*>, code: H2Code) {
    when (f) {
        is HttpFailure.Unavailable.Later -> wait(f.status)
        is HttpFailure.Unavailable.Interrupted -> retry()
        is HttpFailure.Rejected.Untrusted -> stop()
        else -> Unit
    }
    when (end) {
        is End.ByPeer.Finished -> done()
        is End.Failed.Link.Refused -> stop()
        else -> Unit
    }
    val rule = H1Violation.BareCr
    val h2 = H2Rule.HpackIndex
    val unknown = H2Code.Unrecognized(0x2a)
    val value = call.orThrow()
    val decorated = http.around(retry)
}
K
printf 'implementation("com.ditchoom:socket-quic-default:5.0.0")\nimplementation("com.ditchoom:socket-quic-default-mine:1")\nimplementation("com.ditchoom:socket:4.30.0")\n' > "$tmp/app/build.gradle.kts"
printf -- '-keep class com.ditchoom.socket.NetworkMonitorInitializer\n' > "$tmp/app/rules.pro"
cp "$tmp/app/src/A.kt" "$tmp/app/build/A.kt"
cp -R "$tmp/app/src" "$tmp/before"

out=$(python3 "$root/scripts/reorg/migrate-consumer.py" --dry-run "$tmp/app") && status=0 || status=$?
[ "$status" = 1 ] || { echo "FAIL: work left by hand exits 1, not $status"; fails=$((fails + 1)); }
diff -r "$tmp/before" "$tmp/app/src" >/dev/null || { echo "FAIL: --dry-run wrote"; fails=$((fails + 1)); }

out=$(python3 "$root/scripts/reorg/migrate-consumer.py" "$tmp/app") || true
kt=$(cat "$tmp/app/src/A.kt")
expect "a type's import" "$kt" "import com.ditchoom.network.NetworkMonitor"
expect "an extension's import" "$kt" "import com.ditchoom.network.open"
expect "an alias stays" "$kt" "import com.ditchoom.quic.tuning.FlowControl as Window"
expect "a nested name" "$kt" "import com.ditchoom.network.NetworkId.Link"
expect "an alpha05 sans-io end moved to outcome" "$kt" "import com.ditchoom.outcome.End"
expect "transport()" "$kt" "import com.ditchoom.tcp.transport"
expect "a qualified name in code" "$kt" "val x: com.ditchoom.transport.trace.TraceSink"
expect "a TCP contract type moved to transport" "$kt" "import com.ditchoom.transport.TcpConnection"
expect "a longer name is another name" "$kt" "com.ditchoom.socket.NetworkMonitorOfMine"
expect "a coordinate" "$(cat "$tmp/app/build.gradle.kts")" '"com.ditchoom:quic-quiche:5.0.0"'
expect "a longer coordinate is another one" "$(cat "$tmp/app/build.gradle.kts")" '"com.ditchoom:socket-quic-default-mine:1"'
expect "TCP left the root artifact" "$(cat "$tmp/app/build.gradle.kts")" '"com.ditchoom:tcp:4.30.0"'
expect "a ProGuard rule" "$(cat "$tmp/app/rules.pro")" "com.ditchoom.network.NetworkMonitorInitializer"
expect "a 4.x transport names its replacement" "$out" "by hand: com.ditchoom.socket.transport.TcpTransport: use com.ditchoom.transport.TcpConnection.connect (TransportConfig.withTls for TLS)"
expect "a deleted 4.x transport is reported" "$out" "by hand: com.ditchoom.socket.transport.FallbackTransport: no longer public"
expect "a name with no replacement is reported" "$out" "A.kt:8: by hand: com.ditchoom.socket.quic.QuicheApi: no longer public"
expect "a wildcard import is reported" "$out" "A.kt:7: by hand: com.ditchoom.socket.quic.*:"
expect "SessionWatch is an Observer told SessionChanged" "$out" "A.kt:14: by hand: com.ditchoom.sansio.SessionWatch: use com.ditchoom.sansio.Observer, told com.ditchoom.sansio.SessionChanged"
expect "HandlerFailed is an Ended event" "$out" "A.kt:15: by hand: com.ditchoom.sansio.call.HandlerFailed: use com.ditchoom.socket.Ended with com.ditchoom.outcome.End.Threw"
c=$(cat "$tmp/app/src/C.kt")
expect "connect takes host first and answers an Outcome" "$c" 'TcpConnection.connect("example.com", port, TransportConfig.Default.withConnectTimeout(5.seconds)).orReturn { error("no connection: $it") }'
expect "named endpoint arguments, the lambda's parameter is the receiver" "$c" 'TcpConnection.connect("h", 7000) { val socket = this; socket.close() }.orReturn'
expect "connectTls is connect with TLS on the config" "$c" 'TcpConnection.connect("example.com", 443, TransportConfig.Default.withTls(TlsConfig.Default)) { val it = this; it.close() }'
expect "transport takes host first" "$c" 'TcpConnection.transport("broker", 1883, TransportConfig.Default.withNoDelay())'
expect "a config constructor is Default" "$c" 'val c = TransportConfig.Default'
expect "what is already 5.0 stays" "$c" 'val already = TcpConnection.connect("example.com", 7000)'
expect "a string is left alone" "$c" 'ClientSocket.connect(7000, \"in a string\")'
expect "the Outcome import" "$c" 'import com.ditchoom.outcome.orReturn'
expect "an unclear order is reported" "$out" "C.kt:13: by hand: ClientSocket.connect: cannot tell port from host here"
expect "connectTls is reported" "$out" "connectTls: TLS is TransportConfig.withTls now"
expect "a deleted TlsConfig alias is its Default" "$c" 'val tls = TlsConfig.Default'
expect "ServerSocket.allocate is reported with bind" "$out" "C.kt:18: by hand: ServerSocket.allocate(: use TcpListener.bind(port, host)"
expect "an IoTuning size is a with… call" "$c" 'val io = IoTuning.Default.withReadBufferSize(4096)'
expect "an IoTuning flag is reported" "$out" "C.kt:20: by hand: IoTuning(tcpNoDelay = true): moved, IoTuning.Default.withNoDelay() for true"
q=$(cat "$tmp/app/src/Q.kt")
expect "QuicOptions' settings are with… calls" "$q" 'val o = QuicOptions.Default.withDatagrams(DatagramSupport.Enabled())'
expect "the ALPN is reported as moved to the connect" "$out" "Q.kt:6: by hand: QuicOptions(applicationProtocols = listOf(ApplicationProtocol.Http3)): moved, the connect or bind's Alpn"
expect "a copy of QuicOptions is with… calls" "$q" 'val d = o.withIdleTimeout(5.seconds)'
expect "another type's copy stays" "$q" 'val p = point.copy(x = 1)'
expect "handleConnections is serve, its parameter the receiver" "$q" 'listener.serve { val connection = this; connection.close() }'
expect "a QuicOptions Boolean is reported with its type" "$out" "Q.kt:10: by hand: .withVerifyPeer(: use .withPeerVerification(PeerVerification.Skipped) for false"
expect "the owned read is reported" "$out" "R.kt:4: by hand: .read(): use read { bytes -> }"
expect "the owned read with a deadline is reported" "$out" "R.kt:5: by hand: .read(deadline: use read(ReadPolicy.Bounded(deadline)) { bytes -> }"
expect "readBuffer is reported" "$out" "R.kt:6: by hand: .readBuffer(: use read { it.copy() }"
expect "readString is reported" "$out" "R.kt:7: by hand: .readString(: use read { it.readString() }"
expect "ReadResult is reported" "$out" "R.kt:8: by hand: ReadResult: use a lent read { }"
g=$(cat "$tmp/app/src/G.kt")
expect "a type that only moved package is rewritten" "$g" "import com.ditchoom.outcome.FrameKind"
expect "a type that only moved package, again" "$g" "import com.ditchoom.outcome.LimitExceeded"
expect "Around is Interceptor" "$out" "G.kt:8: by hand: com.ditchoom.sansio.call.Around: use com.ditchoom.sansio.call.Interceptor"
expect "Arounds is Interceptors" "$out" "G.kt:9: by hand: com.ditchoom.sansio.call.Arounds: use com.ditchoom.sansio.call.Interceptors"
expect "the sansio Outcome is OpResult" "$out" "G.kt:5: by hand: com.ditchoom.sansio.Outcome: use com.ditchoom.sansio.OpResult"
expect "ResetCode is RawCode" "$out" "G.kt:6: by hand: com.ditchoom.sansio.ResetCode: use com.ditchoom.outcome.RawCode"
expect "FailureKind is gone" "$out" "G.kt:7: by hand: com.ditchoom.sansio.FailureKind: deleted: branch on the failure's type"
expect "HttpFailure is reported at its import" "$out" "G.kt:10: by hand: com.ditchoom.http.HttpFailure: use com.ditchoom.outcome.Failure"
expect "HttpException is gone" "$out" "G.kt:11: by hand: com.ditchoom.http.client.HttpException: deleted: a call answers an Outcome and never throws"
expect "a leaf of HttpFailure names its successor" "$out" "G.kt:18: by hand: HttpFailure.Unavailable.Later: use com.ditchoom.http.Later(status, hint, evidence)"
expect "the longest key says it, not the group" "$out" "G.kt:19: by hand: HttpFailure.Unavailable.Interrupted: use the connection's End itself"
expect "an untrusted dial is the transport's" "$out" "G.kt:20: by hand: HttpFailure.Rejected.Untrusted: use com.ditchoom.transport.Untrusted"
if grep -q "G.kt:18: by hand: HttpFailure.Unavailable:" <<<"$out"; then echo "FAIL: a group said where a leaf was"; fails=$((fails + 1)); fi
expect "an alpha05 End leaf" "$out" "G.kt:24: by hand: End.ByPeer.Finished: use End.PeerFinished"
expect "a refused link is not an End" "$out" "G.kt:25: by hand: End.Failed.Link.Refused: use not an End"
expect "an H1 violation has a category" "$out" "G.kt:28: by hand: H1Violation.BareCr: use H1Violation.Line.BareCr"
expect "an H2 rule is a violation leaf" "$out" "G.kt:29: by hand: H2Rule.HpackIndex: use H2Violation.Hpack.Index"
expect "H2Code.Unrecognized is Unknown" "$out" "G.kt:30: by hand: H2Code.Unrecognized: use H2Code.Unknown(wire)"
expect "orThrow is gone" "$out" "G.kt:31: by hand: .orThrow(: deleted: HttpResult and its orThrow are gone"
expect "around( is intercept(" "$out" "G.kt:32: by hand: around(: use intercept("
expect "a NIO client class is gone" "$out" "G.kt:14: by hand: com.ditchoom.socket.nio.NioClientSocket: deleted: the JVM TCP transport is the owned selector loops"
# Every alpha05 name in the sample is gone from the result or on a line that says so: nothing is left silently.
for old in FailureKind ResetCode Around Arounds HttpFailure HttpException H2Rule NioClientSocket "End.ByPeer.Finished" "H1Violation.BareCr" "H2Code.Unrecognized" ".orThrow(" "End.Failed.Link.Refused"; do
    if grep -qF -- "$old" "$tmp/app/src/G.kt" && ! grep -F -- "/G.kt:" <<<"$out" | grep -qF -- "$old"; then
        echo "FAIL: $old is left in G.kt and nothing reports it"; fails=$((fails + 1))
    fi
done
cmp -s "$tmp/app/build/A.kt" "$tmp/before/A.kt" && echo "ok: build/ is left alone" || { echo "FAIL: build/ was rewritten"; fails=$((fails + 1)); }

again=$(python3 "$root/scripts/reorg/migrate-consumer.py" "$tmp/app") || true
expect "a second run changes nothing" "$again" "0 lines changed"
echo 'import com.ditchoom.socket.ClientSocket' > "$tmp/plain/B.kt"
python3 "$root/scripts/reorg/migrate-consumer.py" "$tmp/plain" >/dev/null && echo "ok: nothing to do exits 0" || { echo "FAIL: nothing to do must exit 0"; fails=$((fails + 1)); }

# The map has an answer for every public type alpha05 had and 5.0 lacks (no network: the dumps are in git). A checkout
# without the tag cannot say, so it skips.
if git -C "$root" rev-parse -q --verify refs/tags/v5.0.0-alpha05 >/dev/null; then
    gaps=$(python3 "$root/scripts/reorg/api-gaps.py") && echo "ok: no alpha05 public type is missing from the map" || { echo "FAIL: alpha05 API with no row in 5.0-reorg.tsv:"; echo "$gaps"; fails=$((fails + 1)); }
else
    echo "skip: no v5.0.0-alpha05 tag in this checkout"
fi

[ "$fails" = 0 ] || { echo "$fails failed"; exit 1; }
