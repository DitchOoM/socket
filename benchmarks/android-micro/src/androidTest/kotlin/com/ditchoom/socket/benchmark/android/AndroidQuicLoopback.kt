@file:OptIn(InternalSocketApi::class)

package com.ditchoom.socket.benchmark.android

import androidx.test.platform.app.InstrumentationRegistry
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.outcome.End
import com.ditchoom.outcome.getOrElse
import com.ditchoom.socket.InternalSocketApi
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.quic.Alpn
import com.ditchoom.socket.quic.IdleTimeout
import com.ditchoom.socket.quic.IncomingStreams
import com.ditchoom.socket.quic.InternalQuicApi
import com.ditchoom.socket.quic.MigrationPolicy
import com.ditchoom.socket.quic.PeerVerification
import com.ditchoom.socket.quic.QuicConnection
import com.ditchoom.socket.quic.QuicIncomingStream
import com.ditchoom.socket.quic.QuicListener
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.QuicReceiveStream
import com.ditchoom.socket.quic.QuicSendStream
import com.ditchoom.socket.quic.QuicStream
import com.ditchoom.socket.quic.QuicStreamLimit
import com.ditchoom.socket.quic.QuicTlsConfig
import com.ditchoom.socket.quic.QuicheBinding
import com.ditchoom.socket.quic.SendEnd
import com.ditchoom.socket.quic.bind
import com.ditchoom.socket.quic.connect
import com.ditchoom.socket.quic.getOrElse
import com.ditchoom.socket.quic.loadedQuicheBinding
import com.ditchoom.socket.quic.send
import com.ditchoom.socket.quic.tuning.FlowControl
import com.ditchoom.socket.read
import com.ditchoom.socket.readEach
import com.ditchoom.socket.send
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.concurrent.thread
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** A stream whose first byte is this is echoed; any other stream is drained and answered with FIN alone. */
internal const val ECHO_MARKER: Byte = 'E'.code.toByte()

internal val IO_TIMEOUT: Duration = 30.seconds

/**
 * One in-process QUIC server on 127.0.0.1 and one client connection to it, held open across a
 * benchmark so it measures steady-state stream traffic, not handshakes. The Android twin of
 * benchmarks/jvm's QuicLoopback: the scoped QuicListener.bind/QuicConnection.connect blocks park on their own
 * thread, and the connected [QuicConnection] escapes to the benchmark thread.
 */
internal class AndroidQuicLoopback : AutoCloseable {
    private val ready = CompletableDeferred<QuicConnection>()
    private val stop = CompletableDeferred<Unit>()

    private val runner =
        thread(name = "quic-loopback", isDaemon = true) {
            try {
                runBlocking(Dispatchers.IO) {
                    QuicListener
                        .bind(0, AndroidQuicLoopback.ALPN, tlsConfig(), OPTIONS, "127.0.0.1") {
                            val listener = this
                            val serverJob = launch { listener.serve { handleStreams { sinkOrEcho(it) } } }
                            try {
                                QuicConnection
                                    .connect(
                                        "127.0.0.1",
                                        listener.port,
                                        ALPN,
                                        OPTIONS,
                                        TransportConfig.Default.withConnectTimeout(IO_TIMEOUT),
                                    ) {
                                        val connection = this
                                        ready.complete(connection)
                                        stop.await()
                                    }.getOrElse {
                                        ready.completeExceptionally(
                                            IllegalStateException("the loopback client did not connect: $it"),
                                        )
                                    }
                            } finally {
                                serverJob.cancel()
                            }
                        }.getOrElse { ready.completeExceptionally(IllegalStateException("the loopback server was not served: $it")) }
                }
            } catch (t: Throwable) {
                ready.completeExceptionally(t)
            }
        }

    /** The client side of the connection. */
    val client: QuicConnection = runBlocking { ready.await() }

    override fun close() {
        stop.complete(Unit)
        runner.join(10_000)
    }

