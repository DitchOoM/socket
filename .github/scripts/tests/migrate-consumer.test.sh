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
cat > "$tmp/app/src/T.kt" <<'K'
package app

suspend fun tcp(host: String, port: Int, config: TransportConfig, net: SocketNetwork) {
    val text = TcpConnection.connect("example.com", 80, config) { read { readString() } }
        .orReturn { return Outcome.failed(it) }
    TcpConnection.connect(host, port) { close() }
    TcpConnection.connect("example.com", 443, TransportConfig.Default.withTls(TlsConfig.Default).withConnectTimeout(5.seconds).withNoDelay()) { close() }
    TcpConnection.connect("example.com", 443, TransportConfig.Default.withNetwork(net)) { close() }
    TcpConnection.connect(
        "example.com",
        443,
        config,
    ) { close() }
    TcpConnection.connect("example.com", 80, config)
    TcpConnection.connect(a, b) { close() }
    val t = TcpConnection.transport("example.com", 443, config)
    val u = TcpConnection.transport(Dial("example.com", 443), config)
    TcpListener.bind(7000, config) { serve { readEach { write(this) } } }
    TcpListener.bind(0) { serve { } }
    TcpListener.bind(port, backlog = 128) { serve { } }
    TcpListener.bind(8443, TransportConfig.Default.withServerTls(tlsServer)) { serve { } }
    TcpListener.bind(9000, host = "127.0.0.1") { serve { } }
    TcpListener.bind(9001, host = "example.com") { serve { } }
    TcpListener.bind(9002, host = bindHost) { serve { } }
    val cfg = TransportConfig.Default.withTls(TlsConfig.Default)
    val fixed = TransportConfig(tls = TlsConfig.Default, connectTimeout = 1.seconds)
}
K
cat > "$tmp/app/src/N.kt" <<'K'
package app

suspend fun quic(host: String, port: Int, peer: QuicPeer) {
    QuicConnection.connect(Quiche, "example.com", 443, Alpn("myproto")) { close() }
    QuicConnection.connect(Quiche, host, port, Alpn("myproto"), options) { close() }
    QuicConnection.connect(Quiche, QuicPeer.Named("example.com", 443), Alpn("myproto")) { close() }
    QuicConnection.connect(Quiche, peer, Alpn("myproto")) { close() }
    QuicListener.bind(Quiche, 4433, Alpn("myproto"), tls) { serve { } }
    QuicListener.bind(Quiche, 4433, Alpn("myproto"), tls, options, "127.0.0.1") { serve { } }
    withHttp3Connection(Quiche, "example.com", port = 443) { request(r) }
    withHttp3Connection(Quiche, "example.com") { request(r) }
    withHttp3Server(Quiche, port = 4433, tlsConfig = tls, onRequest = { }) { awaitCancellation() }
    connectWebTransport("https://example.com:4433/wt") { close() }
    connectWebTransport(Url.Https("https://example.com/wt")) { close() }
    val d = QuicPeer.Named("example.com", 443)
}
K
cat > "$tmp/app/src/U.kt" <<'K'
package app

import com.ditchoom.transport.Unfinished
import com.ditchoom.transport.UnfinishedWhy

