package com.ditchoom.benchmark

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.openStream
import com.ditchoom.quic.send
import com.ditchoom.quic.write
import kotlinx.coroutines.runBlocking
import org.openjdk.jmh.annotations.Benchmark
import org.openjdk.jmh.annotations.BenchmarkMode
import org.openjdk.jmh.annotations.Level
import org.openjdk.jmh.annotations.Mode
import org.openjdk.jmh.annotations.OperationsPerInvocation
import org.openjdk.jmh.annotations.OutputTimeUnit
import org.openjdk.jmh.annotations.Param
import org.openjdk.jmh.annotations.Scope
import org.openjdk.jmh.annotations.Setup
import org.openjdk.jmh.annotations.State
import org.openjdk.jmh.annotations.TearDown
import java.util.concurrent.TimeUnit
import com.ditchoom.outcome.getOrElse as outcomeGetOrElse

/*
 * QUIC over loopback, both ends in this JVM. The QUIC benchmarks use JMH annotations directly (this
 * module is JVM-only) because SampleTime — the mode that reports p50/p99, not just a mean — has no
 * kotlinx-benchmark equivalent. One op = one complete exchange; each op runs in its own runBlocking
 * on the JMH thread, which costs about a microsecond against a round trip of hundreds.
 */

/**
 * One long-lived bidirectional stream: write [size] bytes, read until all [size] come back. This is
 * the steady-state request/response latency of an established connection: no stream setup, no FIN.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.SampleTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
open class QuicLongLivedStreamRoundTrip {
    @Param("64", "1024")
    var size: Int = 0

    private lateinit var loopback: QuicLoopback
    private lateinit var stream: QuicStream
    private lateinit var request: PlatformBuffer

    @Setup(Level.Trial)
    fun setUp() {
        assertQuicheBackend()
        loopback = QuicLoopback()
        stream = runBlocking { loopback.client.openBenchStream() }
        request = loopback.client.bufferFactory.allocate(size.bytes)
        request.writeByte(ECHO_MARKER)
        repeat(size - 1) { request.writeByte('r'.code.toByte()) }
        request.resetForRead()
    }

    @TearDown(Level.Trial)
    fun tearDown() {
        runBlocking { stream.send.closeWrite() }
        request.freeIfNeeded()
        loopback.close()
    }

    @Benchmark
    fun roundTrip(): Int =
        runBlocking {
            request.position(0)
            stream.send.writeBounded(request)
            stream.receive.readExactly(size)
        }
}

/**
 * [QuicLongLivedStreamRoundTrip] with the request built by `write { }` in the connection's own memory, each op: the bytes the
 * builder wrote are what the stream's queue sends (a 64 B run, or a 64 KiB request of several runs), where a plain write of a
 * buffer copies them into the queue's own chunks. 64 and 65,536 bytes.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.SampleTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
open class QuicBuilderWriteRoundTrip {
    @Param("64", "65536")
    var size: Int = 0

    private lateinit var loopback: QuicLoopback
    private lateinit var stream: QuicStream

    @Setup(Level.Trial)
    fun setUp() {
        assertQuicheBackend()
        loopback = QuicLoopback()
        stream = runBlocking { loopback.client.openBenchStream() }
    }

    @TearDown(Level.Trial)
    fun tearDown() {
        runBlocking { stream.send.closeWrite() }
        loopback.close()
    }

    @Benchmark
    fun roundTrip(): Int =
        runBlocking {
            stream.send
                .write {
                    writeByte(ECHO_MARKER)
                    var left = size - 1
                    while (left >= 8) {
                        writeLong(0x7272727272727272L)
                        left -= 8
                    }
                    while (left-- > 0) writeByte('r'.code.toByte())
                }.outcomeGetOrElse { error("not written: $it") }
            stream.receive.readExactly(size)
        }
}

/**
 * A new stream per request: open, write 64 bytes, FIN, read the echo to the server's FIN, close. The
 * shape HTTP/3 requests take, and the shape quic-bench.yaml's `rr_p50_us` has always measured.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.SampleTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
open class QuicStreamPerRequest {
    private lateinit var loopback: QuicLoopback
    private lateinit var request: PlatformBuffer

    @Setup(Level.Trial)
    fun setUp() {
        assertQuicheBackend()
        loopback = QuicLoopback()
        request = loopback.client.bufferFactory.allocate(SIZE.bytes)
        request.writeByte(ECHO_MARKER)
        repeat(SIZE - 1) { request.writeByte('r'.code.toByte()) }
        request.resetForRead()
    }

    @TearDown(Level.Trial)
    fun tearDown() {
        request.freeIfNeeded()
        loopback.close()
    }

    @Benchmark
    fun requestResponse(): Int =
        runBlocking {
            loopback.client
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

/**
 * Bulk transfer: one stream per op carries [BULK_MIB] MiB client to server in 64 KiB writes, then FIN,
 * and the op ends when the server's FIN (sent after it has read everything) arrives. Each MiB counts as
 * one JMH operation, so the score reads directly as MiB/s.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
open class QuicBulkThroughput {
    private lateinit var loopback: QuicLoopback
    private lateinit var chunk: PlatformBuffer

    @Setup(Level.Trial)
    fun setUp() {
        assertQuicheBackend()
        loopback = QuicLoopback()
        // Filled once and re-sent: a write leaves the bytes in place, so rewinding is all a resend needs
        // and the loop measures the transport, not the filling.
        chunk = loopback.client.bufferFactory.allocate(CHUNK.bytes)
        repeat(CHUNK) { chunk.writeByte('D'.code.toByte()) }
    }

    @TearDown(Level.Trial)
    fun tearDown() {
        chunk.freeIfNeeded()
        loopback.close()
    }

    @Benchmark
    @OperationsPerInvocation(BULK_MIB)
    fun mibPerSecond(): Int =
        runBlocking {
            loopback.client
                .openStream {
                    repeat(BULK_MIB * (1024 * 1024 / CHUNK)) {
                        chunk.position(0)
                        chunk.setLimit(CHUNK)
                        send.writeBounded(chunk)
                    }
                    send.closeWrite()
                    receive.readToEnd()
                }.getOrElse { error("no stream was opened: $it") }
        }

    private companion object {
        const val CHUNK = 64 * 1024
        const val BULK_MIB = 16
    }
}

/** Opens a stream or stops the benchmark: a benchmark has nothing to do on a connection that opens none. */
internal suspend fun QuicConnection.openBenchStream(): QuicStream = open().getOrElse { error("no stream was opened: $it") }

