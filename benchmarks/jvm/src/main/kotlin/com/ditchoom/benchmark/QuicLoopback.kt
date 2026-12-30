@file:OptIn(InternalSocketApi::class, InternalIoApi::class, EngineApi::class)

package com.ditchoom.benchmark

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.write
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
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamLimit
import com.ditchoom.quic.QuicTlsConfig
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
import com.ditchoom.sansio.EngineApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.TlsIdentity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.concurrent.thread
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** A stream whose first byte is this is echoed; any other stream is drained and answered with FIN alone. */
internal const val ECHO_MARKER: Byte = 'E'.code.toByte()

/**
 * A stream whose first byte is this is echoed by a handler that BLOCKS its thread for
 * [BLOCKING_HANDLER_MILLIS] per chunk: an application handler that does blocking work, as handlers do.
 */
internal const val BLOCKING_ECHO_MARKER: Byte = 'B'.code.toByte()

internal const val BLOCKING_HANDLER_MILLIS = 5L

internal val IO_TIMEOUT: Duration = 30.seconds

/**
 * One in-process QUIC server on 127.0.0.1 and one client connection to it, both held open for the
 * life of a JMH trial so a benchmark measures steady-state stream traffic, not handshakes.
 *
 * QuicListener.bind and QuicConnection.connect are scoped blocks, so they run on a dedicated thread that parks inside
 * both until [close]. The connected [QuicConnection] escapes to the benchmark thread, which opens
 * streams on it from its own `runBlocking`: that is the shape of an application calling into a
 * long-lived connection from a thread it owns. [connectAnother] adds a connection to the same server.
 */
internal class QuicLoopback : AutoCloseable {
    private val ready = CompletableDeferred<QuicConnection>()
    private val stop = CompletableDeferred<Unit>()
    private val others = Channel<CompletableDeferred<QuicConnection>>(Channel.UNLIMITED)

    private val runner =
        thread(name = "quic-loopback", isDaemon = true) {
            try {
                runBlocking(Dispatchers.IO) {
                    bindQuic(Quiche, BindTo.loopback(LocalPort.Ephemeral), QuicLoopback.ALPN, tlsConfig(), SERVER_OPTIONS) {
                        val listener = this
                        val serving = launch { listener.serve { acceptEachStream { sinkOrEcho(this) } } }
                        val port = listener.port
                        coroutineScope {
                            launch {
                                for (request in others) launch { holdConnection(port.number, request) }
                            }
                            holdConnection(port.number, ready)
                            others.close()
                        }
                        serving.cancel()
                    }.getOrElse { ready.completeExceptionally(IllegalStateException("the loopback server was not served: $it")) }
                }
            } catch (t: Throwable) {
                ready.completeExceptionally(t)
            }
        }

    /** Connects to the server and parks inside the connection's block until [stop], handing the connection to [handed]. */
    private suspend fun holdConnection(
        port: Int,
        handed: CompletableDeferred<QuicConnection>,
    ) {
        connectQuic(Quiche, Dial("127.0.0.1", port), QuicLoopback.ALPN, OPTIONS, TransportConfig.Default.withConnectTimeout(IO_TIMEOUT)) {
            val it = this
            handed.complete(it)
            stop.await()
        }.getOrElse { handed.completeExceptionally(IllegalStateException("the loopback client did not connect: $it")) }
    }

    /** The client side of the connection. */
    val client: QuicConnection = runBlocking { ready.await() }

    /** Another client connection to the same server, held until [close]. */
    fun connectAnother(): QuicConnection {
        val handed = CompletableDeferred<QuicConnection>()
        others.trySend(handed)
        return runBlocking { handed.await() }
    }

    override fun close() {
        stop.complete(Unit)
        runner.join(10_000)
    }

    companion object {
        val ALPN = Alpn("bench")

        val OPTIONS =
            QuicClientOptions.Default
                .withCertificateCheck(QuicCertificateCheck.Skipped)
// Longer than any pause JMH takes between iterations of one trial.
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

        internal fun tlsConfig(): QuicTlsConfig {
            val dir =
                System.getProperty("bench.certDir")
                    ?: error("bench.certDir is not set: run the benchmarks through Gradle (:benchmark-jvm:benchmark)")
            return QuicTlsConfig.of(
                TlsIdentity.pem(
                    BufferFactory.Default.wrap(File(dir, "cert.crt").readBytes()),
                    BufferFactory.Default.wrap(File(dir, "cert.key").readBytes()),
                ),
            )
        }
    }
}

private const val DEFAULT_EXPECTED_BACKEND = "ffm"

/**
 * Names the quiche backend this JVM loaded ("ffm" or "jni") and fails if it is not the one the build
 * asked for through `quiche.expectedJvmBackend` (ffm when unset, the build default). Printed once per fork, so the JMH log says which
 * backend every number came from.
 */
internal fun assertQuicheBackend(): String {
    val actual = loadedQuicheBackend()
    // No property means the run did not come through the build (a profiler attached to the jar, a hand-typed
    // java command): it is a request for the default backend, ffm, not an exemption from the check.
    val expected = System.getProperty("quiche.expectedJvmBackend") ?: DEFAULT_EXPECTED_BACKEND
    check(expected == actual) {
        "quiche backend mismatch: the build asked for '$expected' but this JVM loaded '$actual'. " +
            "The numbers would be reported under the wrong backend, so the run stops here."
    }
    println(
        "# quiche backend: $actual on JDK ${System.getProperty(
            "java.version",
        )} (${System.getProperty("java.vm.version")})",
    )
    return actual
}

/** "jni" or "ffm". */
@OptIn(InternalQuicApi::class)
internal fun loadedQuicheBackend(): String =
    when (loadedQuicheBinding()) {
        QuicheBinding.Jni -> "jni"
        QuicheBinding.Ffm -> "ffm"
        QuicheBinding.Guarded -> error("The recv_info guard is on (QUICHE_RECV_INFO_GUARD); unset it to benchmark, it wraps every call.")
    }

internal fun loopbackTls(): QuicTlsConfig = QuicLoopback.tlsConfig()

internal suspend fun sinkOrEchoForLoad(stream: QuicIncomingStream) = sinkOrEcho(stream)

/**
 * Serves one incoming stream: a stream whose first byte is [ECHO_MARKER] (or [BLOCKING_ECHO_MARKER]) is echoed chunk
 * by chunk, any other is drained, and either is finished once the client's FIN arrives.
 */
private suspend fun sinkOrEcho(incoming: QuicIncomingStream) {
    val policy = Deadline.Within(10.minutes)
    when (incoming) {
        is QuicReceiveStream -> incoming.readEach { skip() }
        is QuicStream -> {
            val send = incoming.send
            var echo = false
            var blocking = false
            var first = true
            while (true) {
                val read =
                    incoming.receive.read(policy) {
                        if (first) {
                            first = false
                            val marker = this[0]
                            echo = marker == ECHO_MARKER || marker == BLOCKING_ECHO_MARKER
                            blocking = marker == BLOCKING_ECHO_MARKER
                        }
                        // Deliberately blocking: what an application handler that does blocking work costs.
                        if (blocking) Thread.sleep(BLOCKING_HANDLER_MILLIS)
                        if (echo) send.write(unguarded(), Deadline.Within(IO_TIMEOUT))
                        skip()
                    }
                if (read.fold({ false }, { true })) break
            }
        }
    }
}
