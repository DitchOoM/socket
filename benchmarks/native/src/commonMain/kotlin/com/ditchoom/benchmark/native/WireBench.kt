@file:OptIn(
    InternalSocketApi::class,
    ExperimentalDatagramApi::class,
    InternalIoApi::class,
    InternalDatagramLoopApi::class,
    com.ditchoom.sansio.EngineApi::class,
)

package com.ditchoom.benchmark.native

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.bindQuic
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.openStream
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.write
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.bindTcp
import com.ditchoom.tcp.connectTcp
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.udp.AnyPeerDatagramChannel
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.OnePeerDatagramChannel
import com.ditchoom.udp.UdpSocket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** What this file's connections and servers belong to: nothing ends it, each leaves it when it ends. */
private val tcpOwner = ConnectionScope(CoroutineScope(SupervisorJob()))

/**
 * Wire benchmarks: the client half of a pair whose server half is `knbench --serve` (any platform, another machine). The same
 * shapes as the loopback ones, so a number here and a number there differ by the network and the peer, not by the harness.
 * Baseline for the one-UDP-engine stages (docs/perf-log.md "UDP engine baseline"); every later stage reruns these.
 */
internal abstract class WireBench(
    name: String,
    kind: Kind,
    unitsPerOp: Int = 1,
    unit: String = "ops",
) : Bench(name, kind, unitsPerOp, unit)

internal fun Config.peer(): Pair<String, Int> = (host ?: error("--host is required")) to port

private val CONNECT = TransportConfig.Default.withConnectTimeout(60.seconds)

/** A client connection to the `--serve` process, held open by a parked coroutine until [close]. */
internal class RemoteQuic(
    private val config: Config,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val ready = CompletableDeferred<QuicConnection>()
    private val stop = CompletableDeferred<Unit>()

    init {
        val (host, port) = config.peer()
        scope.launch {
            try {
                connectQuic(Quiche, Dial(host, port), QuicLoopback.ALPN, QuicLoopback.OPTIONS, CONNECT) {
                    ready.complete(this)
                    stop.await()
                }.getOrElse {
                    ready.completeExceptionally(IllegalStateException("no connection to the server: $it"))
                    Unit
                }
            } catch (t: Throwable) {
                ready.completeExceptionally(t)
            }
        }
    }

    suspend fun connection(): QuicConnection = ready.await()

    fun close() {
        stop.complete(Unit)
        scope.cancel()
    }
}

private fun echoRequest(
    connection: QuicConnection,
    size: Int,
): PlatformBuffer {
    val request = connection.bufferFactory.allocate(size.bytes)
    request.writeByte(ECHO_MARKER)
    repeat(size - 1) { request.writeByte('r'.code.toByte()) }
    request.resetForRead()
    return request
}

/** [QuicBulk] against a remote server: 16 MiB a stream client to server in 64 KiB writes, the op ends at the server's FIN. */
internal class WireQuicBulk : WireBench("wireQuicBulk", Kind.Throughput, unitsPerOp = BULK_MIB, unit = "MiB") {
    private lateinit var remote: RemoteQuic
    private lateinit var client: QuicConnection
    private lateinit var chunk: PlatformBuffer

    override suspend fun setUp(config: Config) {
        remote = RemoteQuic(config)
        client = remote.connection()
        chunk = client.bufferFactory.allocate(CHUNK.bytes)
        repeat(CHUNK) { chunk.writeByte('D'.code.toByte()) }
    }

    override suspend fun tearDown() {
        // A set-up that failed has neither: its own failure is the one to report, not a missing property.
        if (::client.isInitialized) reportStats("bulk client", client)
        if (::chunk.isInitialized) chunk.freeIfNeeded()
        if (::remote.isInitialized) remote.close()
    }

    override suspend fun op() {
        client
            .openStream {
                repeat(BULK_MIB * (1024 * 1024 / CHUNK)) {
                    chunk.position(0)
                    chunk.setLimit(CHUNK)
                    send.writeBounded(chunk)
                }
                send.closeWrite()
                receive.readToEnd()
            }.getOrElse { error("no stream was opened: $it") }
    }

