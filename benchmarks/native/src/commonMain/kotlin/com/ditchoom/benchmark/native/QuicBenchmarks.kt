@file:OptIn(InternalQuicApi::class, com.ditchoom.io.InternalIoApi::class, EngineApi::class, com.ditchoom.io.ExperimentalIoApi::class)

package com.ditchoom.benchmark.native

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.receive
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.openStream
import com.ditchoom.quic.read
import com.ditchoom.quic.write
import com.ditchoom.sansio.EngineApi
import kotlinx.coroutines.withTimeoutOrNull

/** benchmarks/jvm's QuicLongLivedStreamRoundTrip: one open bidirectional stream, [size] bytes written and read back. */
internal class QuicLongLived(
    private val size: Int,
) : Bench("quicLongLived$size", Bench.Kind.Latency) {
    private lateinit var loopback: QuicLoopback
    private lateinit var stream: QuicStream
    private lateinit var request: PlatformBuffer

    override suspend fun setUp(config: Config) {
        loopback = QuicLoopback(config.certDir)
        stream = loopback.client().openBenchStream()
        request = loopback.client().bufferFactory.allocate(size.bytes)
        request.writeByte(ECHO_MARKER)
        repeat(size - 1) { request.writeByte('r'.code.toByte()) }
        request.resetForRead()
    }

    override suspend fun tearDown() {
        stream.send.closeWrite()
        request.freeIfNeeded()
        loopback.close()
    }

    override suspend fun op() {
        request.position(0)
        stream.send.writeBounded(request)
        stream.receive.readExactly(size)
    }
}

/** benchmarks/jvm's QuicStreamPerRequest: open, write 64 bytes with FIN, read the echo to the server's FIN, close. */
internal class QuicStreamPerRequest : Bench("quicStreamPerRequest64", Bench.Kind.Latency) {
    private lateinit var loopback: QuicLoopback
    private lateinit var client: QuicConnection
    private lateinit var request: PlatformBuffer

    override val allocationOps: Int = 1_000

    override suspend fun setUp(config: Config) {
        loopback = QuicLoopback(config.certDir)
        client = loopback.client()
        request = client.bufferFactory.allocate(SIZE.bytes)
        request.writeByte(ECHO_MARKER)
        repeat(SIZE - 1) { request.writeByte('r'.code.toByte()) }
        request.resetForRead()
    }

    override suspend fun tearDown() {
        request.freeIfNeeded()
        loopback.close()
    }

    override suspend fun op() {
        client
            .openStream { 
                request.position(0)
                send.writeAndFinishBounded(request)
                receive.readToEnd()
            }.getOrElse { error("no stream was opened: $it") }
    }

    private companion object {
        const val SIZE = 64
    }
}

/** benchmarks/jvm's QuicBulkThroughput: one stream per op carries 16 MiB client to server in [chunkBytes] writes (64 KiB, or 1 KiB as quicBulk1k), then FIN; the op ends at the server's FIN. */
internal class QuicBulk(
    private val chunkBytes: Int = 64 * 1024,
) : Bench(if (chunkBytes == 64 * 1024) "quicBulk" else "quicBulk1k", Bench.Kind.Throughput, unitsPerOp = BULK_MIB, unit = "MiB") {
    private lateinit var loopback: QuicLoopback
    private lateinit var client: QuicConnection
    private lateinit var chunk: PlatformBuffer

    override suspend fun setUp(config: Config) {
        loopback = QuicLoopback(config.certDir)
        client = loopback.client()
        chunk = client.bufferFactory.allocate(chunkBytes.bytes)
        repeat(chunkBytes) { chunk.writeByte('D'.code.toByte()) }
    }

    override suspend fun tearDown() {
        chunk.freeIfNeeded()
        loopback.close()
    }

    override suspend fun op() {
        client
            .openStream { 
                repeat(BULK_MIB * (1024 * 1024 / chunkBytes)) {
                    chunk.position(0)
                    chunk.setLimit(chunkBytes)
                    send.writeBounded(chunk)
                }
                send.closeWrite()
                receive.readToEnd()
            }.getOrElse { error("no stream was opened: $it") }
    }

    private companion object {
        const val BULK_MIB = 16
    }
}

/**
 * One datagram round trip over the loopback, the client's reply read as the public API lends it: `receive { it.payload }`, a lease
 * taken and ended around the datagram. The server echoes each datagram in place (`receiveEach { send(it.unguarded()) }`). The objects a
 * round trip allocates beside [QuicDatagramRaw]'s are what the guard costs on this platform.
 */
internal class QuicDatagramGuarded(
    private val size: Int,
) : Bench("quicDatagramGuarded$size", Bench.Kind.Latency) {
    private lateinit var loopback: QuicLoopback
    private lateinit var client: QuicConnection
    private lateinit var payload: PlatformBuffer

    override suspend fun setUp(config: Config) {
        loopback = QuicLoopback(config.certDir, withDatagrams = true)
        client = loopback.client()
        payload = client.bufferFactory.allocate(size.bytes)
        repeat(size) { payload.writeByte('d'.code.toByte()) }
        payload.resetForRead()
    }

    override suspend fun tearDown() {
        payload.freeIfNeeded()
        loopback.close()
    }

    override suspend fun op() {
        payload.position(0)
        check(client.datagramEndpoint().send(payload) === DatagramSend.Sent) { "the datagram was not sent" }
        val got = withTimeoutOrNull(IO_TIMEOUT) { client.datagramEndpoint().receive { it.payload.remaining } } ?: error("the echo did not arrive")
        check(got is DatagramReceipt.Received && got.value == size) { "the echo was $got" }
    }
}

/** [QuicDatagramGuarded] with the raw, unguarded batch the engine hands the guarded one: the same round trip with no lease. */
internal class QuicDatagramRaw(
    private val size: Int,
) : Bench("quicDatagramRaw$size", Bench.Kind.Latency) {
    private lateinit var loopback: QuicLoopback
    private lateinit var client: QuicConnection
    private lateinit var payload: PlatformBuffer

    override suspend fun setUp(config: Config) {
        loopback = QuicLoopback(config.certDir, withDatagrams = true)
        client = loopback.client()
        payload = client.bufferFactory.allocate(size.bytes)
        repeat(size) { payload.writeByte('d'.code.toByte()) }
        payload.resetForRead()
    }

    override suspend fun tearDown() {
        payload.freeIfNeeded()
        loopback.close()
    }

    override suspend fun op() {
        payload.position(0)
        check(client.datagramEndpoint().send(payload) === DatagramSend.Sent) { "the datagram was not sent" }
        val got = withTimeoutOrNull(IO_TIMEOUT) { client.datagramEndpoint().receive { it.unguarded().remaining() } } ?: error("the echo did not arrive")
        check(got is DatagramReceipt.Received && got.value == size) { "the echo was $got" }
    }
}