fun owed(u: Unfinished, why: UnfinishedWhy) = u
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
expect "a qualified name in code" "$kt" "val x: com.ditchoom.trace.TraceSink"
expect "a TCP contract type moved to transport" "$kt" "import com.ditchoom.tcp.TcpConnection"
expect "a longer name is another name" "$kt" "com.ditchoom.socket.NetworkMonitorOfMine"
expect "a coordinate" "$(cat "$tmp/app/build.gradle.kts")" '"com.ditchoom:quic-quiche:5.0.0"'
expect "a longer coordinate is another one" "$(cat "$tmp/app/build.gradle.kts")" '"com.ditchoom:socket-quic-default-mine:1"'
expect "TCP left the root artifact" "$(cat "$tmp/app/build.gradle.kts")" '"com.ditchoom:tcp:4.30.0"'
expect "a ProGuard rule" "$(cat "$tmp/app/rules.pro")" "com.ditchoom.network.NetworkMonitorInitializer"
expect "a 4.x transport names its replacement" "$out" "by hand: com.ditchoom.socket.transport.TcpTransport: use com.ditchoom.tcp.TcpConnection.transport (Dial(host, port), config, tls = , options = )"
expect "a deleted 4.x transport is reported" "$out" "by hand: com.ditchoom.socket.transport.FallbackTransport: no longer public"
expect "a name with no replacement is reported" "$out" "A.kt:8: by hand: com.ditchoom.socket.quic.QuicheApi: no longer public"
expect "a wildcard import is reported" "$out" "A.kt:7: by hand: com.ditchoom.socket.quic.*:"
expect "SessionWatch is an Observer told SessionChanged" "$out" "A.kt:14: by hand: com.ditchoom.sansio.SessionWatch: use com.ditchoom.sansio.Observer, told com.ditchoom.sansio.SessionChanged"
expect "HandlerFailed is an Ended event" "$out" "A.kt:15: by hand: com.ditchoom.sansio.call.HandlerFailed: use com.ditchoom.socket.Ended with com.ditchoom.outcome.End.Threw"
c=$(cat "$tmp/app/src/C.kt")
expect "connect is connectTcp(Dial(host, port)) and answers an Outcome" "$c" 'connectTcp(Dial("h", 7000)) { val socket = this; socket.close() }.orReturn { error("no connection: $it") }'
expect "a port-first call is turned around, its config kept" "$c" 'val s = connectTcp(Dial("example.com", port), TransportConfig.Default.withConnectTimeout(5.seconds))'
expect "connectTls is connect with tls = " "$c" 'connectTcp(Dial("example.com", 443), tls = TlsConfig.Default) { val it = this; it.close() }'
expect "transport takes a Dial, and LOW_LATENCY is the default config: no-delay is always on" "$c" 'val t = TcpConnection.transport(Dial("broker", 1883))'
expect "a config constructor is Default" "$c" 'val c = TransportConfig.Default'
expect "a host-first call is connectTcp too" "$c" 'val already = connectTcp(Dial("example.com", 7000))'
expect "a call with no block needs an owner, said above it" "$c" '// TODO(migrate alpha09): this call has no block, so it needs an owner: call it on a ConnectionScope; see "The connection owner" in the alpha09 migration guide'
expect "a string is left alone" "$c" 'ClientSocket.connect(7000, \"in a string\")'
expect "the Outcome import" "$c" 'import com.ditchoom.outcome.orReturn'
expect "the connectTcp import" "$c" 'import com.ditchoom.tcp.connectTcp'
expect "the Dial import" "$c" 'import com.ditchoom.address.Dial'
expect "an unclear order stays, with a TODO naming the guide section" "$c" '// TODO(migrate alpha09): TcpConnection.connect: cannot tell the host from the port here; write connectTcp(Dial(host, port), ..) by hand, see "Typed dial and bind" in the alpha09 migration guide'
expect "the unclear call is unchanged" "$c" 'val unclear = TcpConnection.connect(a, b)'
expect "an unclear order is reported" "$out" "C.kt:13: by hand: ClientSocket.connect: cannot tell the host from the port here"
expect "connectTls is reported" "$out" "connectTls: TLS is the tls argument of connectTcp now"
expect "a deleted TlsConfig alias is its Default" "$c" 'val tls = TlsConfig.Default'
expect "ServerSocket.allocate is reported with bindTcp" "$out" "by hand: ServerSocket.allocate(: use bindTcp(BindTo.anyAddress(Port(port))) { serve { } }"
expect "an IoTuning size is a with… call" "$c" 'val io = IoTuning.Default.withReadBufferSize(4096)'
expect "an IoTuning no-delay flag that is on is just dropped" "$c" 'val nagle = IoTuning.Default'
if grep -q "tcpNoDelay = true" <<<"$out"; then echo "FAIL: no-delay on is reported"; fails=$((fails + 1)); fi
t=$(cat "$tmp/app/src/T.kt")
expect "TCP connect: a block form" "$t" 'val text = connectTcp(Dial("example.com", 80), config) { read { readString() } }'
expect "TCP connect: the alpha08 Outcome chain is not doubled" "$t" '.orReturn { return Outcome.failed(it) }'
expect "TCP connect: host and port in variables of known order" "$t" 'connectTcp(Dial(host, port)) { close() }'
expect "TCP connect: TLS leaves the config for an argument, no-delay is dropped" "$t" 'connectTcp(Dial("example.com", 443), TransportConfig.Default.withConnectTimeout(5.seconds), tls = TlsConfig.Default) { close() }'
expect "TCP connect: a network seam leaves a TODO" "$t" '// TODO(migrate alpha09): the config'"'"'s network seam is no longer a config setting; see "TCP and TLS settings are arguments" in the alpha09 migration guide'
expect "TCP connect: the seam call is still a connect" "$t" 'connectTcp(Dial("example.com", 443)) { close() }'
expect "TCP connect: a call over many lines" "$t" 'connectTcp(Dial("example.com", 443), config) { close() }'
expect "TCP connect: no block needs an owner" "$t" 'connectTcp(Dial("example.com", 80), config)'
expect "TCP transport takes a Dial" "$t" 'val t = TcpConnection.transport(Dial("example.com", 443), config)'
expect "TCP transport already with a Dial stays" "$t" 'val u = TcpConnection.transport(Dial("example.com", 443), config)'
expect "TCP bind: a port" "$t" 'bindTcp(BindTo.anyAddress(Port(7000)), config) { serve { readEach { write(this) } } }'
expect "TCP bind: port 0 is Ephemeral" "$t" 'bindTcp(BindTo.Ephemeral) { serve { } }'
expect "TCP bind: a backlog" "$t" 'bindTcp(BindTo.anyAddress(Port(port)), backlog = Backlog.AtMost(128)) { serve { } }'
expect "TCP bind: a port in a variable may be 0" "$t" '// TODO(migrate alpha09): the port is a variable and Port(..) refuses 0: if it can be 0, say BindTo.Ephemeral'
expect "TCP bind: server TLS is the tls argument" "$t" 'bindTcp(BindTo.anyAddress(Port(8443)), tls = tlsServer) { serve { } }'
expect "TCP bind: the loopback address" "$t" 'bindTcp(BindTo.loopback(Port(9000))) { serve { } }'
expect "TCP bind: a host name stays, with a TODO" "$t" 'TcpListener.bind(9001, host = "example.com") { serve { } }'
expect "TCP bind: a host name TODO" "$t" '// TODO(migrate alpha09): TcpListener.bind: a bind to the host name "example.com"'
expect "TCP bind: a host variable stays, with a TODO" "$t" '// TODO(migrate alpha09): TcpListener.bind: a bind to bindHost: its address is not in the text'
expect "TCP bind: the imports" "$t" 'import com.ditchoom.tcp.bindTcp'
expect "a TLS setting held in a config is a TODO" "$t" '// TODO(migrate alpha09): withTls is not a TransportConfig setting any more: TLS and the TCP options are arguments of connectTcp and bindTcp; see "TCP and TLS settings are arguments" in the alpha09 migration guide'
expect "a TLS field of the config constructor is dropped with a TODO" "$t" '// TODO(migrate alpha09): the tls argument of TransportConfig moved: the tls argument of connectTcp (a TlsConfig) or bindTcp (a TlsServerConfig)'
expect "a TLS setting is reported where it is" "$out" "T.kt:36: by hand: .withTls(: TLS is the tls argument of connectTcp (a TlsConfig)"
expect "a TLS field of the config constructor is reported" "$out" "T.kt:37: by hand: TransportConfig(tls = TlsConfig.Default): moved, the tls argument of connectTcp"
if cat "$tmp/app/src/T.kt" "$tmp/app/src/N.kt" "$tmp/app/src/C.kt" <<<"$out" | grep -qiw 'reach'; then echo "FAIL: the output names a reach argument"; fails=$((fails + 1)); fi
n=$(cat "$tmp/app/src/N.kt")
expect "QUIC connect: host and port" "$n" 'connectQuic(Quiche, Dial("example.com", 443), Alpn("myproto")) { close() }'
expect "QUIC connect: variables, options named" "$n" 'connectQuic(Quiche, Dial(host, port), Alpn("myproto"), options = options) { close() }'
expect "QUIC connect: a QuicPeer.Named is a Dial" "$n" 'connectQuic(Quiche, Dial("example.com", 443), Alpn("myproto")) { close() }'
expect "QUIC connect: a QuicPeer variable stays, with a TODO" "$n" '// TODO(migrate alpha09): QuicConnection.connect: a host and port, or a QuicPeer in a variable (a Dial now)'
expect "QUIC connect: the peer call is unchanged" "$n" 'QuicConnection.connect(Quiche, peer, Alpn("myproto")) { close() }'
expect "QUIC bind" "$n" 'bindQuic(Quiche, BindTo.anyAddress(Port(4433)), Alpn("myproto"), tls) { serve { } }'
expect "QUIC bind: a host and options" "$n" 'bindQuic(Quiche, BindTo.loopback(Port(4433)), Alpn("myproto"), tls, options = options) { serve { } }'
expect "HTTP/3 connect: a port" "$n" 'connectHttp3(Quiche, Origin.Https("example.com", 443)) { request(r) }'
expect "HTTP/3 connect: the default port" "$n" 'connectHttp3(Quiche, Origin.Https("example.com")) { request(r) }'
expect "HTTP/3 bind" "$n" 'bindHttp3(Quiche, tls, at = BindTo.anyAddress(Port(4433)), onRequest = { }) { awaitCancellation() }'
expect "WebTransport takes a Url.Https" "$n" 'connectWebTransport(Url.Https("https://example.com:4433/wt")) { close() }'
expect "a Url.Https is left alone" "$n" 'connectWebTransport(Url.Https("https://example.com/wt")) { close() }'
expect "QuicPeer.Named is a Dial anywhere" "$n" 'val d = Dial("example.com", 443)'
expect "the QUIC imports" "$n" 'import com.ditchoom.quic.connectQuic'
expect "the HTTP/3 imports" "$n" 'import com.ditchoom.http.h3.client.connectHttp3'
expect "the Origin import" "$n" 'import com.ditchoom.http.Origin'
q=$(cat "$tmp/app/src/Q.kt")
expect "QuicOptions' settings are with… calls" "$q" 'val o = QuicClientOptions.Default.withDatagrams(DatagramSupport.Enabled())'
expect "the ALPN is reported as moved to the connect" "$out" "Q.kt:6: by hand: QuicOptions(applicationProtocols = listOf(ApplicationProtocol.Http3)): moved, the connect or bind's Alpn"
expect "a copy of QuicOptions is with… calls" "$q" 'val d = o.withIdleTimeout(5.seconds)'
expect "another type's copy stays" "$q" 'val p = point.copy(x = 1)'
expect "handleConnections is serve, its parameter the receiver" "$q" 'listener.serve { val connection = this; connection.close() }'
expect "a QuicOptions Boolean is reported with its type" "$out" "Q.kt:11: by hand: .withVerifyPeer(: use .withCertificateCheck(QuicCertificateCheck.Skipped) for false"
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
expect "FailureKind has other cases" "$out" "G.kt:7: by hand: com.ditchoom.sansio.FailureKind: use com.ditchoom.outcome.FailureKind"
expect "HttpFailure is reported at its import" "$out" "G.kt:10: by hand: com.ditchoom.http.HttpFailure: use com.ditchoom.outcome.Failure"
expect "HttpException is gone" "$out" "G.kt:11: by hand: com.ditchoom.http.client.HttpException: deleted: a call answers an Outcome and never throws"
expect "a leaf of HttpFailure names its successor" "$out" "G.kt:18: by hand: HttpFailure.Unavailable.Later: use com.ditchoom.http.AnsweredLater(status, hint, evidence)"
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
u=$(cat "$tmp/app/src/U.kt")
expect "Unfinished moved to sansio" "$u" "import com.ditchoom.sansio.Unfinished"
expect "UnfinishedWhy moved to sansio" "$u" "import com.ditchoom.sansio.UnfinishedWhy"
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

