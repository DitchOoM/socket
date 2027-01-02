@file:OptIn(ExperimentalHttpApi::class, InternalSocketApi::class, InternalIoApi::class, EngineApi::class)

package com.ditchoom.benchmark.app

import android.app.Activity
import android.os.Bundle
import android.widget.TextView
import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.FrameSize
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.quic.Http3QuicOptions
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.decode.DeclaresDecodeCost
import com.ditchoom.io.decode.DecodeCost
import com.ditchoom.io.queue
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.ClientMigration
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamLimit
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.ServerMigration
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.bindQuic
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.openStream
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.write
import com.ditchoom.sansio.EngineApi
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.bindTcp
import com.ditchoom.tcp.connectTcp
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.TlsIdentity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.seconds

/** The launch extra that limits the workload to one first request ("tcp", "quic", "h1", "h2", "h3"); absent, the whole workload. */
internal const val SCENARIO = "scenario"

/** What this file's connections and servers belong to: nothing ends it, each leaves it when it ends. */
private val tcpOwner = ConnectionScope(CoroutineScope(SupervisorJob()))

/**
 * An application's first requests, then its steady state:
 *
 *  1. A loopback TCP server and one connection: the first 64-byte round trip.
 *  2. A loopback QUIC server: the handshake and the first 64-byte round trip on a stream.
 *  3. reportFullyDrawn(): time-to-full-display is therefore cold start through the first TCP and QUIC
 *     exchanges, which is what FirstRequestBenchmark compares with and without the baseline profile.
 *  4. [ROUNDS] more round trips on each (TCP 64 B, QUIC 64 B and 1 KiB on the stream, QUIC
 *     stream-per-request) and an app's file calls ([fileWorkload]), so the profile generator also records the steady-state code.
 *  5. What most apps do first, over TLS ([HttpWorkload]): HTTP/1.1, HTTP/2 and HTTP/3 calls, each a GET and a POST of a small JSON-like body
 *     answered by one, against servers of this process. Then "done".
 *
 * Every step is awaited and checked: a step that is not as expected ends the workload with "failed: ..." on the screen, which fails the
 * generation. The extra [SCENARIO] limits a launch to one first request ([Scenario]): FirstRequestBenchmark times a cold start through the
 * first TCP, QUIC or HTTP/2 request of its own, with and without the profile.
 */