    private companion object {
        const val CHUNK = 64 * 1024
        const val BULK_MIB = 16
    }
}

/** One long-lived stream, [size] bytes echoed over the wire: the QUIC echo round trip, p50 and p99 of the op. */
internal class WireQuicRtt(
    private val size: Int,
) : WireBench("wireQuicRtt$size", Kind.Latency) {
    private lateinit var remote: RemoteQuic
    private lateinit var stream: QuicStream
    private lateinit var request: PlatformBuffer

    override suspend fun setUp(config: Config) {
        remote = RemoteQuic(config)
        val client = remote.connection()
        stream = client.openBenchStream()
        request = echoRequest(client, size)
    }

    override suspend fun tearDown() {
        stream.send.closeWrite()
        request.freeIfNeeded()
        remote.close()
    }

    override suspend fun op() {
        request.position(0)
        stream.send.writeBounded(request)
        stream.receive.readExactly(size)
    }
}

/**
 * Handshakes a second: an op is [parallel] connections made at once and closed again (the connect block returns when the
 * handshake is done). One client process, so on a fast peer this is the client's own cost as much as the pair's.
 */
internal class WireQuicHandshake(
    private val parallel: Int,
) : WireBench("wireQuicHandshake$parallel", Kind.Throughput, unitsPerOp = parallel, unit = "handshakes") {
    private lateinit var config: Config
    private var handshakes = 0

    override suspend fun setUp(config: Config) {
        this.config = config
    }

    override suspend fun tearDown() = Unit

    override suspend fun op() {
        if (parallel == 1) {
            handshake()
        } else {
            coroutineScope { List(parallel) { async(Dispatchers.Default) { handshake() } }.awaitAll() }
        }
    }

    private suspend fun handshake() {
        val (host, port) = config.peer()
        connectQuic(Quiche, Dial(host, port), QuicLoopback.ALPN, QuicLoopback.OPTIONS, CONNECT) {
            if (++handshakes % 50 == 1) reportStats("handshake #$handshakes", this)
        }.getOrElse { error("the handshake failed: $it") }
    }
}

/**
 * The many-peer cell: [peers] connections held open, each with one echo stream; an op is every peer's 64-byte round trip at the
 * same time (the later of them is the op's latency), so a server holding [peers] connections is asked for [peers] answers at once.
 * Opening the connections is the setup; the time it took is printed.
 */
internal class WireQuicPeers(
    private val peers: Int,
) : WireBench("wireQuicPeers$peers", Kind.Throughput, unitsPerOp = peers, unit = "rtts") {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val stop = CompletableDeferred<Unit>()
    private val streams = ArrayList<QuicStream>()
    private lateinit var request: PlatformBuffer

    override suspend fun setUp(config: Config) {
        val (host, port) = config.peer()
        val started = TimeSource.Monotonic.markNow()
        val opened = List(peers) { CompletableDeferred<QuicStream>() }
        for (slot in opened) {
            scope.launch {
                try {
                    connectQuic(Quiche, Dial(host, port), QuicLoopback.ALPN, QuicLoopback.OPTIONS, CONNECT) {
                        slot.complete(openBenchStream())
                        stop.await()
                    }.getOrElse {
                        slot.completeExceptionally(IllegalStateException("peer did not connect: $it"))
                        Unit
                    }
                } catch (t: Throwable) {
                    slot.completeExceptionally(t)
                }
            }
        }
        opened.forEach { streams += it.await() }
        println("# $peers peers connected in ${started.elapsedNow().inWholeMilliseconds} ms")
        request = BufferFactory.Default.allocate(SIZE.bytes)
        request.writeByte(ECHO_MARKER)
        repeat(SIZE - 1) { request.writeByte('r'.code.toByte()) }
        request.resetForRead()
    }

    override suspend fun tearDown() {
        stop.complete(Unit)
        scope.cancel()
        // setUp can fail before the request exists (a peer refused): its own failure is the one to report.
        if (::request.isInitialized) request.freeIfNeeded()
    }

    override suspend fun op() {
        coroutineScope {
            for (stream in streams) {
                launch(Dispatchers.Default) {
                    // One request buffer per peer would be a different benchmark: each writes its own copy of the same 64 bytes.
                    val own = BufferFactory.Default.allocate(SIZE.bytes)
                    own.writeByte(ECHO_MARKER)
                    repeat(SIZE - 1) { own.writeByte('r'.code.toByte()) }
                    own.resetForRead()
                    stream.send.writeBounded(own)
                    stream.receive.readExactly(SIZE)
                    own.freeIfNeeded()
                }
            }
        }
    }

    private companion object {
        const val SIZE = 64
    }
}

