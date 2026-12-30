@file:OptIn(InternalSocketApi::class, InternalIoApi::class, EngineApi::class)

package com.ditchoom.benchmark.android

import androidx.test.platform.app.InstrumentationRegistry
import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.ClientMigration
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicSendStream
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
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.quiche.QuicheBinding
import com.ditchoom.quic.quiche.loadedQuicheBinding
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.quic.write
import com.ditchoom.sansio.EngineApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.TlsIdentity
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
                    bindQuic(Quiche, BindTo.loopback(LocalPort.Ephemeral), AndroidQuicLoopback.ALPN, tlsConfig(), SERVER_OPTIONS) {
                        val listener = this
                        val serverJob = launch { listener.serve { acceptEachStream { sinkOrEcho(this) } } }
                        try {
                            connectQuic(
                                Quiche,
                                Dial("127.0.0.1", listener.port),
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
            QuicClientOptions.Default
                .withCertificateCheck(QuicCertificateCheck.Skipped)
                .withIdleTimeout((IdleTimeout.After.of(10.minutes) as IdleTimeout.After.Made.Ok).timeout)
                .withMigration(ClientMigration.Never)
                .withFlowControl(
                    FlowControl.Default
                        .withInitialMaxData((64L * 1024 * 1024).bytes)
                        .withInitialMaxStreamDataBidiLocal((16L * 1024 * 1024).bytes)
                        .withInitialMaxStreamDataBidiRemote((16L * 1024 * 1024).bytes),
                ).withIncomingStreams(IncomingStreams.Accept(bidirectional = QuicStreamLimit(1_000_000u)))

        /** The same for the serving end. */
        val SERVER_OPTIONS =
            QuicServerOptions.Default
                .withIdleTimeout((IdleTimeout.After.of(10.minutes) as IdleTimeout.After.Made.Ok).timeout)
                .withMigration(ServerMigration.Forbidden)
                .withFlowControl(
                    FlowControl.Default
                        .withInitialMaxData((64L * 1024 * 1024).bytes)
                        .withInitialMaxStreamDataBidiLocal((16L * 1024 * 1024).bytes)
                        .withInitialMaxStreamDataBidiRemote((16L * 1024 * 1024).bytes),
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
            return QuicTlsConfig.of(
                TlsIdentity.pem(
                    BufferFactory.Default.wrap(File(extract("cert.crt")).readBytes()),
                    BufferFactory.Default.wrap(File(extract("cert.key")).readBytes()),
                ),
            )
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
    val policy = Deadline.Within(10.minutes)
    when (incoming) {
        is QuicReceiveStream -> incoming.readEach { skip() }
        is QuicStream -> {
            var echo = false
            var first = true
            while (true) {
                val read =
                    incoming.receive.read(policy) {
                        if (first) {
                            first = false
                            echo = this[0] == ECHO_MARKER
                        }
                        if (echo) incoming.send.write(unguarded(), Deadline.Within(IO_TIMEOUT))
                        skip()
                    }
                if (read.fold({ false }, { true })) break
            }
        }
    }
}

/** Opens a stream or stops the benchmark: a benchmark has nothing to do on a connection that opens none. */
internal suspend fun QuicConnection.openBenchStream(): QuicStream = open().getOrElse { error("no stream was opened: $it") }

/** One write bounded by [IO_TIMEOUT], the bound the byte-stream benchmarks wrote with. */
internal suspend fun QuicSendStream.writeBounded(buffer: ReadBuffer) = write(buffer, Deadline.Within(IO_TIMEOUT))

/** The last write of a stream, with its FIN, bounded by [IO_TIMEOUT]. */
internal suspend fun QuicSendStream.writeAndFinishBounded(buffer: ReadBuffer) = write(buffer, SendEnd.Finish, Deadline.Within(IO_TIMEOUT))

/** Reads until [expected] bytes have arrived; a stream that ends or stalls first stops the benchmark. */
internal suspend fun QuicReceiveStream.readExactly(expected: Int): Int {
    var got = 0
    val policy = Deadline.Within(IO_TIMEOUT)
    while (got < expected) {
        read(policy) {
            got +=
                remaining.also { _ ->
                    skip()
                }
        }.fold({ }, { error("the stream ended after $got of $expected bytes: $it") })
    }
    return got
}

/** Reads until the peer's FIN and returns how many bytes arrived before it; a reset or a stall stops the benchmark. */
internal suspend fun QuicReceiveStream.readToEnd(): Int {
    var got = 0
    val policy = Deadline.Within(IO_TIMEOUT)
    while (true) {
        val read = read(policy) { got += remaining.also { _ -> skip() } }
        read.fold({ }, { end -> if (end == End.PeerFinished) return got else error("the stream did not end in a FIN: $end") })
    }
}