# alpha20: opening a UDP socket and what a dial that failed answers have other words. A pure rename is made, where the shape changed too it is said.
mkdir -p "$tmp/udp"
cat > "$tmp/udp/U.kt" <<'K'
package app

import com.ditchoom.transport.Unreachable
import com.ditchoom.udp.UdpBindError
import com.ditchoom.udp.UdpNotBound
import com.ditchoom.udp.UdpNotConnected
import com.ditchoom.udp.connectUdp

suspend fun open(owner: ConnectionScope) {
    owner.connectUdp(Dial("h", 9)).fold({ }, { if (it is Unreachable) println(it.why) })
    connectUdp(Dial("h", 9)) { send(hello) }
    val kept = "connectUdp Unreachable"
    val other = DatagramSendError.Unreachable(65)
}
K
udp_out=$(python3 "$root/scripts/reorg/migrate-consumer.py" "$tmp/udp") || true
u=$(cat "$tmp/udp/U.kt")
expect "openUdp is imported" "$u" "import com.ditchoom.udp.openUdp"
expect "a connectUdp on an owner is openUdp, and Unreachable NotOpened" "$u" '    owner.openUdp(Dial("h", 9)).fold({ }, { if (it is NotOpened) println(it.why) })'
expect "a connectUdp of its own is openUdp" "$u" '    openUdp(Dial("h", 9)) { send(hello) }'
expect "the text of a string stays" "$u" 'val kept = "connectUdp Unreachable"'
expect "another type's Unreachable stays" "$u" 'DatagramSendError.Unreachable(65)'
expect "UdpNotConnected names its successor" "$udp_out" "U.kt:6: by hand: com.ditchoom.udp.UdpNotConnected: use com.ditchoom.transport.NotOpened"
expect "UdpNotBound names its successor" "$udp_out" "U.kt:5: by hand: com.ditchoom.udp.UdpNotBound: use com.ditchoom.transport.NotBound"
expect "UdpBindError names its successor" "$udp_out" "U.kt:4: by hand: com.ditchoom.udp.UdpBindError: use com.ditchoom.transport.TransportFailure"
expect "a second run changes nothing in the UDP code" "$(python3 "$root/scripts/reorg/migrate-consumer.py" "$tmp/udp" || true)" "0 lines changed"