    companion object {
        val ALPN = Alpn("bench")

        val OPTIONS =
            QuicOptions.Default
                .withPeerVerification(PeerVerification.Skipped)
                .withIdleTimeout(IdleTimeout.After(10.minutes))
                .withMigration(MigrationPolicy.Forbidden)
                .withFlowControl(
                    FlowControl(
                        initialMaxData = 64L * 1024 * 1024,
                        initialMaxStreamDataBidiLocal = 16L * 1024 * 1024,
                        initialMaxStreamDataBidiRemote = 16L * 1024 * 1024,
                    ),
                ).withIncomingStreams(IncomingStreams.Accept(bidirectional = QuicStreamLimit(1_000_000u)))

        /** quiche reads the certificate from a path, so the bundled resource is copied out first. */
        private fun tlsConfig(): QuicTlsConfig {
            val dir = InstrumentationRegistry.getInstrumentation().context.cacheDir

            fun extract(name: String): String {
                val out = File(dir, name)
                val input =
                    AndroidQuicLoopback::class.java.classLoader!!.getResourceAsStream("certs/$name")
                        ?: error("certs/$name is not in the test APK")
                input.use { src -> out.outputStream().use { dst -> src.copyTo(dst) } }
                return out.absolutePath
            }
            return QuicTlsConfig(certChainPath = extract("cert.crt"), privKeyPath = extract("cert.key"))
        }
    }
}

/** Android always runs the JNI backend; this fails loudly if that ever stops being what loaded. */
@OptIn(InternalQuicApi::class)
internal fun assertJniBackend() {
    val binding = loadedQuicheBinding()
    check(binding == QuicheBinding.Jni) { "expected the JNI quiche backend on Android, got $binding" }
}

/**
 * Serves one incoming stream: a stream whose first byte is [ECHO_MARKER] is echoed chunk by chunk, any other is drained,
 * and either is finished once the client's FIN arrives.
 */
private suspend fun sinkOrEcho(incoming: QuicIncomingStream) {
    val policy = ReadPolicy.Bounded(10.minutes)
    when (incoming) {
        is QuicReceiveStream -> incoming.readEach { it.skip() }
        is QuicStream -> {
            var echo = false
            var first = true
            while (true) {
                val read =
                    incoming.receive.read(policy) { chunk ->
                        if (first) {
                            first = false
                            echo = chunk[0] == ECHO_MARKER
                        }
                        if (echo) incoming.send.send(chunk.unguarded(), WritePolicy.Bounded(IO_TIMEOUT))
                        chunk.skip()
                    }
                if (read.fold({ false }, { true })) break
            }
        }
    }
}

/** Opens a stream or stops the benchmark: a benchmark has nothing to do on a connection that opens none. */
internal suspend fun QuicConnection.openBenchStream(): QuicStream = openStream().getOrElse { error("no stream was opened: $it") }

/** One write bounded by [IO_TIMEOUT], the bound the byte-stream benchmarks wrote with. */
internal suspend fun QuicSendStream.writeBounded(buffer: ReadBuffer) = send(buffer, WritePolicy.Bounded(IO_TIMEOUT))

/** The last write of a stream, with its FIN, bounded by [IO_TIMEOUT]. */
internal suspend fun QuicSendStream.writeAndFinishBounded(buffer: ReadBuffer) =
    send(buffer, SendEnd.Finish, WritePolicy.Bounded(IO_TIMEOUT))

/** Reads until [expected] bytes have arrived; a stream that ends or stalls first stops the benchmark. */
internal suspend fun QuicReceiveStream.readExactly(expected: Int): Int {
    var got = 0
    val policy = ReadPolicy.Bounded(IO_TIMEOUT)
    while (got < expected) {
        read(policy) {
            got +=
                it.remaining.also { _ ->
                    it.skip()
                }
        }.fold({ }, { error("the stream ended after $got of $expected bytes: $it") })
    }
    return got
}

/** Reads until the peer's FIN and returns how many bytes arrived before it; a reset or a stall stops the benchmark. */
internal suspend fun QuicReceiveStream.readToEnd(): Int {
    var got = 0
    val policy = ReadPolicy.Bounded(IO_TIMEOUT)
    while (true) {
        val read = read(policy) { got += it.remaining.also { _ -> it.skip() } }
        read.fold({ }, { end -> if (end == End.PeerFinished) return got else error("the stream did not end in a FIN: $end") })
    }
}
