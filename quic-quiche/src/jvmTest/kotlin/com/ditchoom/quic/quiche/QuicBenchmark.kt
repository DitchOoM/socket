package com.ditchoom.quic.quiche

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.Deadline
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.ClientMigration
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.ObservableQuicLink
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamLimit
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.fold
import com.ditchoom.quic.forServer
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.read
import com.ditchoom.quic.readEach
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Watch
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.pathOf
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.SlowStep
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.io.File
import kotlin.system.exitProcess
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * A QUIC loopback benchmark: one in-process server, one client, four workloads.
 *
 *  - `bulk_mbps`: one stream carries [BULK_BYTES] client → server, the server acknowledges with FIN.
 *  - `rr_p50_us` / `rr_p99_us`: [RR_ROUNDS] sequential 64-byte request/response round trips, one stream each.
 *  - `handshakes_per_s`: [HANDSHAKES] sequential connect + close.
 *  - `streams_mbps`: [PARALLEL_STREAMS] concurrent streams of [STREAM_BYTES] each.
 *
 * Usage: QuicBenchmarkKt <cert.crt> <cert.key> <out.json> [label]
 *
 * Run from the quic-echo fat jar (`java -cp quic-echo.jar com.ditchoom.quic.quiche.QuicBenchmarkKt …`) by
 * .github/workflows/quic-bench.yaml, which also runs it under `tc netem` and compares against the last
 * main run. Each workload is warmed once, unmeasured. The numbers are for trend-spotting on one machine
 * shape, not for comparing across machines.
 */
private const val BULK_BYTES = 256L * 1024 * 1024
private const val RR_ROUNDS = 2_000
private const val HANDSHAKES = 200
private const val PARALLEL_STREAMS = 64
private const val STREAM_BYTES = 4L * 1024 * 1024
private const val CHUNK = 64 * 1024

/** The connect's timeout bounds the handshake; a loaded runner can outlive the 15 s default. */
private val CONNECT_TIMEOUT = 10.minutes
private val IO_TIMEOUT = 60.seconds

fun main(args: Array<String>) {
    require(args.size in 3..4) { "Usage: QuicBenchmark <cert.crt> <cert.key> <out.json> [label]" }
    val tls = QuicTlsConfig.of(pemIdentity(pathOf(args[0]), pathOf(args[1])))
    val out = File(args[2])
    val label = args.getOrElse(3) { "loopback" }
    val scale = (System.getenv("QUIC_BENCH_SCALE")?.toDoubleOrNull() ?: 1.0).coerceIn(0.01, 10.0)
    val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("bench")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(60.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withMigration(ClientMigration.Never)
            .withFlowControl(
                FlowControl.Default
                    .withInitialMaxData((64L * 1024 * 1024).bytes)
                    .withInitialMaxStreamDataBidiLocal((16L * 1024 * 1024).bytes)
                    .withInitialMaxStreamDataBidiRemote((16L * 1024 * 1024).bytes),
            ).withIncomingStreams(IncomingStreams.Accept(bidirectional = QuicStreamLimit(10_000u)))
    val results =
        recordedBlocking(Dispatchers.IO) {
            serveQuic(tls, options.forServer(), BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral)) { listener ->
                val serverJob =
                    launch {
                        listener.serve {
                            observed(this)
                            acceptEachStream { sinkOrEcho(this) }
                        }
                    }
                try {
                    val port = listener.port
                    linkedMapOf(
                        "bulk_mbps" to bulk(port.number, options, (BULK_BYTES * scale).toLong()),
                        "streams_mbps" to parallelStreams(port.number, options, (STREAM_BYTES * scale).toLong()),
                    ) + requestResponse(port.number, options, (RR_ROUNDS * scale).toInt().coerceAtLeast(10)) +
                        ("handshakes_per_s" to handshakes(port.number, options, (HANDSHAKES * scale).toInt().coerceAtLeast(5)))
                } finally {
                    serverJob.cancel()
                }
            }.getOrElse { error("the benchmark server was not served: $it") }
        }
    val json =
        buildString {
            append("{\"label\":\"").append(label).append("\",\"results\":{")
            append(results.entries.joinToString(",") { (k, v) -> "\"$k\":${"%.1f".format(v)}" })
            append("}}")
        }
    out.writeText(json + "\n")
    println(json)
    exitProcess(0)
}

/**
 * The server: a stream whose first byte is 'E' is echoed (request/response); anything else is drained
 * and answered with FIN alone once its FIN arrives (throughput).
 */
private suspend fun sinkOrEcho(incoming: QuicIncomingStream) {
    if (incoming !is QuicStream) {
        (incoming as QuicReceiveStream).seam.readEach { }
        return
    }
    val (send, receive) = incoming
    val policy = Deadline.Within(IO_TIMEOUT)
    var echo: Boolean? = null
    while (true) {
        val noData =
            receive
                .seam
                .read(policy) { chunk ->
                    if (echo == null) echo = chunk.remaining() > 0 && chunk[chunk.position()] == 'E'.code.toByte()
                    if (echo == true) send.seam.write(chunk, policy = Deadline.Within(30.seconds))
                }.fold({ null }, { it })
        if (noData != null) break
    }
    send.closeWrite()
}