# alpha20: names that only changed their word (durability levels, WebTransport's protocol, a datagram that found no path, the group's hop limit).
mkdir -p "$tmp/wd"
cat > "$tmp/wd/W.kt" <<'K'
package app

import com.ditchoom.file.Durability
import com.ditchoom.io.datagram.DatagramDrop
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.webtransport.WebTransportFailure
import com.ditchoom.webtransport.WebTransportOptions
import com.ditchoom.webtransport.WebTransportSubprotocol

suspend fun words(file: FileWriter, group: MulticastDatagramChannel, session: WebTransportSession, offer: WebTransportOffer) {
    file.sync(Durability.Flushed)
    file.sync(Durability.None)
    group.setTimeToLive(hops)
    val options = WebTransportOptions.Default.withSubprotocols(listOf("chat"))
    val chosen: WebTransportSubprotocol = session.subprotocol
    val asked = offer.offeredSubprotocols
    val answer = WebTransportAnswer.Default.withSubprotocol("chat")
    if (send(x) == DatagramSend.Dropped.PathGone) println("setTimeToLive subprotocol")
    when (drop) { DatagramDrop.PathGone -> Unit; else -> Unit }
    val mismatch = failure is WebTransportFailure.SubprotocolMismatch
}
K
mkdir -p "$tmp/wd2"
cat > "$tmp/wd2/Socket.kt" <<'K'
package app

import okhttp3.WebSocket

fun other(socket: WebSocket) = socket.subprotocol

fun ask(request: WsRequest) = request.withSubprotocol("mqtt").withSubprotocols(listOf("chat"))
K
cp "$tmp/wd2/Socket.kt" "$tmp/Socket.before"
mkdir -p "$tmp/wd3"
cat > "$tmp/wd3/N.kt" <<'K'
package app

import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.ScriptedNetworkMonitor

