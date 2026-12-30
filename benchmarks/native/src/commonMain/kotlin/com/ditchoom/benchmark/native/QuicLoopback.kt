@file:OptIn(InternalSocketApi::class, EngineApi::class, InternalIoApi::class, com.ditchoom.io.ExperimentalIoApi::class)

package com.ditchoom.benchmark.native

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.bytes
import com.ditchoom.file.path.FilePath
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramNegotiation
import com.ditchoom.io.datagram.Datagrams
import com.ditchoom.io.datagram.receiveEach
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.ClientMigration
import com.ditchoom.quic.ServerMigration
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
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.bindQuic
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.quic.write
import com.ditchoom.sansio.EngineApi
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** `--udp-batching Newest|PublicCallsOnly|WithoutSegments|OneDatagramPerCall`: the setting both ends of a diagnosis run with; read when [QuicLoopback.OPTIONS] is first used. */
internal var udpBatchingOverride: com.ditchoom.quic.tuning.UdpBatching = com.ditchoom.quic.tuning.UdpBatching.Newest

/** A stream whose first byte is this is echoed; any other stream is drained and answered with FIN alone. */
internal const val ECHO_MARKER: Byte = 'E'.code.toByte()

internal val IO_TIMEOUT: Duration = 30.seconds

/** The file [name] of the certificates in [certDir]. */
internal fun certFile(
    certDir: String,
    name: String,
): FilePath = FilePath.of("$certDir/$name").getOrElse { error("$it") }

/**
 * One in-process QUIC server on 127.0.0.1 and one client connection to it, both held open for the life of a benchmark so it
 * measures steady-state stream traffic, not handshakes. The JVM module's QuicLoopback, with a coroutine where it has a thread:
 * QuicListener.bind and QuicConnection.connect are scoped blocks, so a coroutine on the shared pool parks inside both until
 * [close], and the connection escapes to the benchmark's own coroutine.
 */
internal class QuicLoopback(
    certDir: String,
    /** Datagrams on, and the server echoing each one (guarded, in place) beside its streams: the datagram rows. */
    private val withDatagrams: Boolean = false,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val ready = CompletableDeferred<QuicConnection>()
    private val stop = CompletableDeferred<Unit>()
    private val tls = QuicTlsConfig.of(pemIdentity(certFile(certDir, "cert.crt"), certFile(certDir, "cert.key")))
    private val served = if (withDatagrams) SERVER_OPTIONS.withDatagrams(DatagramSupport.Enabled()) else SERVER_OPTIONS
    private val options = if (withDatagrams) OPTIONS.withDatagrams(DatagramSupport.Enabled()) else OPTIONS

    private val runner =
        scope.launch {
            try {
                bindQuic(Quiche, BindTo.loopback(LocalPort.Ephemeral), ALPN, tls, served) {
                    val listener = this
                    val serving =
                        launch {
                            listener.serve {
                                val connection = this
                                coroutineScope {
                                    if (withDatagrams) {
                                        launch {
                                            connection.datagramEndpoint().let { datagrams ->
                                                datagrams.receiveEach { datagrams.send(it.unguarded()) }
                                            }
                                        }
                                    }
                                    connection.acceptEachStream { sinkOrEcho(this) }
                                }
                            }
                        }
                    coroutineScope {
                        connectQuic(
                            Quiche,
                            Dial("127.0.0.1", listener.port),
                            ALPN,
                            options,
                            TransportConfig.Default.withConnectTimeout(IO_TIMEOUT),
                        ) {
                            ready.complete(this)
                            stop.await()
                        }.getOrElse {
                            ready.completeExceptionally(IllegalStateException("the loopback client did not connect: $it"))
                            Unit
                        }
                    }
                    serving.cancel()
                }.getOrElse {
                    ready.completeExceptionally(IllegalStateException("the loopback server was not served: $it"))
                    Unit
                }
            } catch (t: Throwable) {
                ready.completeExceptionally(t)
            }
        }

    suspend fun client(): QuicConnection = ready.await()

    suspend fun close() {
        stop.complete(Unit)
        withTimeoutOrNull(10_000) { runner.join() }
        scope.cancel()
    }

    companion object {
        val ALPN = Alpn("bench")

        val OPTIONS =
            QuicClientOptions.Default
                .withCertificateCheck(QuicCertificateCheck.Skipped)
                .withIdleTimeout((IdleTimeout.After.of(10.minutes) as IdleTimeout.After.Made.Ok).timeout)
                .withMigration(ClientMigration.Never)
                .withUdpBatching(udpBatchingOverride)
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
                .withUdpBatching(udpBatchingOverride)
                .withFlowControl(
                    FlowControl.Default
                        .withInitialMaxData((64L * 1024 * 1024).bytes)
                        .withInitialMaxStreamDataBidiLocal((16L * 1024 * 1024).bytes)
                        .withInitialMaxStreamDataBidiRemote((16L * 1024 * 1024).bytes),
                ).withIncomingStreams(IncomingStreams.Accept(bidirectional = QuicStreamLimit(1_000_000u)))
    }
}

/** Opens a stream or stops the benchmark: a benchmark has nothing to do on a connection that opens none. */
internal suspend fun QuicConnection.openBenchStream(): QuicStream = open().getOrElse { error("no stream was opened: $it") }

internal suspend fun QuicSendStream.writeBounded(buffer: com.ditchoom.buffer.ReadBuffer) = write(buffer, Deadline.Within(IO_TIMEOUT))

internal suspend fun QuicSendStream.writeAndFinishBounded(buffer: com.ditchoom.buffer.ReadBuffer) =
    write(buffer, SendEnd.Finish, Deadline.Within(IO_TIMEOUT))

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

/** A stream whose first byte is [ECHO_MARKER] is echoed chunk by chunk, any other is drained, and either is finished once the client's FIN arrives. */
internal suspend fun sinkOrEcho(incoming: QuicIncomingStream) {
    val policy = Deadline.Within(10.minutes)
    when (incoming) {
        is QuicReceiveStream -> incoming.readEach { skip() }
        is QuicStream -> {
            val send = incoming.send
            var echo = false
            var first = true
            while (true) {
                val read =
                    incoming.receive.read(policy) {
                        if (first) {
                            first = false
                            echo = this[0] == ECHO_MARKER
                        }
                        if (echo) send.write(unguarded(), Deadline.Within(IO_TIMEOUT))
                        skip()
                    }
                if (read.fold({ false }, { true })) break
            }
        }
    }
}

/** The connection's datagram endpoint: these benchmarks enable datagrams on both ends, so the peer agreed to them. */
internal fun QuicConnection.datagramEndpoint(): Datagrams.OnePeer =
    when (val answer = datagrams) {
        is DatagramNegotiation.Negotiated -> answer.datagrams
        DatagramNegotiation.NotNegotiated -> error("datagrams were not negotiated")
    }
