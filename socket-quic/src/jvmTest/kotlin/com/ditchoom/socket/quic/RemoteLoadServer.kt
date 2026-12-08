package com.ditchoom.socket.quic

import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.socket.ApplicationProtocol
import com.ditchoom.socket.quic.trace.QlogDeclaration
import com.ditchoom.socket.quic.trace.QlogTarget
import com.ditchoom.socket.quic.trace.QuicConnectionCapture
import com.ditchoom.socket.quic.trace.QuicTraceCapture
import com.ditchoom.socket.quic.trace.TrafficSecretsLog
import com.ditchoom.socket.quic.tuning.FlowControl
import com.ditchoom.socket.testkit.flight.recordedBlocking
import com.ditchoom.socket.trace.TraceSink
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
    val tls = QuicTlsConfig(certChainPath = args[0], privKeyPath = args[1])
    val base =
        QuicOptions(
            applicationProtocols = listOf(ApplicationProtocol("bench")),
            verifyPeer = false,
            idleTimeout = IdleTimeout.After(10.minutes),
            flowControl =
                FlowControl(
                    initialMaxData = 64L * 1024 * 1024,
                    initialMaxStreamDataBidiLocal = 16L * 1024 * 1024,
                    initialMaxStreamDataBidiRemote = 16L * 1024 * 1024,
                ),
            incomingStreams = IncomingStreams.Accept(bidirectional = QuicStreamLimit(1_000_000u)),
        )
    val options = if (args.size > 3) base.copy(trace = Tracing.Captured(perConnectionCapture(File(args[3])))) else base
    recordedBlocking(Dispatchers.IO) {
        serveQuic(tls, options, port = args[2].toInt()) { listener ->
            println("READY port=${listener.port}")
            System.out.flush()
            listener.handleConnections { connection -> connection.handleStreams { serve(it) } }
        }.getOrElse { error("the load server was not served: $it") }
    }
}

private fun perConnectionCapture(dir: File): QuicTraceCapture {
    dir.mkdirs()
    val next = AtomicInteger()
    return QuicTraceCapture(
        captureFor = {
            val name = "conn-%05d".format(next.getAndIncrement())
            val trace = File(dir, "$name.trace")
            QuicConnectionCapture(
                // Delivery is one event at a time, so appending per event is safe and holds no descriptor open.
                sink = TraceSink { event -> trace.appendText("$event\n") },
                qlog = QlogTarget.File(File(dir, "$name.sqlog").absolutePath),
                trafficSecrets = TrafficSecretsLog.File(File(dir, "$name.keys").absolutePath),
            )
        },
        qlog = QlogDeclaration.NotBudgeted,
    )
}

private suspend fun serve(incoming: QuicIncomingStream) {
    if (incoming !is QuicStream) {
        (incoming as QuicReceiveStream).seam.readEach { }
        return
    }
    val (send, receive) = incoming
    val policy = ReadPolicy.Bounded(10.minutes)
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
                    if (mode == StreamMode.Echo) send.seam.write(chunk, policy = WritePolicy.Bounded(30.seconds))
                }.fold({ null }, { it })
        if (noData != null) break
    }
    send.finish()
}

private enum class StreamMode { Undecided, Echo, Sink }