/** Opens a stream or stops the benchmark: a benchmark has nothing to do on a connection that opens none. */
private suspend fun QuicConnection.openBenchStream(): QuicStream = open().getOrElse { error("no stream was opened: $it") }

/** With QUIC_BENCH_OBSERVE set, every connection is told to an observer that keeps nothing: what observing costs. */
@OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)
private val benchWatch: Watch =
    if (System.getenv("QUIC_BENCH_OBSERVE") != null) TransportConfig.Default.observe(AllLayers.Info, Observer { }).watch else Watch.Off

private fun observed(connection: QuicConnection): QuicConnection {
    val watch = benchWatch
    if (watch is Watch.On &&
        connection is ObservableQuicLink
    ) {
        connection.observe(watch, LinkNames.next("quic"), (SlowStep.Over.of(100.milliseconds) as SlowStep.Over.Made.Ok).slowStep)
    }
    return connection
}

/** Connects to the benchmark server and runs [block]; a benchmark that cannot connect stops. */
private suspend fun <R> connected(
    port: Int,
    options: QuicClientOptions,
    block: suspend (QuicConnection) -> R,
): R =
    connectQuic(Dial("127.0.0.1", port), options, timeout = CONNECT_TIMEOUT) { block(observed(it)) }.getOrElse {
        error("the benchmark client did not connect: $it")
    }

/** Send [bytes] on [stream], FIN, and wait for the server's FIN: the transfer is complete when it is acknowledged. */
private suspend fun push(
    connection: QuicConnection,
    bytes: Long,
) {
    val (send, receive) = connection.openBenchStream()
    // Filled once and re-sent: a write is zero-copy and leaves the bytes in place, so rewinding is all a
    // resend needs, and the loop measures the transport rather than the filling.
    val buf = connection.bufferFactory.allocate(CHUNK.bytes)
    try {
        repeat(CHUNK) { buf.writeByte('D'.code.toByte()) }
        var left = bytes
        while (left > 0) {
            val n = minOf(left, CHUNK.toLong()).toInt()
            buf.position(0)
            buf.setLimit(n)
            send.seam.write(buf, policy = Deadline.Within(IO_TIMEOUT))
            left -= n
        }
    } finally {
        buf.freeIfNeeded()
    }
    send.closeWrite()
    receive.drain()
}

/** Reads until the peer's FIN or the stream ends otherwise, discarding the bytes. */
private suspend fun QuicReceiveStream.drain() {
    val policy = Deadline.Within(IO_TIMEOUT)
    while (seam.read(policy) { }.fold({ true }, { false })) {
        // Each chunk is released when the block returns.
    }
}

private fun mbps(
    bytes: Long,
    elapsed: Duration,
): Double = bytes * 8.0 / 1_000_000.0 / (elapsed.inWholeMicroseconds / 1_000_000.0)

private suspend fun bulk(
    port: Int,
    options: QuicClientOptions,
    bytes: Long,
): Double =
    connected(port, options) { connection ->
        push(connection, bytes / 8) // warm-up
        val start = TimeSource.Monotonic.markNow()
        push(connection, bytes)
        mbps(bytes, start.elapsedNow())
    }

private suspend fun parallelStreams(
    port: Int,
    options: QuicClientOptions,
    perStream: Long,
): Double =
    connected(port, options) { connection ->
        push(connection, perStream) // warm-up
        val start = TimeSource.Monotonic.markNow()
        coroutineScope { (1..PARALLEL_STREAMS).map { async { push(connection, perStream) } }.awaitAll() }
        mbps(perStream * PARALLEL_STREAMS, start.elapsedNow())
    }

private suspend fun requestResponse(
    port: Int,
    options: QuicClientOptions,
    rounds: Int,
): Map<String, Double> =
    connected(port, options) { connection ->
        val request = connection.bufferFactory.allocate(64.bytes)
        try {
            request.writeByte('E'.code.toByte())
            repeat(63) { request.writeByte('r'.code.toByte()) }

            suspend fun once(): Long {
                val start = TimeSource.Monotonic.markNow()
                val (send, receive) = connection.openBenchStream()
                request.position(0)
                request.setLimit(64)
                send.seam.write(request, SendEnd.Finish, Deadline.Within(30.seconds))
                var got = 0
                val policy = Deadline.Within(30.seconds)
                while (got < 64) {
                    if (receive.seam.read(policy) { got += it.remaining() }.fold({ false }, { true })) break
                }
                receive.drain()
                return start.elapsedNow().inWholeMicroseconds
            }
            repeat(rounds / 10) { once() } // warm-up
            val samples = LongArray(rounds) { once() }.sorted()
            mapOf(
                "rr_p50_us" to samples[samples.size / 2].toDouble(),
                "rr_p99_us" to samples[(samples.size * 99) / 100].toDouble(),
            )
        } finally {
            request.freeIfNeeded()
        }
    }

private suspend fun handshakes(
    port: Int,
    options: QuicClientOptions,
    count: Int,
): Double {
    connected(port, options) { } // warm-up
    val start = TimeSource.Monotonic.markNow()
    repeat(count) { connected(port, options) { } }
    return count / (start.elapsedNow().inWholeMicroseconds / 1_000_000.0)
}
