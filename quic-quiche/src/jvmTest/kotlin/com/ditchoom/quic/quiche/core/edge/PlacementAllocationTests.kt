package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.io.writeFully
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.quiche.ScopedReadResult
import com.ditchoom.quic.quiche.core.demux.SERVER_LOOP_THREAD
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.sched.HandlerChoice
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.testing.withDescriptorsAbove127
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.Cost)

/**
 * What placing each stream's handler apart costs, against the same handler on its connection's loop: a stream the library
 * places makes its seat, its steer and its trail's report once, and nothing for each step after. Both run the handler on
 * the server's loop thread, so that thread's exact allocation counter reads the handler's own costs and the placement's.
 */
class PlacementAllocationTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aPlacedHandlersStepsAllocateNothingMoreThanOnTheLoop() {
        val onLoop = loopBytesPerEcho(HandlerChoice.ConnectionLoop)
        val placed = loopBytesPerEcho(HandlerChoice.Auto)
        println("[placement allocation] echo: loop home %.2f B/echo, placed %.2f B/echo".format(onLoop, placed))
        assertTrue(placed <= onLoop + STEP_GATE, "a placed handler's echo allocated %.2f B, the loop's own %.2f B".format(placed, onLoop))
    }

    @Test
    fun placingAStreamCostsItsSeatOnce() {
        val onLoop = loopBytesPerStream(HandlerChoice.ConnectionLoop)
        val placed = loopBytesPerStream(HandlerChoice.Auto)
        // One line on success too, so a platform's numbers (Windows' boxed handles above all) come from any green run.
        val line = "stream: loop home [$onLoop], placed [$placed]"
        println("[placement allocation] $line")
        assertTrue(
            placed.perStream <= onLoop.perStream + SEAT_GATE,
            "placing a stream allocated %.0f B more than its loop's home (gate %d); %s".format(
                placed.perStream - onLoop.perStream,
                SEAT_GATE,
                line,
            ),
        )
    }

    /** The server loop thread's bytes per 64-byte echo on one stream, its handler placed by [choice]. */
    private fun loopBytesPerEcho(choice: HandlerChoice): Double {
        var perEcho = Double.NaN
        recordedBlocking {
            skipOnMissingNativeLib(PlacementAllocationTests::class) {
                // Its sockets above descriptor 127, as a server's are. The task's Integer cache covers them (root build.gradle.kts), so the JDK
                // selector boxes none and nothing is taken off a reading: taking 16 B a wake off boxes that were not there made the result
                // follow the number of wakes (run 51177129035: 778.91 against 777.74 B).
                withDescriptorsAbove127 {
                    val config = ServerConfig(handlers = choice, clocks = realClock.clocks)
                    withCoreServer(realClock, config, onConnection = { connection ->
                        connection.acceptEachStream { stream ->
                            while (stream.read(10.seconds) { stream.writeFully(it, 10.seconds) } is ScopedReadResult.Data<*>) Unit
                            stream.close()
                        }
                    }) { server ->
                        val client = connectCore(realClock, server.port, loops = loops, factory = BufferPool.io)
                        val stream = client.connection.openStream()
                        val payload =
                            BufferPool.io.allocate(ECHO_BYTES.bytes).apply {
                                repeat(ECHO_BYTES) { writeByte(it.toByte()) }
                                resetForRead()
                            }

                        suspend fun echo() {
                            payload.position(0)
                            stream.writeAvailable(payload, 10.seconds)
                            var received = 0
                            while (received < ECHO_BYTES) {
                                val read = stream.read(10.seconds)
                                val readBytes = read.bufferOrNull() ?: fail("the echo ended early: $read")
                                received += readBytes.remaining()
                                readBytes.freeIfNeeded()
                            }
                        }
                        repeat(WARM_UP) { echo() }
                        val loop = serverLoop()
                        // The least of a few rounds: a class loaded or a method compiled once lands in one round, not all.
                        perEcho =
                            AllocationWindows
                                .roundsOn(longArrayOf(loop), ROUNDS) { repeat(ECHOES / ROUNDS) { echo() } }
                                .smallest(0)
                                .toDouble() / (ECHOES / ROUNDS)
                        client.connection.close(QuicError.NoError)
                    }
                }
            }
        }
        return perEcho
    }

    /** The server loop thread's bytes per stream whose handler, placed by [choice], reads its one byte and closes. */
    private fun loopBytesPerStream(choice: HandlerChoice): StreamRound {
        var perStream = StreamRound.None
        recordedBlocking {
            skipOnMissingNativeLib(PlacementAllocationTests::class) {
                val handled = AtomicLong()
                withDescriptorsAbove127 {
                    val config = ServerConfig(handlers = choice, clocks = realClock.clocks)
                    withCoreServer(realClock, config, onConnection = { connection ->
                        connection.acceptEachStream { stream ->
                            when (val read = stream.read(10.seconds).bufferOrNull()) {
                                is ReadBuffer -> read.freeIfNeeded()
                                null -> Unit
                            }
                            stream.close()
                            handled.incrementAndGet()
                        }
                    }) { server ->
                        val client = connectCore(realClock, server.port, loops = loops, factory = BufferPool.io)
                        val payload = BufferPool.io.allocate(1.bytes).apply { writeByte(1) }

                        suspend fun oneStream() {
                            val target = handled.get() + 1
                            val stream = client.connection.openStream()
                            payload.position(0)
                            stream.writeAvailable(payload, 10.seconds)
                            stream.close()
                            when (val awaited = awaitCount(handled, target, 15.seconds)) {
                                is CountAwaited.Reached -> Unit
                                is CountAwaited.NotReached ->
                                    fail(
                                        "the handler of stream ${stream.streamId} did not return within ${awaited.waited}",
                                    )
                            }
                        }
                        repeat(WARM_UP) { oneStream() }
                        val loop = serverLoop()
                        var readableBefore = 0L
                        val wakes = LongArray(ROUNDS)
                        val measured =
                            AllocationWindows.roundsOn(
                                longArrayOf(loop),
                                ROUNDS,
                                beforeEach = { readableBefore = server.loop.counts.readableWakes },
                                afterEach = { wakes[it] = server.loop.counts.readableWakes - readableBefore },
                            ) { repeat(STREAMS / ROUNDS) { oneStream() } }
                        perStream =
                            measured
                                .all(0)
                                .mapIndexed { round, bytes ->
                                    StreamRound(perStream = bytes.toDouble() / (STREAMS / ROUNDS), raw = bytes, wakes = wakes[round])
                                }.minBy { it.perStream }
                        client.connection.close(QuicError.NoError)
                    }
                }
            }
        }
        return perStream
    }

    /** One round of [STREAMS] / [ROUNDS] streams: the bytes the server loop allocated and the selector wakes beside them. */
    private class StreamRound(
        val perStream: Double,
        val raw: Long,
        val wakes: Long,
    ) {
        override fun toString() =
            "%.0f B/stream = %d B over %d streams, %d readable wakes".format(
                perStream,
                raw,
                STREAMS / ROUNDS,
                wakes,
            )

        companion object {
            val None = StreamRound(Double.NaN, 0L, 0L)
        }
    }

    private fun serverLoop(): Long =
        Thread
            .getAllStackTraces()
            .keys
            .first { it.name == SERVER_LOOP_THREAD }
            .id

    private companion object {
        const val ECHO_BYTES = 64
        const val WARM_UP = 2_000
        const val ECHOES = 20_000
        const val STREAMS = 5_000
        const val ROUNDS = 5

        /** A placed step allocates nothing: the bound is the counters' own jitter. */
        const val STEP_GATE = 1.0

        /**
         * What placing a stream allocates beyond its loop's home, per stream: its `Placement.Seated` (16 B), its seat (56: its
         * stream, its operation on the connection's trail and the seat's own refs; it reports to the trail itself), its steer (72), the seat's dispatch word
         * (24) and end count (24) and the handler's context with the seat (24): 216 B itemised and 216 B measured (JDK 17 JNI and JDK 25 FFM,
         * C1, laptop, 2026-12-22: 1676 against 1460 B/stream), 221 B on the Windows runner (1677.75 less 1416.95 B was 260.8 B before the
         * seat reported to the trail itself and the steer shrank, 40 B less). The gate is that plus one object of margin on Linux and Mac,
         * and the Windows figure with 19 B to spare. It stood at 256 while 256 was the cost (1716 against 1460 B), and 1717 landed over it.
         */
        const val SEAT_GATE = 240
    }
}
