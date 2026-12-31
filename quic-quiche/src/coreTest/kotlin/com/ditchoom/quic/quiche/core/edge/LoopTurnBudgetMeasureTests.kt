package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.FrameSize
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.io.decode.DecodePolicy
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.forServer
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.read
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private val realClock = RealClock(RealTime.Measurement)

/** A 64-byte frame: its length, then filler. A fixed size, so the loop decodes it on its own thread. */
private class Beat(
    val spinNanos: Long,
)

private class BeatCodec(
    private val spinNanos: () -> Long,
) : Codec<Beat>,
    FrameDetector {
    override val wireSize: WireSize = WireSize.exact(64.bytes)

    override fun encode(
        buffer: WriteBuffer,
        value: Beat,
        context: EncodeContext,
    ) {
        buffer.writeInt(64)
        repeat(60) { buffer.writeByte(0) }
    }

    override fun decode(
        buffer: ReadBuffer,
        context: DecodeContext,
    ): Beat {
        buffer.position(buffer.position() + buffer.readInt() - 4)
        val until = TimeSource.Monotonic.markNow()
        val nanos = spinNanos()
        while (until.elapsedNow().inWholeNanoseconds < nanos) Unit
        return Beat(nanos)
    }

    override fun frameSize(
        stream: StreamProcessor,
        baseOffset: Int,
    ): FrameSize =
        if (stream.available() < baseOffset + 4) FrameSize.NeedsMoreData else FrameSize.declared(0, stream.peekInt(baseOffset).toLong())
}

/**
 * Measures the loop's turn budget ([DecodePolicy.turnBudgetNanos]): how long one decode may hold a loop before the
 * connections that share it notice. One loop serves a ping-pong connection A and a connection B whose frames decode on the
 * loop for X microseconds each, every millisecond; the table is A's round-trip p50, p99 and p99.9 against X. The budget is the
 * largest X whose A p99 is within 1.5 times A's p99 with X = 0 (docs/perf-log.md). Prints `LOOP-TURN X p50 p99 p999` rows; it
 * asserts only that A kept running, because the numbers are the machine's.
 */
class LoopTurnBudgetMeasureTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun theLoopTurnTableIsMeasured() =
        recordedBlocking {
            var spin = 0L
            // A's frames and the server's decode for nothing; only B's frames, decoded by the client's loop, spin.
            val codec = BeatCodec { 0L }
            val spinning = BeatCodec { spin }
            withCoreServer(
                realClock,
                options =
                    coreTestOptions
                        .withApplicationProtocols(
                            listOf(PING_PONG, BEATS),
                        ).forServer(),
                onConnection = { core ->
                    val connection = core.public()
                    if (connection.handshake.applicationProtocol == PING_PONG) {
                        connection.acceptEachStream {
                            val stream = this as QuicStream
                            val reply = frame()
                            try {
                                while (true) {
                                    val more =
                                        stream.receive.seam
                                            .read(codec, codec, MAX) { it }
                                            .fold({ true }, { false })
                                    if (!more) break
                                    if (stream.send.seam.write(reply.again()) !is StreamWrite.Written) break
                                }
                            } finally {
                                reply.freeIfNeeded()
                            }
                        }
                    } else {
                        connection.acceptEachStream {
                            val stream = this as QuicStream
                            // B's stream: the client's first frame opens it; then a frame every millisecond.
                            stream.receive.seam.read(codec, codec, MAX) { it }
                            val beat = frame()
                            try {
                                while (stream.send.seam.write(beat.again()) is StreamWrite.Written) delay(1.milliseconds)
                            } finally {
                                beat.freeIfNeeded()
                            }
                        }
                    }
                },
            ) { server ->
                // Each connection says whose it is by its protocol: which of two connections a server's handlers get first is nobody's promise.
                val aCore = connectAs(PING_PONG, server.port)
                val a = aCore.connection.public()
                val bCore = connectAs(BEATS, server.port)
                val b = bCore.connection.public()
                val (aSend, aReceive) = a.open().getOrElse { error("no stream") }
                val (bSend, bReceive) = b.open().getOrElse { error("no stream") }
                val bFrame = frame()
                val aFrame = frame()
                val bReading: Job =
                    launch {
                        bSend.seam.write(bFrame)
                        while (true) bReceive.seam.read(spinning, spinning, MAX) { it }.getOrElse { return@launch }
                    }

                // The frames are written again and again (a write borrows its buffer) and freed once, after the table, so no
                // allocation or free falls inside a timed round trip.
                suspend fun roundTrip() {
                    aSend.seam.write(aFrame.again())
                    aReceive.seam.read(codec, codec, MAX) { it }.getOrElse { error("A's reply") }
                }
                println("LOOP-TURN-HEADER spinMicros p50us p99us p999us rounds")
                for (repeat in 1..REPEATS) {
                    for (micros in if (repeat % 2 == 1) SPINS.toList() else SPINS.reversed()) {
                        spin = micros * 1_000L
                        delay(200.milliseconds)
                        repeat(WARM_UP) { roundTrip() }
                        val taken = LongArray(ROUNDS)
                        withTimeout(120.seconds) {
                            for (i in 0 until ROUNDS) {
                                val from = TimeSource.Monotonic.markNow()
                                roundTrip()
                                taken[i] = from.elapsedNow().inWholeNanoseconds
                            }
                        }
                        taken.sort()

                        fun at(q: Double) = taken[minOf(ROUNDS - 1, (ROUNDS * q).toInt())] / 1000.0
                        println("LOOP-TURN $micros ${at(0.5)} ${at(0.99)} ${at(0.999)} $ROUNDS repeat=$repeat")
                    }
                }
                println(
                    "LOOP-TURN A decoded inside=${aCore.connection.counts.framesDecodedInside} overruns=${aCore.connection.counts.decodeOverruns} (the 64-byte frames the watchdog judged)",
                )
                println(
                    "LOOP-TURN B decoded inside=${bCore.connection.counts.framesDecodedInside} by reader=${bCore.connection.counts.framesDecodedByReader}",
                )
                bReading.cancelAndJoin()
                aFrame.freeIfNeeded()
                bFrame.freeIfNeeded()
                assertTrue(true)
                a.close()
                b.close()
            }
        }

    private suspend fun connectAs(
        whose: ApplicationProtocol,
        port: Int,
    ): CoreClient = connectCore(realClock, port, loops = loops, options = coreTestOptions.withApplicationProtocols(listOf(whose)))

    private fun ReadBuffer.again(): ReadBuffer = also { position(0) }

    private fun frame(): ReadBuffer =
        BufferPool.io.allocate(64.bytes).apply {
            writeInt(64)
            repeat(60) { writeByte(0) }
            resetForRead()
        }

    private companion object {
        /** A's: the server answers each frame with one. */
        val PING_PONG = ApplicationProtocol("ping-pong")

        /** B's: the server sends a frame every millisecond. */
        val BEATS = ApplicationProtocol("beats")
        val MAX: ByteCount = 64.bytes * 1024
        val SPINS = longArrayOf(0, 10, 25, 50, 100, 200, 400)
        const val WARM_UP = 2_000
        const val ROUNDS = 20_000
        const val REPEATS = 3
    }
}
