@file:OptIn(InternalSocketApi::class)

package com.ditchoom.socket.benchmark.app

import android.app.Activity
import android.os.Bundle
import android.widget.TextView
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.flow.ByteStream
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.buffer.flow.writeFully
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.orReturn
import com.ditchoom.socket.ClientSocket
import com.ditchoom.socket.InternalSocketApi
import com.ditchoom.socket.ServerSocket
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.allocate
import com.ditchoom.socket.bind
import com.ditchoom.socket.connect
import com.ditchoom.socket.quic.Alpn
import com.ditchoom.socket.quic.IdleTimeout
import com.ditchoom.socket.quic.IncomingStreams
import com.ditchoom.socket.quic.MigrationPolicy
import com.ditchoom.socket.quic.PeerVerification
import com.ditchoom.socket.quic.QuicConnection
import com.ditchoom.socket.quic.QuicIncomingStream
import com.ditchoom.socket.quic.QuicListener
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.QuicReceiveStream
import com.ditchoom.socket.quic.QuicStream
import com.ditchoom.socket.quic.QuicStreamLimit
import com.ditchoom.socket.quic.QuicTlsConfig
import com.ditchoom.socket.quic.SendEnd
import com.ditchoom.socket.quic.bind
import com.ditchoom.socket.quic.connect
import com.ditchoom.socket.quic.getOrElse
import com.ditchoom.socket.quic.send
import com.ditchoom.socket.read
import com.ditchoom.socket.readEach
import com.ditchoom.socket.send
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
                    .bind(0, BENCH_ALPN, tlsConfig(), OPTIONS, "127.0.0.1") {
                        val listener = this
                        val quicEcho = launch { listener.serve { handleStreams { echoQuic(it) } } }
                        try {
                            QuicConnection
                                .connect(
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
                                                .openStream { (send, receive) ->
                                                    small.position(0)
                                                    send.send(small, SendEnd.Finish, WritePolicy.Bounded(TIMEOUT))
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

    private suspend fun echo(peer: ByteStream) {
        try {
            while (true) {
                when (val r = peer.read(TIMEOUT)) {
                    is ReadResult.Data ->
                        try {
                            peer.writeFully(r.buffer, TIMEOUT)
                        } finally {
                            r.buffer.freeIfNeeded()
                        }
                    ReadResult.End, ReadResult.Reset -> break
                }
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
            is QuicReceiveStream -> incoming.readEach { it.skip() }
            is QuicStream ->
                incoming.receive.readEach { chunk ->
                    incoming.send.send(chunk.unguarded(), WritePolicy.Bounded(TIMEOUT))
                    chunk.skip()
                }
        }
    }

    private suspend fun roundTrip(
        stream: QuicStream,
        request: PlatformBuffer,
    ) {
        request.position(0)
        stream.send.send(request, WritePolicy.Bounded(TIMEOUT))
        check(stream.receive.drain(request.limit()) == request.limit()) { "short echo" }
    }

    private suspend fun QuicReceiveStream.drain(expected: Int): Int {
        var got = 0
        val policy = ReadPolicy.Bounded(TIMEOUT)
        while (got < expected) {
            val read =
                read(policy) {
                    got += it.remaining
                    it.skip()
                }
            if (read.fold({ false }, { true })) return got
        }
        return got
    }

    private suspend fun roundTrip(
        stream: ByteStream,
        request: PlatformBuffer,
    ) {
        request.position(0)
        stream.writeFully(request, TIMEOUT)
        check(drain(stream, request.limit()) == request.limit()) { "short echo" }
    }

    private suspend fun drain(
        source: ByteStream,
        expected: Int,
    ): Int {
        var got = 0
        while (got < expected) {
            when (val r = source.read(TIMEOUT)) {
                is ReadResult.Data ->
                    try {
                        got += r.buffer.remaining()
                    } finally {
                        r.buffer.freeIfNeeded()
                    }
                ReadResult.End, ReadResult.Reset -> return got
            }
        }
        return got
    }

    private fun filled(
        factory: BufferFactory,
        size: Int,
        first: Byte,
    ): PlatformBuffer {
        val buffer = factory.allocate(size)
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