/** One write bounded by [IO_TIMEOUT], the bound the byte-stream benchmarks wrote with. */
internal suspend fun QuicSendStream.writeBounded(buffer: com.ditchoom.buffer.ReadBuffer) = write(buffer, Deadline.Within(IO_TIMEOUT))

/** The last write of a stream, with its FIN, bounded by [IO_TIMEOUT]. */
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

/**
 * The 64-byte long-lived round trip while ANOTHER stream on the same connection is served by a handler
 * that blocks its thread for [BLOCKING_HANDLER_MILLIS] per request, driven back to back from a background
 * thread. A handler runs on the application's dispatcher, never on the transport's event loop, so the
 * blocked handler must not show up here: this should read like [QuicLongLivedStreamRoundTrip]. On the
 * owned-loop spike, which ran handlers on the loop, it read 7.8 ms.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.SampleTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
open class QuicRoundTripBesideBlockingHandler {
    private lateinit var loopback: QuicLoopback
    private lateinit var stream: QuicStream
    private lateinit var request: PlatformBuffer

    @Volatile
    private var running = true
    private lateinit var blocker: Thread

    @Setup(Level.Trial)
    fun setUp() {
        assertQuicheBackend()
        loopback = QuicLoopback()
        stream = runBlocking { loopback.client.openBenchStream() }
        request = loopback.client.bufferFactory.allocate(SIZE.bytes)
        request.writeByte(ECHO_MARKER)
        repeat(SIZE - 1) { request.writeByte('r'.code.toByte()) }
        request.resetForRead()
        // Its own connection: a connection's stream handlers take turns, so a handler that blocks its thread holds up
        // every other stream of that connection by design; what must not wait is the neighbour connection.
        val neighbour = loopback.connectAnother()
        val blockingStream = runBlocking { neighbour.openBenchStream() }
        val blockingRequest = neighbour.bufferFactory.allocate(SIZE.bytes)
        blockingRequest.writeByte(BLOCKING_ECHO_MARKER)
        repeat(SIZE - 1) { blockingRequest.writeByte('r'.code.toByte()) }
        blockingRequest.resetForRead()
        blocker =
            kotlin.concurrent.thread(name = "blocking-neighbour", isDaemon = true) {
                runBlocking {
                    while (running) {
                        blockingRequest.position(0)
                        blockingStream.send.writeBounded(blockingRequest)
                        blockingStream.receive.readExactly(SIZE)
                    }
                }
            }
    }

    @TearDown(Level.Trial)
    fun tearDown() {
        running = false
        blocker.join(5_000)
        request.freeIfNeeded()
        loopback.close()
    }

    @Benchmark
    fun roundTrip(): Int =
        runBlocking {
            request.position(0)
            stream.send.writeBounded(request)
            stream.receive.readExactly(SIZE)
        }

    private companion object {
        const val SIZE = 64
    }
}
