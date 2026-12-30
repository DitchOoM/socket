package com.ditchoom.quic.quiche

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.buffer.bytes
import com.ditchoom.io.Deadline
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamLimit
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.Tracing
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.fold
import com.ditchoom.quic.forServer
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.read
import com.ditchoom.quic.readEach
import com.ditchoom.quic.trace.QlogDeclaration
import com.ditchoom.quic.trace.QlogTarget
import com.ditchoom.quic.trace.QuicConnectionCapture
import com.ditchoom.quic.trace.QuicTraceCapture
import com.ditchoom.quic.trace.TrafficSecretsLog
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.pathOf
import com.ditchoom.trace.TraceSink
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.Dispatchers
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Load server for remote clients (benchmarks/android-micro's RemoteQuicLoad): a stream whose first byte
 * is 'E' is echoed, any other stream is drained and answered with FIN alone.
 *
 * Usage: RemoteLoadServerKt <cert.crt> <cert.key> <port> [capture-dir]
 *
 * With a capture directory, every accepted connection writes `conn-NNNNN.trace` (replay trace),
 * `conn-NNNNN.sqlog` and `conn-NNNNN.keys` (TLS secrets) there.
 */
fun main(args: Array<String>) {
    val tls = QuicTlsConfig.of(pemIdentity(pathOf(args[0]), pathOf(args[1])))
    val base =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("bench")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(10.minutes) as IdleTimeout.After.Made.Ok).timeout)
            .withFlowControl(
                FlowControl.Default
                    .withInitialMaxData((64L * 1024 * 1024).bytes)
                    .withInitialMaxStreamDataBidiLocal((16L * 1024 * 1024).bytes)
                    .withInitialMaxStreamDataBidiRemote((16L * 1024 * 1024).bytes),
            ).withIncomingStreams(IncomingStreams.Accept(bidirectional = QuicStreamLimit(1_000_000u)))
    val options = if (args.size > 3) base.withTrace(Tracing.Captured(perConnectionCapture(File(args[3])))) else base
    recordedBlocking(Dispatchers.IO) {
        serveQuic(tls, options.forServer(), BindTo.at(IpAddress("0.0.0.0"), LocalPort.At(Port(args[2].toInt())))) { listener ->
            println("READY port=${listener.port.number}")
            System.out.flush()
            listener.serve { acceptEachStream { serve(this) } }
        }.getOrElse { error("the load server was not served: $it") }
    }
}

private fun perConnectionCapture(dir: File): QuicTraceCapture {
    dir.mkdirs()
    val next = AtomicInteger()
    return QuicTraceCapture.minting({
        val name = "conn-%05d".format(next.getAndIncrement())
        val trace = File(dir, "$name.trace")
        QuicConnectionCapture(
            // Delivery is one event at a time, so appending per event is safe and holds no descriptor open.
            sink = TraceSink { event -> trace.appendText("$event\n") },
            qlog = QlogTarget.File(pathOf(File(dir, "$name.sqlog").absolutePath)),
            trafficSecrets = TrafficSecretsLog.File(pathOf(File(dir, "$name.keys").absolutePath)),
        )
    }, QlogDeclaration.NotBudgeted)
}

private suspend fun serve(incoming: QuicIncomingStream) {
    if (incoming !is QuicStream) {
        (incoming as QuicReceiveStream).seam.readEach { }
        return
    }
    val (send, receive) = incoming
    val policy = Deadline.Within(10.minutes)
    var mode = StreamMode.Undecided
    while (true) {
        val noData =
            receive
                .seam
                .read(policy) { chunk ->
                    if (mode == StreamMode.Undecided) {
                        val echo = chunk.remaining() > 0 && chunk[chunk.position()] == 'E'.code.toByte()
                        mode = if (echo) StreamMode.Echo else StreamMode.Sink
                    }
                    if (mode == StreamMode.Echo) send.seam.write(chunk, policy = Deadline.Within(30.seconds))
                }.fold({ null }, { it })
        if (noData != null) break
    }
    send.closeWrite()
}

private enum class StreamMode { Undecided, Echo, Sink }
