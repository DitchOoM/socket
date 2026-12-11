package com.ditchoom.benchmark.native

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.send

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
        stream.send.finish()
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
            .openStream { (send, receive) ->
                request.position(0)
                send.writeAndFinishBounded(request)
                receive.readToEnd()
            }.getOrElse { error("no stream was opened: $it") }
    }

    private companion object {
        const val SIZE = 64
    }
}

/** benchmarks/jvm's QuicBulkThroughput: one stream per op carries 16 MiB client to server in 64 KiB writes, then FIN; the op ends at the server's FIN. */
internal class QuicBulk : Bench("quicBulk", Bench.Kind.Throughput, unitsPerOp = BULK_MIB, unit = "MiB") {
    private lateinit var loopback: QuicLoopback
    private lateinit var client: QuicConnection
    private lateinit var chunk: PlatformBuffer

    override suspend fun setUp(config: Config) {
        loopback = QuicLoopback(config.certDir)
        client = loopback.client()
        chunk = client.bufferFactory.allocate(CHUNK.bytes)
        repeat(CHUNK) { chunk.writeByte('D'.code.toByte()) }
    }

    override suspend fun tearDown() {
        chunk.freeIfNeeded()
        loopback.close()
    }

    override suspend fun op() {
        client
            .openStream { (send, receive) ->
                repeat(BULK_MIB * (1024 * 1024 / CHUNK)) {
                    chunk.position(0)
                    chunk.setLimit(CHUNK)
                    send.writeBounded(chunk)
                }
                send.finish()
                receive.readToEnd()
            }.getOrElse { error("no stream was opened: $it") }
    }

    private companion object {
        const val CHUNK = 64 * 1024
        const val BULK_MIB = 16
    }
}