/** Plain UDP: [size] bytes sent to the server's echo and read back on one connected channel, one at a time. */
internal class WireUdpEcho(
    private val size: Int,
) : WireBench("wireUdpEcho$size", Kind.Latency) {
    private lateinit var client: OnePeerDatagramChannel
    private lateinit var request: PlatformBuffer
    private var lost = 0

    override suspend fun setUp(config: Config) {
        val (host, port) = config.peer()
        client = UdpSocket.connect(Dial.HostPort(Host(host), Port(port + 1)))
        request = BufferFactory.Default.allocate(size.bytes)
        repeat(size) { request.writeByte('u'.code.toByte()) }
        request.resetForRead()
    }

    override suspend fun tearDown() {
        client.close()
        request.freeIfNeeded()
        println("# wireUdpEcho$size lost=$lost")
    }

    override suspend fun op() {
        request.position(0)
        client.send(request)
        val got = withTimeoutOrNull(1.seconds) { client.receiveCopied() }
        if (got is CopiedReceive.Received) got.datagram.payload.freeIfNeeded() else lost++
    }
}

/** Plain UDP, [window] datagrams in flight: an op sends [window] and reads [window] echoes, so units a second is packets a second both ways. */
internal class WireUdpWindow(
    private val size: Int,
    private val window: Int,
) : WireBench("wireUdpWindow$size", Kind.Throughput, unitsPerOp = window, unit = "pkts") {
    private lateinit var client: OnePeerDatagramChannel
    private lateinit var request: PlatformBuffer
    private var lost = 0L

    override suspend fun setUp(config: Config) {
        val (host, port) = config.peer()
        client = UdpSocket.connect(Dial.HostPort(Host(host), Port(port + 1)))
        request = BufferFactory.Default.allocate(size.bytes)
        repeat(size) { request.writeByte('u'.code.toByte()) }
        request.resetForRead()
    }

    override suspend fun tearDown() {
        client.close()
        request.freeIfNeeded()
        println("# wireUdpWindow$size lost=$lost")
    }

    override suspend fun op() {
        repeat(window) {
            request.position(0)
            client.send(request)
        }
        var received = 0
        while (received < window) {
            val got = withTimeoutOrNull(1.seconds) { client.receiveCopied() }
            if (got is CopiedReceive.Received) {
                got.datagram.payload.freeIfNeeded()
                received++
            } else {
                lost += window - received
                break
            }
        }
    }
}

/** TCP bulk over the wire: 16 MiB a connection in 64 KiB writes to the server's sink, the op ends at its one-byte acknowledgement. */
internal class WireTcpBulk : WireBench("wireTcpBulk", Kind.Throughput, unitsPerOp = BULK_MIB, unit = "MiB") {
    private lateinit var client: TcpConnection
    private lateinit var chunk: PlatformBuffer

    override suspend fun setUp(config: Config) {
        val (host, port) = config.peer()
        client = tcpOwner.connectTcp(Dial(host, port + 2), ClientTls.Plaintext).orReturn { error("no tcp connection: $it") }
        chunk = BufferFactory.Default.allocate(CHUNK.bytes)
        repeat(CHUNK) { chunk.writeByte('D'.code.toByte()) }
    }

    override suspend fun tearDown() {
        client.close()
        chunk.freeIfNeeded()
    }