fun forget() = NetworkMonitor.resetProcessDefaultForTesting()
K
n_out=$(python3 "$root/scripts/reorg/migrate-consumer.py" "$tmp/wd3") || true
expect "alpha19: the scripted monitor is the test kit's" "$(cat "$tmp/wd3/N.kt")" 'import com.ditchoom.testkit.ScriptedNetworkMonitor'
expect "alpha19: forgetting the installed monitor is reported" "$n_out" 'forgetInstalledNetworkMonitor()'
wd_out=$(python3 "$root/scripts/reorg/migrate-consumer.py" "$tmp/wd") || true
python3 "$root/scripts/reorg/migrate-consumer.py" "$tmp/wd2" >/dev/null || true
w=$(cat "$tmp/wd/W.kt")
expect "Durability.Flushed is OnDisk" "$w" '    file.sync(Durability.OnDisk)'
expect "Durability.None is InSystem" "$w" '    file.sync(Durability.InSystem)'
expect "setTimeToLive is setHopLimit" "$w" '    group.setHopLimit(hops)'
expect "withSubprotocols is withProtocols" "$w" 'WebTransportOptions.Default.withProtocols(listOf("chat"))'
expect "the import and the type follow" "$w" 'import com.ditchoom.webtransport.WebTransportProtocol'
expect "the property of a session is protocol" "$w" 'val chosen: WebTransportProtocol = session.protocol'
expect "offeredSubprotocols is offeredProtocols" "$w" 'offer.offeredProtocols'
expect "withSubprotocol is withProtocol" "$w" 'WebTransportAnswer.Default.withProtocol("chat")'
expect "a dropped datagram is Unreachable, a string's text stays" "$w" 'DatagramSend.Dropped.Unreachable) println("setTimeToLive subprotocol")'
expect "a drop reason is DatagramDrop.Unreachable" "$w" 'DatagramDrop.Unreachable -> Unit'
expect "a failure case follows" "$w" 'WebTransportFailure.ProtocolMismatch'
cmp -s "$tmp/Socket.before" "$tmp/wd2/Socket.kt" && echo "ok: WebSocket's subprotocol is left alone" || { echo "FAIL: WebSocket's subprotocol was changed"; fails=$((fails + 1)); }
expect "a second run changes nothing in the words" "$(python3 "$root/scripts/reorg/migrate-consumer.py" "$tmp/wd" || true)" "0 lines changed"

# alpha20: one ConnectionArrival for a TCP and a QUIC server, why no stream was opened is a type of its own, and types nothing ever made are gone.
mkdir -p "$tmp/pm"
cat > "$tmp/pm/P.kt" <<'K'
package app

import com.ditchoom.io.StreamOpen
import com.ditchoom.quic.QuicArrival
import com.ditchoom.tcp.TcpDelivery
import com.ditchoom.webtransport.WebTransportStreamDelivery

fun groupOf(arrival: QuicArrival): ConnectionScope = groups.getValue(arrival.number)

fun say(opened: StreamOpen<QuicStream>) =
    when (opened) {
        is StreamOpen.Opened -> "opened"
        StreamOpen.NotOpened.DeadlinePassed -> "StreamOpen.NotOpened"
        is StreamOpen.NotOpened -> "$opened"
    }

fun identity(fault: TlsIdentityFault) = fault == TlsIdentityFault.ClientIdentityUnsupported
K
cat > "$tmp/pm/T.kt" <<'K'
package app

import com.ditchoom.tcp.Accept

fun groupOf(accept: Accept): ConnectionScope = groups.getValue(accept.number)
K
pm_out=$(python3 "$root/scripts/reorg/migrate-consumer.py" "$tmp/pm") || true
pm=$(cat "$tmp/pm/P.kt")
expect "QuicArrival is ConnectionArrival" "$pm" "fun groupOf(arrival: ConnectionArrival)"
expect "so is its import" "$pm" "import com.ditchoom.transport.ConnectionArrival"
expect "Accept is ConnectionArrival" "$(cat "$tmp/pm/T.kt")" "fun groupOf(accept: ConnectionArrival)"
expect "a stream that was not opened" "$pm" "        is com.ditchoom.io.StreamNotOpened ->"
expect "and each case of it" "$pm" "        com.ditchoom.io.StreamNotOpened.DeadlinePassed ->"
expect "TcpDelivery is said to be gone" "$pm_out" "P.kt:5: by hand: com.ditchoom.tcp.TcpDelivery: deleted in alpha20"
expect "WebTransportStreamDelivery is said to be gone" "$pm_out" "P.kt:6: by hand: com.ditchoom.webtransport.WebTransportStreamDelivery: deleted in alpha20"
expect "ClientIdentityUnsupported is said to be gone" "$pm_out" "P.kt:17: by hand: TlsIdentityFault.ClientIdentityUnsupported: deleted in alpha20"
expect "a second run changes nothing in these names" "$(python3 "$root/scripts/reorg/migrate-consumer.py" "$tmp/pm" || true)" "0 lines changed"

# alpha20: MigrationPolicy is two types, one for each side. Automatic is rewritten; Manual and Forbidden mean one thing on a client and another on a server, so they are said.
mkdir -p "$tmp/mg"
cat > "$tmp/mg/M.kt" <<'K'
package app

import com.ditchoom.quic.MigrationPolicy

