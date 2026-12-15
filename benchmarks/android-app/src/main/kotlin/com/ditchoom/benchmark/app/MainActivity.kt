@file:OptIn(InternalSocketApi::class, InternalIoApi::class)

package com.ditchoom.benchmark.app

import android.app.Activity
import android.os.Bundle
import android.widget.TextView
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.io.writeFully
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.MigrationPolicy
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamLimit
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.bind
import com.ditchoom.quic.connect
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.handleStreams
import com.ditchoom.quic.openStream
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.send
import com.ditchoom.quic.write
import com.ditchoom.tcp.allocate
import com.ditchoom.tcp.bind
import com.ditchoom.tcp.connect
import com.ditchoom.transport.ClientSocket
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.ServerSocket
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.seconds

/**
 * An application's first requests, then its steady state:
 *
 *  1. A loopback TCP server and one connection: the first 64-byte round trip.
 *  2. A loopback QUIC server: the handshake and the first 64-byte round trip on a stream.
 *  3. reportFullyDrawn(): time-to-full-display is therefore cold start through the first TCP and QUIC
 *     exchanges, which is what FirstRequestBenchmark compares with and without the baseline profile.
 *  4. [ROUNDS] more round trips on each (TCP 64 B, QUIC 64 B and 1 KiB on the stream, QUIC
 *     stream-per-request), so the profile generator also records the steady-state code. Then "done".
 */
class MainActivity : Activity() {
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        status = TextView(this).apply { text = "running" }
        setContentView(status)
        thread(name = "workload") {
            val result = runCatching { runBlocking(Dispatchers.IO) { workload() } }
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

    private suspend fun workload() =
        coroutineScope {
            val tcpServer = ServerSocket.bind(0, host = "127.0.0.1").orReturn { error("not bound: $it") }
            val tcpEcho = launch { tcpServer.serve { echo(this) } }
            val client = ClientSocket.connect("127.0.0.1", tcpServer.port).orReturn { error("no connection: $it") }
            val tcpRequest = filled(BufferFactory.Default, 64, ECHO)
            try {
                roundTrip(client, tcpRequest)
                QuicListener
                    .bind(Quiche, 0, BENCH_ALPN, tlsConfig(), OPTIONS, "127.0.0.1") {
                        val listener = this
                        val quicEcho = launch { listener.serve { handleStreams { echoQuic(this) } } }
                        try {
                            QuicConnection
                                .connect(
                                    Quiche,
                                    "127.0.0.1",
                                    listener.port,
                                    BENCH_ALPN,
                                    OPTIONS,
                                    TransportConfig.Default.withConnectTimeout(30.seconds),
                                ) {
                                    val connection = this
                                    val stream = connection.openStream().getOrElse { error("no stream was opened: $it") }
                                    val small = filled(connection.bufferFactory, 64, ECHO)
                                    val large = filled(connection.bufferFactory, 1024, ECHO)
                                    try {
                                        roundTrip(stream, small)
                                        firstRequestsDone()
                                        repeat(ROUNDS) {
                                            roundTrip(client, tcpRequest)
                                            roundTrip(stream, small)
                                            roundTrip(stream, large)
                                            connection
                                                .openStream {
                                                    small.position(0)
                                                    send.write(small, SendEnd.Finish, Deadline.Within(TIMEOUT))
                                                    receive.drain(Int.MAX_VALUE)
                                                }.getOrElse { error("no stream was opened: $it") }
                                        }
                                    } finally {
                                        small.freeIfNeeded()
                                        large.freeIfNeeded()
                                        stream.send.finish()
                                    }
                                }.getOrElse { error("the QUIC connection was not made: $it") }
                        } finally {
                            quicEcho.cancel()
                        }
                    }.getOrElse { error("the QUIC server was not served: $it") }
            } finally {
                tcpRequest.freeIfNeeded()
                client.close()
                tcpServer.close()
                tcpEcho.cancel()
            }
        }

    private suspend fun echo(peer: ClientSocket) {
        val scratch = BufferFactory.Default.allocate(SCRATCH_BYTES.bytes)
        try {
            while (true) {
                peer
                    .read(Deadline.Within(TIMEOUT)) {
                        while (remaining > 0) {
                            scratch.resetForWrite()
                            readInto(scratch)
                            scratch.resetForRead()
                            peer.writeFully(scratch, TIMEOUT)
                        }
                    }.fold({ }, { break })
            }
        } catch (_: Exception) {
            // The other side went away at the end of the workload.
        } finally {
            peer.close()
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
        stream: ClientSocket,
        request: PlatformBuffer,
    ) {
        request.position(0)
        stream.writeFully(request, TIMEOUT)
        check(drain(stream, request.limit()) == request.limit()) { "short echo" }
    }

    private suspend fun drain(
        source: ClientSocket,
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

    private fun tlsConfig(): QuicTlsConfig {
        fun extract(name: String): String {
            val out = File(cacheDir, name)
            val input = javaClass.classLoader!!.getResourceAsStream("certs/$name") ?: error("certs/$name missing")
            input.use { src -> out.outputStream().use { dst -> src.copyTo(dst) } }
            return out.absolutePath
        }
        return QuicTlsConfig(certChainPath = extract("cert.crt"), privKeyPath = extract("cert.key"))
    }

    private companion object {
        const val ROUNDS = 50
        const val ECHO: Byte = 'E'.code.toByte()
        val TIMEOUT = 10.seconds
        const val SCRATCH_BYTES = 64 * 1024
        val BENCH_ALPN = Alpn("bench")
        val OPTIONS =
            QuicOptions.Default
                .withPeerVerification(PeerVerification.Skipped)
                .withIdleTimeout(
                    IdleTimeout.After(30.seconds),
                ).withMigration(MigrationPolicy.Forbidden)
                .withIncomingStreams(IncomingStreams.Accept(bidirectional = QuicStreamLimit(1_000u)))
    }
}