    override suspend fun op() {
        repeat(BULK_MIB * (1024 * 1024 / CHUNK)) {
            chunk.position(0)
            chunk.setLimit(CHUNK)
            client.write(chunk, Deadline.Within(IO_TIMEOUT)).orReturn { error("write failed: $it") }
        }
        client
            .read(Deadline.Within(IO_TIMEOUT)) {
                skip()
            }.fold({ }, { error("no acknowledgement: $it") })
    }

    private companion object {
        const val CHUNK = 64 * 1024
        const val BULK_MIB = 16
    }
}

/**
 * The far end of the wire benchmarks: a QUIC server on [bind]:[port] that echoes streams whose first byte is [ECHO_MARKER] and
 * drains the rest (what the loopback server does), and a plain UDP echo on [port] + 1. Runs until the process is killed.
 */
internal suspend fun serveWire(
    certDir: String,
    bind: String?,
    port: Int,
) {
    val tls = QuicTlsConfig.of(pemIdentity(certFile(certDir, "cert.crt"), certFile(certDir, "cert.key")))
    val host = bind ?: "::"
    coroutineScope {
        launch(Dispatchers.Default) {
            val tcp = tcpOwner.bindTcp(BindTo.at(IpAddress(bind ?: "::"), Port(port + 2)), ServerTls.Plaintext).orReturn { error("tcp not bound: $it") }
            tcp.serve {
                val peer = this
                var seen = 0L
                try {
                    while (true) {
                        val r =
                            peer.read(Deadline.Within(IO_TIMEOUT * 20)) {
                                val got = remaining
                                skip()
                                got
                            }
                        val got = r.fold({ it }, { break })
                        seen += got
                        while (seen >= TCP_ACK_EVERY) {
                            seen -= TCP_ACK_EVERY
                            val ack = BufferFactory.Default.allocate(1.bytes)
                            ack.writeByte(1)
                            ack.resetForRead()
                            peer.write(ack, Deadline.Within(IO_TIMEOUT)).orReturn { error("write failed: $it") }
                            ack.freeIfNeeded()
                        }
                    }
                } finally {
                    peer.close()
                }
            }
        }
        launch(Dispatchers.Default) { serveCodecEcho(bind, port + 3) }
        launch(Dispatchers.Default) {
            val echo: AnyPeerDatagramChannel = UdpSocket.bind(BindTo.at(IpAddress(bind ?: "::"), Port(port + 1)))
            while (true) {
                val got = echo.receiveCopied() as? CopiedReceive.Received ?: break
                val d = got.datagram
                echo.send(d.peer, d.payload)
                d.payload.freeIfNeeded()
            }
        }
        bindQuic(Quiche, BindTo.at(IpAddress(host), Port(port)), QuicLoopback.ALPN, tls, QuicLoopback.SERVER_OPTIONS) {
            val listener = this
            launch { listener.serve { acceptEachStream { sinkOrEcho(this) } } }
            println("KNB-SERVING quic=${listener.port.number} udp=${port + 1}")
            awaitCancellation()
        }.getOrElse { error("the server was not bound: $it") }
    }
}

private const val TCP_ACK_EVERY = 16L * 1024 * 1024

/** A diagnosis line (`# stats ...`): what the connection's own accounting says about loss and timeouts. Read by whoever runs the benchmark. */
internal suspend fun reportStats(
    tag: String,
    connection: QuicConnection,
) {
    val read = connection.stats()
    if (read !is com.ditchoom.quic.QuicStatsRead.Read) return
    val st = read.stats
    val path = st.paths.firstOrNull { it.use is com.ditchoom.quic.QuicPathUse.Carries }
    val roundTrip = path?.roundTrip as? com.ditchoom.quic.QuicRoundTrip.Measured
    println(
        "# stats $tag: sent=${st.packetsSent} recv=${st.packetsReceived} lost=${st.packetsLost} spurious=${st.packetsSpuriouslyLost} " +
            "retx=${st.packetsRetransmitted} pto=${path?.probeTimeouts} srtt=${roundTrip?.smoothed} minrtt=${roundTrip?.shortest} " +
            "cwnd=${path?.congestionWindowBytes} " +
            "mtu=${path?.pathMtuBytes} rate=${path?.deliveryRateBytesPerSecond}",
    )
}