fun options() {
    val follows = QuicClientOptions.Default.withMigration(MigrationPolicy.Automatic)
    val stays = QuicClientOptions.Default.withMigration(MigrationPolicy.Manual)
    val keeps = QuicServerOptions.Default.withMigration(MigrationPolicy.Forbidden)
}
K
mg_out=$(python3 "$root/scripts/reorg/migrate-consumer.py" "$tmp/mg") || true
mg=$(cat "$tmp/mg/M.kt")
expect "Automatic is WhenPossible" "$mg" 'withMigration(ClientMigration.WhenPossible)'
expect "the type is said to be gone" "$mg_out" "M.kt:3: by hand: com.ditchoom.quic.MigrationPolicy: deleted in alpha20: ClientMigration"
expect "Manual is said, for a client and a server differ" "$mg_out" "M.kt:7: by hand: MigrationPolicy.Manual: a client's: ClientMigration.Never; a server's: ServerMigration.Allowed"
expect "Forbidden is said too" "$mg_out" "M.kt:8: by hand: MigrationPolicy.Forbidden: a client's: ClientMigration.Never"

# No-delay is no setting any more (TCP always sends at once): every old way to ask for it migrates to code without it, and only
# turning it off, which no longer exists, is said in the report.
mkdir -p "$tmp/nd"
cat > "$tmp/nd/N.kt" <<'K'
package nd

suspend fun f(s: Sock, io: IoTuning) {
    TcpConnection.connect("h", 443, TransportConfig.Default.withNoDelay()) { close() }
    TcpConnection.connect("h", 443, TransportConfig.Default.withNoDelay().withTls(TlsConfig.Default)) { close() }
    TcpConnection.connect("h", 443, TransportConfig.Default.withTls(TlsConfig.Default).withNoDelay().withConnectTimeout(5.seconds)) { close() }
    TcpConnection.connect("h", 443, TransportConfig.Default.withConnectTimeout(5.seconds).withNoDelay()) { close() }
    TcpConnection.connect("h", 443, TransportConfig.Default
        .withNoDelay()
        .withConnectTimeout(5.seconds)) { close() }
    TcpConnection.connect("h", 443, TransportConfig.tlsDefault) { close() }
    TcpConnection.connect("h", 443, TransportConfig.tlsInsecure) { close() }
    TcpListener.bind(80, TransportConfig.LOW_LATENCY) { serve { } }
    val shared = TransportConfig.LOW_LATENCY
    val a = IoTuning(tcpNoDelay = true, readBufferSize = 4096)
    val b = io.copy(tcpNoDelay = true)
    val c = TransportConfig.Default.withNoDelay().withConnectTimeout(1.seconds)
    s.setNoDelay(true)
    val kept = "a.withNoDelay()" // .withNoDelay()
}
K
cat > "$tmp/nd/Off.kt" <<'K'
package nd

suspend fun off(s: Sock, io: IoTuning) {
    TcpConnection.connect("h", 443, TransportConfig.Default.withNoDelay(false)) { close() }
    val a = IoTuning(tcpNoDelay = false)
    val b = io.copy(tcpNoDelay = false)
    s.setNoDelay(false)
}
K
cat > "$tmp/nd/Alpha.kt" <<'K'
package nd