class MainActivity : Activity() {
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        status = TextView(this).apply { text = "running" }
        setContentView(status)
        val scenario = Scenario.of(intent.getStringExtra(SCENARIO))
        thread(name = "workload") {
            val result = runCatching { runBlocking(Dispatchers.IO) { workload(scenario) } }
            runOnUiThread {
                status.text = result.fold({ "done" }, { "failed: $it" })
                // Reached only if the workload failed before its first requests completed.
                if (!fullyDrawn) reportFullyDrawn()
            }
        }
    }

    @Volatile private var fullyDrawn = false

    private fun firstRequestsDone() {
        runOnUiThread {
            fullyDrawn = true
            reportFullyDrawn()
        }
    }

    private suspend fun workload(scenario: Scenario) {
        when (scenario) {
            Scenario.All -> fullWorkload()
            Scenario.Tcp -> tcpFirstRequest()
            Scenario.Quic -> quicFirstRequest()
            Scenario.Http2 -> httpWorkload().run(Web.Http2, 0, ::firstRequestsDone)
            Scenario.Http3 -> httpWorkload().run(Web.Http3, 0, ::firstRequestsDone)
            Scenario.Http11 -> httpWorkload().run(Web.Http11, 0, ::firstRequestsDone)
        }
    }

    private fun httpWorkload() = HttpWorkload(tcpOwner, ::tlsIdentity, ::tlsConfig, HTTP3_OPTIONS, SERVER_OPTIONS)

    /** Only the first TCP round trip: a server, one connection, 64 bytes there and back. */
    private suspend fun tcpFirstRequest() =
        coroutineScope {
            val tcpServer = tcpOwner.bindTcp(BindTo.loopback(LocalPort.Ephemeral), ServerTls.Plaintext).orReturn { error("not bound: $it") }
            val tcpEcho = launch { tcpServer.serve { echo(this) } }
            val client =
                tcpOwner
                    .connectTcp(
                        Dial("127.0.0.1", tcpServer.port),
                        ClientTls.Plaintext,
                    ).orReturn { error("no connection: $it") }
            val request = filled(BufferFactory.Default, 64, ECHO)
            try {
                roundTrip(client, request)
                firstRequestsDone()
            } finally {
                request.freeIfNeeded()
                client.close(Shutdown.DEFAULT_WITHIN)
                tcpServer.stopAccepting()
                tcpEcho.cancel()
            }
        }

    /** Only the first QUIC exchange: a server, the handshake, one stream, 64 bytes there and back. */
    private suspend fun quicFirstRequest() =
        coroutineScope {
            bindQuic(Quiche, BindTo.loopback(LocalPort.Ephemeral), BENCH_ALPN, tlsConfig(), SERVER_OPTIONS) {
                val listener = this
                val quicEcho = launch { listener.serve { acceptEachStream { echoQuic(this) } } }
                try {
                    connectQuic(
                        Quiche,
                        Dial("127.0.0.1", listener.port),
                        BENCH_ALPN,
                        OPTIONS,
                        TransportConfig.Default.withConnectTimeout(30.seconds),
                    ) {
                        val stream = open().getOrElse { error("no stream was opened: $it") }
                        val small = filled(bufferFactory, 64, ECHO)
                        try {
                            roundTrip(stream, small)
                            firstRequestsDone()
                        } finally {
                            small.freeIfNeeded()
                            stream.send.closeWrite()
                        }
                    }.getOrElse { error("the QUIC connection was not made: $it") }
                } finally {
                    quicEcho.cancel()
                }
            }.getOrElse { error("the QUIC server was not served: $it") }
        }

    private suspend fun fullWorkload() =
        coroutineScope {
            val tcpServer = tcpOwner.bindTcp(BindTo.loopback(LocalPort.Ephemeral), ServerTls.Plaintext).orReturn { error("not bound: $it") }
            val tcpEcho = launch { tcpServer.serve { echo(this) } }
            val codecServer =
                tcpOwner
                    .bindTcp(
                        BindTo.loopback(LocalPort.Ephemeral),
                        ServerTls.Plaintext,
                    ).orReturn { error("not bound: $it") }
            val codecEcho = launch { codecServer.serve { echoFrames(this) } }
            val codecClient =
                tcpOwner
                    .connectTcp(
                        Dial("127.0.0.1", codecServer.port),
                        ClientTls.Plaintext,
                    ).orReturn { error("no connection: $it") }
            val client =
                tcpOwner
                    .connectTcp(
                        Dial("127.0.0.1", tcpServer.port),
                        ClientTls.Plaintext,
                    ).orReturn { error("no connection: $it") }
            val tcpRequest = filled(BufferFactory.Default, 64, ECHO)
            try {
                roundTrip(client, tcpRequest)
                framesRoundTrip(codecClient)
                bindQuic(Quiche, BindTo.loopback(LocalPort.Ephemeral), BENCH_ALPN, tlsConfig(), SERVER_OPTIONS) {
                    val listener = this
                    val quicEcho = launch { listener.serve { acceptEachStream { echoQuic(this) } } }
                    try {
                        connectQuic(
                            Quiche,
                            Dial("127.0.0.1", listener.port),
                            BENCH_ALPN,
                            OPTIONS,
                            TransportConfig.Default.withConnectTimeout(30.seconds),
                        ) {
                            val connection = this
                            val stream = connection.open().getOrElse { error("no stream was opened: $it") }
                            val small = filled(connection.bufferFactory, 64, ECHO)
                            val large = filled(connection.bufferFactory, 1024, ECHO)
                            try {
                                roundTrip(stream, small)
                                framesRoundTrip(stream)
                                firstRequestsDone()
                                fileWorkload(filesDir, ROUNDS)
                                repeat(ROUNDS) {
                                    roundTrip(client, tcpRequest)
                                    framesRoundTrip(codecClient)
                                    framesRoundTrip(stream)
                                    roundTrip(stream, small)
                                    roundTrip(stream, large)
                                    connection
                                        .openStream {
                                            small.position(0)
                                            send.write(small, SendEnd.Finish, Deadline.Within(TIMEOUT))
                                            receive.drain(Int.MAX_VALUE)
                                        }.getOrElse { error("no stream was opened: $it") }
                                }
                                httpWorkload().runAll(HTTP_ROUNDS)
                            } finally {
                                small.freeIfNeeded()
                                large.freeIfNeeded()
                                stream.send.closeWrite()
                            }
                        }.getOrElse { error("the QUIC connection was not made: $it") }
                    } finally {
                        quicEcho.cancel()
                    }
                }.getOrElse { error("the QUIC server was not served: $it") }
            } finally {
                tcpRequest.freeIfNeeded()
                client.close(Shutdown.DEFAULT_WITHIN)
                codecClient.close(Shutdown.DEFAULT_WITHIN)
                tcpServer.stopAccepting()
                codecServer.stopAccepting()
                tcpEcho.cancel()
                codecEcho.cancel()
            }
        }

    private suspend fun echo(peer: TcpConnection) {
        val scratch = BufferFactory.Default.allocate(SCRATCH_BYTES.bytes)
        try {
            while (true) {
                peer
                    .read(Deadline.Within(TIMEOUT)) {
                        while (remaining > 0) {
                            scratch.resetForWrite()
                            readInto(scratch)
                            scratch.resetForRead()
                            peer.write(scratch, Deadline.Within(TIMEOUT)).orReturn { error("write failed: $it") }
                        }
                    }.fold({ }, { break })
            }
        } catch (_: Exception) {
            // The other side went away at the end of the workload.
        } finally {
            peer.close(Shutdown.DEFAULT_WITHIN)
        }
    }

    /** A QUIC stream the peer opened: echoed to its FIN, then finished by the library when this returns. */
    private suspend fun echoQuic(incoming: QuicIncomingStream) {
        when (incoming) {
            is QuicReceiveStream -> incoming.readEach { skip() }
            is QuicStream ->
                incoming.receive.readEach {
                    incoming.send.write(unguarded(), Deadline.Within(TIMEOUT))
                    skip()
                }
        }
    }

    /** A TCP peer that echoes whole frames through the codec: receive (decode placement), then send (encode). */
    private suspend fun echoFrames(peer: TcpConnection) {
        try {
            while (true) {
                var failed = false
                peer
                    .read(FrameCodec, policy = Deadline.Within(TIMEOUT)) { frame: Frame ->
                        peer.queue(frame, FrameCodec, Deadline.Within(TIMEOUT)).fold({ }, { failed = true })
                    }.fold({ }, { break })
                if (failed) break
            }
        } catch (_: Exception) {
            // The other side went away at the end of the workload.
        } finally {
            peer.close(Shutdown.DEFAULT_WITHIN)
        }
    }

    /** A frame sent and received through [FrameCodec] on a TCP link: the codec's encode, the placed decode, and the echo's both. */
    private suspend fun framesRoundTrip(link: TcpConnection) {
        link.queue(Frame(1, FRAME_PAYLOAD), FrameCodec, Deadline.Within(TIMEOUT)).orReturn { error("frame not sent: $it") }
        link
            .read(
                FrameCodec,
                policy = Deadline.Within(TIMEOUT),
            ) { frame: Frame -> check(frame.payload == FRAME_PAYLOAD) { "short frame" } }
            .orReturn { error("frame not echoed: $it") }
    }

    /** The same on a QUIC stream: the echo peer is [echoQuic]'s bytes, so the frame comes back as it went. */
    private suspend fun framesRoundTrip(stream: QuicStream) {
        stream.send.queue(Frame(1, FRAME_PAYLOAD), FrameCodec, Deadline.Within(TIMEOUT)).orReturn { error("frame not sent: $it") }
        stream.receive
            .read(
                FrameCodec,
                policy = Deadline.Within(TIMEOUT),
            ) { frame: Frame -> check(frame.payload == FRAME_PAYLOAD) { "short frame" } }
            .orReturn { error("frame not echoed: $it") }
    }

    private suspend fun roundTrip(
        stream: QuicStream,
        request: PlatformBuffer,
    ) {
        request.position(0)
        stream.send.write(request, Deadline.Within(TIMEOUT))
        check(stream.receive.drain(request.limit()) == request.limit()) { "short echo" }
    }

    private suspend fun QuicReceiveStream.drain(expected: Int): Int {
        var got = 0
        val policy = Deadline.Within(TIMEOUT)
        while (got < expected) {
            val read =
                read(policy) {
                    got += remaining
                    skip()
                }
            if (read.fold({ false }, { true })) return got
        }
        return got
    }

    private suspend fun roundTrip(
        stream: TcpConnection,
        request: PlatformBuffer,
    ) {
        request.position(0)
        stream.write(request, Deadline.Within(TIMEOUT)).orReturn { error("write failed: $it") }
        check(drain(stream, request.limit()) == request.limit()) { "short echo" }
    }

    private suspend fun drain(
        source: TcpConnection,
        expected: Int,
    ): Int {
        var got = 0
        while (got < expected) {
            got +=
                source
                    .read(Deadline.Within(TIMEOUT)) {
                        val n = remaining
                        skip()
                        n
                    }.fold({ it }, { return got })
        }
        return got
    }

    private fun filled(
        factory: BufferFactory,
        size: Int,
        first: Byte,
    ): PlatformBuffer {
        val buffer = factory.allocate(size.bytes)
        buffer.writeByte(first)
        repeat(size - 1) { buffer.writeByte('r'.code.toByte()) }
        buffer.resetForRead()
        return buffer
    }

    private fun tlsConfig(): QuicTlsConfig = QuicTlsConfig.of(tlsIdentity())

    /** The benchmark certificate, new each time: an identity that was handed to a server is consumed. */
    private fun tlsIdentity(): TlsIdentity {
        fun extract(name: String): String {
            val out = File(cacheDir, name)
            val input = javaClass.classLoader!!.getResourceAsStream("certs/$name") ?: error("certs/$name missing")
            input.use { src -> out.outputStream().use { dst -> src.copyTo(dst) } }
            return out.absolutePath
        }
        return TlsIdentity.pem(
            BufferFactory.Default.wrap(File(extract("cert.crt")).readBytes()),
            BufferFactory.Default.wrap(File(extract("cert.key")).readBytes()),
        )
    }

    /** What one launch does: everything (the profile generation), or only the first request of one kind (the first-request benchmark). */
    private enum class Scenario(
        val extra: String,
    ) {
        All("all"),
        Tcp("tcp"),
        Quic("quic"),
        Http11("h1"),
        Http2("h2"),
        Http3("h3"),
        ;

        companion object {
            fun of(extra: String?): Scenario =
                if (extra ==
                    null
                ) {
                    All
                } else {
                    entries.firstOrNull { it.extra == extra } ?: error("unknown scenario $extra")
                }
        }
    }

    private companion object {
        const val ROUNDS = 50
        const val HTTP_ROUNDS = 20
        const val ECHO: Byte = 'E'.code.toByte()
        val TIMEOUT = 10.seconds
        const val SCRATCH_BYTES = 64 * 1024
        val BENCH_ALPN = Alpn("bench")
        val OPTIONS =
            QuicClientOptions.Default
                .withCertificateCheck(CertificateCheck.Skipped)
                .withIdleTimeout(
                    (IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout,
                ).withMigration(ClientMigration.Never)
                .withIncomingStreams(IncomingStreams.Accept(bidirectional = QuicStreamLimit(1_000u)))

        /** What the HTTP client's HTTP/3 takes: no certificate check, the client's `withTls` says it for every version. */
        val HTTP3_OPTIONS =
            Http3QuicOptions.Default
                .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
                .withMigration(ClientMigration.Never)

        /** The same for the serving end. */
        val SERVER_OPTIONS =
            QuicServerOptions.Default
                .withIdleTimeout(
                    (IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout,
                ).withMigration(ServerMigration.Forbidden)
                .withIncomingStreams(IncomingStreams.Accept(bidirectional = QuicStreamLimit(1_000u)))
    }
}

/** A frame: its id and its payload size; on the wire a 4-byte total, a 4-byte id, then the payload. */
private class Frame(
    val id: Int,
    val payload: Int,
)

private const val FRAME_PAYLOAD = 56

/** The codec the workload's frame round trips use: a length-prefixed frame, cheap to parse, so the decode is placed on the loop. */
private object FrameCodec :
    Codec<Frame>,
    FrameDetector,
    DeclaresDecodeCost {
    private const val HEADER = 8

    override val wireSize: WireSize = WireSize.atLeast(HEADER.bytes)
    override val decodeCost: DecodeCost = DecodeCost.Parse

    override fun encode(
        buffer: WriteBuffer,
        value: Frame,
        context: EncodeContext,
    ) {
        buffer.writeInt(HEADER + value.payload)
        buffer.writeInt(value.id)
        repeat(value.payload) { buffer.writeByte(0) }
    }

    override fun wireSize(
        value: Frame,
        context: EncodeContext,
    ): WireSize = WireSize.exact((HEADER + value.payload).bytes)

    override fun decode(
        buffer: ReadBuffer,
        context: DecodeContext,
    ): Frame {
        val total = buffer.readInt()
        val id = buffer.readInt()
        buffer.position(buffer.position() + total - HEADER)
        return Frame(id, total - HEADER)
    }

    override fun frameSize(
        stream: StreamProcessor,
        baseOffset: Int,
    ): FrameSize =
        if (stream.available() < baseOffset + 4) FrameSize.NeedsMoreData else FrameSize.declared(0, stream.peekInt(baseOffset).toLong())
}
