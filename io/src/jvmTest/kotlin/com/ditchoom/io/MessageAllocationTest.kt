@file:OptIn(InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.message.Boundary
import com.ditchoom.io.message.ChannelReader
import com.ditchoom.io.message.MessageChannel
import com.ditchoom.io.message.MessageLimit
import com.ditchoom.io.message.MessagePiece
import com.ditchoom.io.message.MessagePieces
import com.ditchoom.io.message.MessageSends
import com.ditchoom.io.message.ReceivedMessage
import com.ditchoom.io.message.SendsOver
import com.ditchoom.io.message.asStream
import com.ditchoom.io.message.readEach
import com.ditchoom.io.message.receive
import com.ditchoom.io.message.send
import com.ditchoom.io.message.sendPieces
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TransferFailed
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.testshared.AllocationWindows
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days

/**
 * A piece of a message costs nothing: reading a message whose pieces are there (lending the message, each piece and ending both leases),
 * sending a message, and reading and writing a channel as a stream allocate 0 B per piece on the calling thread. Runs in
 * `jvmAllocationTest` and, with C2 off where nothing is scalar-replaced, in `jvmAllocationC1Test`.
 */
class MessageAllocationTest {
    private inline fun leastBytes(round: () -> Unit): Long {
        repeat(WARM_UP) { round() }
        return AllocationWindows.smallestOf { repeat(ROUNDS) { round() } } / ROUNDS
    }

    /** Endless pieces: the same buffer, rewound, in four-piece messages (More, More, More, End). */
    private class Endless(
        private val bytes: ReadBuffer,
    ) : MessagePieces<Unit> {
        private val piece = MessagePiece(Unit)
        private var index = 0

        override fun now(): Any {
            bytes.position(0)
            index = (index + 1) and 3
            return piece.set(Unit, bytes, if (index == 0) Boundary.End else Boundary.More)
        }

        override suspend fun next(deadline: Duration): Any = error("a piece is always there")

        override fun stop(reason: End.Overrun) = Unit

        override fun readBy(reader: ChannelReader) = Unit
    }

    /** As [Endless], but each piece is waited for: nothing is there without a wait. */
    private class Late(
        private val pieces: Endless,
    ) : MessagePieces<Unit> by pieces {
        override fun now(): Any = NotNow

        override suspend fun next(deadline: Duration): Any = pieces.now()
    }

    /** A clock that costs nothing to read: the process's own makes a mark of 24 B where the compiler does not remove it. */
    private object Ticks : Clock {
        private var time = 0L

        override fun now(): Nanos = Nanos(time++)

        override suspend fun sleepUntil(time: Nanos) = error("nothing here sleeps")
    }

    private class Sink : MessageSends<Unit> {
        override val clock: Clock = VirtualClock()
        override val memory: BufferFactory get() = BufferFactory.Default
        override val over = SendsOver()

        override fun pieceNow(
            kind: Unit,
            bytes: ReadBuffer,
            boundary: Boundary,
        ): Any {
            bytes.position(bytes.limit())
            return Unit
        }

        override suspend fun pieceWaiting(
            kind: Unit,
            bytes: ReadBuffer,
            boundary: Boundary,
            deadline: Duration,
        ): Any = error("a piece is always taken at once")

        override fun abandon() = Unit
    }

    private class Channel(
        private val view: ReceivedMessage<Unit>,
        override val peerMax: MessageLimit,
    ) : MessageChannel<Unit, NoCode> {
        override val readPolicy: Deadline = Deadline.UntilClosed
        override val writePolicy: Deadline = Deadline.UntilClosed
        override val maxMessage: MessageLimit = MessageLimit.Default

        @InternalIoApi
        override val scopedMessages: ReceivedMessage<Unit> = view

        @InternalIoApi
        override val scopedMessageSends: MessageSends<Unit> = Sink()

        override suspend fun closeWrite(): Outcome<Unit, TransferFailed> = Outcome.Ok

        override fun reset(code: NoCode) = Unit
    }

    private fun channel(max: MessageLimit = MessageLimit.Default): Channel {
        val bytes = BufferFactory.Default.allocate(MESSAGE.bytes)
        repeat(MESSAGE) { bytes.writeByte(1) }
        bytes.resetForRead()
        return Channel(ReceivedMessage(Endless(bytes), MessageLimit.Default, BufferFactory.Default, StillClock), max)
    }

    @Test
    fun readingAMessageAPieceAtATimeAllocatesNothing() =
        runBlocking {
            val channel = channel()
            var sum = 0
            val least =
                leastBytes {
                    channel.receive { readEach { sum += remaining } }.fold({ }, { error("$it") })
                }
            assertEquals(0L, least, "a 4-piece message read allocated $least B on the calling thread")
        }

    /** The one wait of a bounded receive is counted in the reader's own fields: the clock is asked, and nothing is made. */
    @Test
    fun waitingForEachPieceWithOneDeadlineAllocatesNoMoreThanWaitingWithNone() =
        runBlocking {
            val bytes = BufferFactory.Default.allocate(MESSAGE.bytes)
            repeat(MESSAGE) { bytes.writeByte(1) }
            bytes.resetForRead()
            val view = ReceivedMessage(Late(Endless(bytes)), MessageLimit.Default, BufferFactory.Default, Ticks)
            val channel = Channel(view, MessageLimit.Default)
            val bounded = Deadline.Within(1.days)
            var sum = 0

            suspend fun once(policy: Deadline) = channel.receive(policy) { readEach { sum += remaining } }.fold({ }, { error("$it") })
            val unbounded = leastBytes { once(Deadline.UntilClosed) }
            val least = leastBytes { once(bounded) }
            println("MEASURED a 4-piece message, each piece waited for: $unbounded B with no deadline, $least B with one")
            assertEquals(unbounded, least)
            assertTrue(
                least <= WAITED_FOR,
                "a message whose 4 pieces were waited for allocated $least B: more than the frames of its waits",
            )
        }

    @Test
    fun sendingAMessageAllocatesNothing() =
        runBlocking {
            val channel = channel(MessageLimit.Default)
            val payload = BufferFactory.Default.allocate(MESSAGE.bytes)
            repeat(MESSAGE) { payload.writeByte(2) }
            val least =
                leastBytes {
                    payload.position(0)
                    channel.send(Unit, payload).fold({ }, { error("$it") })
                }
            assertEquals(0L, least, "a send allocated $least B on the calling thread")
        }

    @Test
    fun readingAChannelAsAStreamAllocatesNothingPerPiece() =
        runBlocking {
            val stream = channel().asStream(Unit)
            var sum = 0
            val least =
                leastBytes {
                    stream
                        .read {
                            sum += remaining
                            skip()
                        }.fold({ }, { error("$it") })
                }
            assertEquals(0L, least, "a stream read over a message channel allocated $least B on the calling thread")
        }

    @Test
    fun writingToAChannelAsAStreamAllocatesNothingPerPiece() =
        runBlocking {
            val stream = channel(MessageLimit.Default).asStream(Unit)
            val payload = BufferFactory.Default.allocate(MESSAGE.bytes)
            repeat(MESSAGE) { payload.writeByte(3) }
            val least =
                leastBytes {
                    payload.position(0)
                    stream.write(payload).fold({ }, { error("$it") })
                }
            assertEquals(0L, least, "a stream write over a message channel allocated $least B on the calling thread")
        }

    /**
     * MEASURED, not gated: building a message from pieces allocates a piece writer and continuations per message. Reported so the number
     * is visible; it is the known cost of `sendPieces` and is left as it is for now.
     */
    @Test
    fun sendPiecesBytesPerMessageAreMeasuredAndReported() =
        runBlocking {
            val channel = channel(MessageLimit.Default)
            val payload = BufferFactory.Default.allocate(MESSAGE.bytes)
            repeat(MESSAGE) { payload.writeByte(4) }
            val least =
                leastBytes {
                    payload.position(0)
                    channel
                        .sendPieces(Unit) {
                            more(payload).fold({ }, { error("$it") })
                            payload.position(0)
                            end(payload).fold({ }, { error("$it") })
                        }.fold({ }, { error("$it") })
                }
            println("MEASURED sendPieces (2 pieces): $least B per message on the calling thread (not gated)")
        }

    private companion object {
        const val WARM_UP = 20_000
        const val ROUNDS = 200
        const val MESSAGE = 512

        /** The suspended frames of a begin and three more waits, one each, where nothing is scalar-replaced (C1); C2 leaves 80 B. */
        const val WAITED_FOR = 240
    }
}

/** A clock on which no time passes: nothing here waits. */
private object StillClock : Clock {
    override fun now(): Nanos = Nanos(1)

    override suspend fun sleepUntil(time: Nanos) = awaitCancellation()
}