suspend fun alpha() {
    connectTcp(Dial("h", 1), options = TcpOptions.Default.withNoDelay()) { close() }
    connectTcp(Dial("h", 1), TransportConfig.Default, options = TcpOptions.Default.withNoDelay(), tls = x) { close() }
    connectTcp(
        Dial("h", 1),
        tls = x,
        options = TcpOptions.Default.withNoDelay(),
    ) { close() }
    bindTcp(BindTo.Ephemeral, options = TcpOptions.Default.withNoDelay(), backlog = Backlog.AtMost.of(8)) { serve { } }
    connectTcp(Dial("h", 1), options = TcpOptions.Default.withNoDelay().withKeepAlive()) { close() }
    connectTcp(Dial("h", 1), options = TcpOptions.Default.withKeepAlive().withNoDelay()) { close() }
    val o = TcpOptions.Default.withNoDelay()
    val o2 = TcpOptions.Default.withKeepAlive().withNoDelay().withReuseAddress()
}
K
nd_out=$(python3 "$root/scripts/reorg/migrate-consumer.py" "$tmp/nd") || true
n=$(cat "$tmp/nd/N.kt"); o=$(cat "$tmp/nd/Off.kt"); al=$(cat "$tmp/nd/Alpha.kt")
expect "no-delay as the only option: the connect has no option" "$n" '    connectTcp(Dial("h", 443)) { close() }'
expect "no-delay first in a chain" "$n" 'connectTcp(Dial("h", 443), tls = TlsConfig.Default) { close() }'
expect "no-delay in the middle of a chain" "$n" 'connectTcp(Dial("h", 443), TransportConfig.Default.withConnectTimeout(5.seconds), tls = TlsConfig.Default) { close() }'
expect "no-delay last in a chain" "$n" 'connectTcp(Dial("h", 443), TransportConfig.Default.withConnectTimeout(5.seconds)) { close() }'
expect "no-delay on its own line in a chain" "$n" '        .withConnectTimeout(5.seconds)) { close() }'
expect "tlsDefault is a tls argument only" "$n" 'connectTcp(Dial("h", 443), tls = TlsConfig.Default) { close() }'
expect "tlsInsecure is a tls argument only" "$n" 'connectTcp(Dial("h", 443), tls = TlsConfig.Insecure) { close() }'
expect "LOW_LATENCY in a bind is the default config" "$n" 'bindTcp(BindTo.anyAddress(Port(80))) { serve { } }'
expect "LOW_LATENCY held in a val is the default config" "$n" 'val shared = TransportConfig.Default'
expect "IoTuning(tcpNoDelay = true) keeps its other settings" "$n" 'val a = IoTuning.Default.withReadBufferSize(4096)'
expect "copy(tcpNoDelay = true) is the receiver" "$n" 'val b = io'
expect "no-delay in a config held elsewhere is dropped" "$n" 'val c = TransportConfig.Default.withConnectTimeout(1.seconds)'
expect "a statement setNoDelay(true) is gone" "$n" 'val kept = "a.withNoDelay()" // .withNoDelay()'
if grep -qiE 'NoDelay\(\)|LOW_LATENCY|setNoDelay|TcpOptions' <<<"$(grep -v 'val kept' <<<"$n")"; then echo "FAIL: no-delay or TcpOptions left in the migrated sample"; fails=$((fails + 1)); fi
if grep -F "N.kt:" <<<"$nd_out" | grep -qi 'turned off'; then echo "FAIL: no-delay on is reported as off"; fails=$((fails + 1)); fi
expect "explicit off: the config's withNoDelay(false) is reported" "$nd_out" "Off.kt:4: by hand: no-delay can no longer be turned off"
expect "explicit off: IoTuning(tcpNoDelay = false) is reported" "$nd_out" "by hand: IoTuning(tcpNoDelay = false): no-delay can no longer be turned off"
expect "explicit off: copy(tcpNoDelay = false) is reported" "$nd_out" "by hand: IoTuning.copy(tcpNoDelay = false): no-delay can no longer be turned off"
expect "explicit off: setNoDelay(false) is reported" "$nd_out" "Off.kt:7: by hand: no-delay can no longer be turned off"
expect "explicit off: the connect has no option left" "$o" '    connectTcp(Dial("h", 443)) { close() }'
expect "alpha API: an options argument of only no-delay goes" "$al" '    connectTcp(Dial("h", 1)) { close() }'
expect "alpha API: other arguments stay" "$al" '    connectTcp(Dial("h", 1), TransportConfig.Default, tls = x) { close() }'
expect "alpha API: a line of its own goes" "$al" '        tls = x,
    ) { close() }'
expect "alpha API: a bind keeps its backlog" "$al" 'bindTcp(BindTo.Ephemeral, backlog = Backlog.AtMost.of(8)) { serve { } }'
expect "alpha API: no-delay first before another option" "$al" 'connectTcp(Dial("h", 1), options = TcpOptions.Default.withKeepAlive()) { close() }'
expect "alpha API: a held TcpOptions is the default" "$al" '    val o = TcpOptions.Default'
expect "alpha API: no-delay in the middle of options" "$al" 'val o2 = TcpOptions.Default.withKeepAlive().withReuseAddress()'
if grep 'Alpha.kt' <<<"$nd_out" | grep -qi 'no-delay'; then echo "FAIL: an alpha no-delay (on) is reported"; fails=$((fails + 1)); fi
expect "a second run changes nothing in no-delay code" "$(python3 "$root/scripts/reorg/migrate-consumer.py" "$tmp/nd" || true)" "0 lines changed"

# alpha20: write(value, codec) is queue(value, codec). The old text still compiles and means the other thing, so the tool says what it cannot tell.
mkdir -p "$tmp/qw"
cat > "$tmp/qw/Sends.kt" <<'K'
package app

import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.io.flush
import com.ditchoom.io.write

object Wire : Codec<Reading>
class Sized(val size: Int) : Codec<Int>
object Head : Encoder<Reading>

suspend fun <T> all(out: ByteOut, reading: Reading, codec: Codec<T>, encoder: Encoder<T>, given: Any, bytes: ReadBuffer, writePolicy: Deadline, text: T) {
    out.write(text, codec)
    out.write(reading, ReadingCodec)
    out.write(
        Reading(1, "write(reading, ReadingCodec)"),
        Wire,
        Deadline.Within(5.seconds),
    )
    write(7, Sized(4)).orReturn { return }
    out.write(value = reading, codec = given.codec)
    out.write(text, encoder)
    out.write(reading, Head)
    out.write(reading, ReadingEncoder)
    out.write(bytes, writePolicy)
    out.write(bytes, Deadline.UntilClosed)
    out.write(bytes, SendEnd.Finish)
    out.write(bytes)
    out.write { writeInt(1) }
    out.write(reading, given)
    out.write(reading, pick())
    out.flush()
}

suspend fun write(value: Reading, codec: ReadingCodec) = Unit
K
cat > "$tmp/qw/OnlyQueues.kt" <<'K'
package app

import com.ditchoom.io.write

suspend fun one(out: ByteOut, reading: Reading) = out.write(reading, ReadingCodec)
K
cat > "$tmp/qw/NotOurs.kt" <<'K'
package app

import okio.write

fun one(out: Sink, reading: Reading) = out.write(reading, ReadingCodec)
K
cat > "$tmp/qw/Migrated.kt" <<'K'
package app

import com.ditchoom.io.queue
import com.ditchoom.io.write

suspend fun last(out: ByteOut, reading: Reading) = out.write(reading, ReadingCodec)
K
cp "$tmp/qw/NotOurs.kt" "$tmp/NotOurs.before"; cp "$tmp/qw/Migrated.kt" "$tmp/Migrated.before"
q_out=$(python3 "$root/scripts/reorg/migrate-consumer.py" "$tmp/qw" || true)
sends=$(cat "$tmp/qw/Sends.kt")
expect "queue: a parameter declared a Codec" "$sends" '    out.queue(text, codec)'
expect "queue: a name that says it is a codec" "$sends" '    out.queue(reading, ReadingCodec)'
expect "queue: over many lines, with a bound; a string's text is left" "$(tr '\n' '~' <<<"$sends")" '    out.queue(~        Reading(1, "write(reading, ReadingCodec)"),~        Wire,~'
expect "queue: a class of the file, made in the call" "$sends" '    queue(7, Sized(4)).orReturn { return }'
expect "queue: the argument's own name" "$sends" '    out.queue(value = reading, codec = given.codec)'
expect "queue: its import" "$sends" 'import com.ditchoom.io.queue'
for kept in 'out.write(text, encoder)' 'out.write(reading, Head)' 'out.write(reading, ReadingEncoder)' 'out.write(bytes, writePolicy)' 'out.write(bytes, Deadline.UntilClosed)' \
    'out.write(bytes, SendEnd.Finish)' 'out.write(bytes)' 'out.write { writeInt(1) }' 'suspend fun write(value: Reading, codec: ReadingCodec)' 'import com.ditchoom.io.write'; do
    expect "queue: left alone: $kept" "$sends" "$kept"
done
expect "queue: a second argument nothing says the type of is reported" "$q_out" 'Sends.kt:31: by hand: write(…, given): queue(value, codec) if this is a Codec'
expect "queue: so is the answer of a call" "$q_out" 'Sends.kt:32: by hand: write(…, pick()): queue(value, codec) if this is a Codec'
expect "queue: nothing else is reported" "$q_out" ', 2 to do by hand'
expect "queue: an import nobody uses any more goes" "$(tr '\n' '~' < "$tmp/qw/OnlyQueues.kt")" 'package app~~import com.ditchoom.io.queue~~suspend fun one(out: ByteOut, reading: Reading) = out.queue(reading, ReadingCodec)'
cmp -s "$tmp/NotOurs.before" "$tmp/qw/NotOurs.kt" && echo "ok: queue: another library's write is left alone" || { echo "FAIL: another library's write was changed"; fails=$((fails + 1)); }
cmp -s "$tmp/Migrated.before" "$tmp/qw/Migrated.kt" && echo "ok: queue: a file that knows queue is left alone" || { echo "FAIL: a write of alpha20 was changed"; fails=$((fails + 1)); }
expect "queue: a second run changes nothing" "$(python3 "$root/scripts/reorg/migrate-consumer.py" "$tmp/qw" || true)" "0 lines changed, 0 to do by hand"

# THE GUARD for this kind of fault: what the tool writes names only members the current ABI dumps have. (1) every
# `TcpOptions.Default.withX` / `TcpOption.X` its sources and its map spell, (2) every one it wrote into the sample above.
abi="$root/tcp/api/macos/jvm/tcp.api"
written=$(cat "$tmp"/nd/*.kt "$tmp/app/src"/*.kt; cat "$root"/scripts/reorg/kotlin_opens.py "$root"/scripts/reorg/kotlin_calls.py "$root"/scripts/reorg/l2-typed-params.py "$root"/scripts/reorg/l2-wrap-chains.py "$root"/docs/migration/5.0-reorg.tsv)
unknown=""
for m in $(grep -oE 'TcpOptions\.Default(\.with[A-Za-z]+\()+' <<<"$written" | grep -oE 'with[A-Za-z]+' | sort -u); do
    grep -qE "public final fun $m[- ]" "$abi" || unknown="$unknown TcpOptions.$m"
done
for e in $(grep -oE 'TcpOption\.[A-Z][A-Za-z]+' <<<"$written" | sort -u); do
    grep -qF "static final field ${e#TcpOption.} Lcom/ditchoom/tcp/TcpOption;" "$abi" || unknown="$unknown $e"
done
if [ -z "$unknown" ]; then echo "ok: the tool writes only TcpOptions members the ABI dump has"; else echo "FAIL: the tool writes members the ABI dump lacks:$unknown"; fails=$((fails + 1)); fi

# The map has an answer for every public type alpha05 had and 5.0 lacks (no network: the dumps are in git). A checkout
# without the tag cannot say, so it skips.
if git -C "$root" rev-parse -q --verify refs/tags/v5.0.0-alpha05 >/dev/null; then
    gaps=$(python3 "$root/scripts/reorg/api-gaps.py") && echo "ok: no alpha05 public type is missing from the map" || { echo "FAIL: alpha05 API with no row in 5.0-reorg.tsv:"; echo "$gaps"; fails=$((fails + 1)); }
else
    echo "skip: no v5.0.0-alpha05 tag in this checkout"
fi

[ "$fails" = 0 ] || { echo "$fails failed"; exit 1; }
