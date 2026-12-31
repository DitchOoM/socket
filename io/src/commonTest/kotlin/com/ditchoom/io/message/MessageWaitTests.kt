@file:OptIn(
    InternalIoApi::class,
    ExperimentalIoApi::class,
    ExperimentalSansIoApi::class,
    ExperimentalCoroutinesApi::class,
    com.ditchoom.buffer.InternalBufferApi::class,
)

package com.ditchoom.io.message

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.Unclaimed
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.testkit.wait.handClock
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.PartAlreadyRead
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * What a receive whose wait ended leaves behind: the message, whole, for the next one; its part in the channel's own memory, given back
 * once by whichever way the message ends. The scenarios every wait has are `MessageInWaitTests`.
 */
class MessageWaitTests {
    /** Counts its buffers that nobody gave back. */
    private class CountsOut : BufferFactory by BufferFactory.managed() {
        var taken = 0
        var bytesTaken = 0L
        var out = 0

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer {
            taken++
            bytesTaken += size.inWholeBytes
            out++
            return Held(BufferFactory.managed().allocate(size, byteOrder))
        }

        private inner class Held(
            private val inner: PlatformBuffer,
        ) : PlatformBuffer by inner,
            BufferWrapper {
            private var given = false

            override fun wrapped(): PlatformBuffer = inner

            override fun freeNativeMemory() {
                check(!given) { "given back twice" }
                given = true
                out--
                inner.freeNativeMemory()
            }
        }
    }

    private class Arrived(
        val text: String,
        val boundary: Boundary,
    )

    private class Channel(
        clock: Clock,
        limit: MessageLimit = MessageLimit.Default,
    ) : MessageIn<Unit> {
        val memory = CountsOut()
        val arrivals = Unclaimed<Any>()
        var stops = 0
        lateinit var reader: ChannelReader

        private val pieces =
            object : MessagePieces<Unit> {
                private val piece = MessagePiece(Unit)

                private fun answer(step: Any): Any = if (step is Arrived) piece.set(Unit, bufferOf(step.text), step.boundary) else step

                override fun now(): Any = arrivals.poll({ answer(it) }, { NotNow })

                override suspend fun next(deadline: Duration): Any {
                    withTimeoutOrNull(deadline) { arrivals.awaitReady() } ?: return DeadlinePassed(0)
                    return arrivals.poll({ answer(it) }, { DeadlinePassed(0) })
                }

                override fun stop(reason: End.Overrun) {
                    stops++
                }

                override fun readBy(reader: ChannelReader) {
                    this@Channel.reader = reader
                }
            }

        override val readPolicy: Deadline = Deadline.Within(10.seconds)
        override val maxMessage: MessageLimit = limit

        @InternalIoApi
        override val scopedMessages: ReceivedMessage<Unit> = ReceivedMessage(pieces, limit, memory, clock)

        fun more(text: String) = arrivals.offer(Arrived(text, Boundary.More)).let { }

        fun end(text: String) = arrivals.offer(Arrived(text, Boundary.End)).let { }

        fun ends(how: End) = arrivals.offer(how).let { }

        /** The next message read whole, or why not. */
        suspend fun whole(): String = receive { readAll() }.fold({ all -> all.fold({ it.readText(it.remaining()) }, { "$it" }) }, { "$it" })

        /** The pieces the next receive lends, and how the read of them ended. */
        suspend fun piecewise(): Pair<List<String>, MessageEnd> {
            val seen = ArrayList<String>()
            return receive { readEach { seen += readString() } }.fold({ seen to it }, { error("$it") })
        }
    }

    private fun TestScope.channel(limit: MessageLimit = MessageLimit.Default) = Channel(handClock(), limit)

    private val passed = DeadlinePassed(0).toString()

    @Test
    fun aMessageReadInPartIsAnsweredWholeByTheNextReadAndHeldInTheChannelsMemory() =
        runTest {
            val channel = channel()
            channel.more("one ")
            assertEquals(passed, channel.whole())
            assertEquals(1, channel.memory.out, "the part that came is held in the channel's memory")
            channel.more("two ")
            assertEquals(passed, channel.whole())
            channel.end("three")
            assertEquals("one two three", channel.whole())
            assertEquals(0, channel.memory.out)
        }

    @Test
    fun aCancelledReadLeavesTheMessageToTheNext() =
        runTest {
            val channel = channel()
            channel.more("one ")
            val reading = launch { channel.whole() }
            runCurrent()
            reading.cancelAndJoin()
            channel.end("two")
            assertEquals("one two", channel.whole())
            assertEquals(0, channel.memory.out)
        }

    @Test
    fun aReadPieceByPieceGoesOnAfterThePiecesItWasLent() =
        runTest {
            val channel = channel()
            channel.more("one")
            channel.more("two")
            val (first, stopped) = channel.piecewise()
            assertEquals(listOf("one", "two"), first)
            assertIs<DeadlinePassed>(assertIs<MessageEnd.NotYet>(stopped).why)
            channel.more("three")
            channel.end("four")
            channel.end("next")
            assertEquals(listOf("three", "four") to MessageEnd.Whole, channel.piecewise())
            assertEquals("next", channel.whole())
        }

    @Test
    fun aReadPieceByPieceIsLentWhatAWholeReadHeld() =
        runTest {
            val channel = channel()
            channel.more("one")
            channel.more("two")
            assertEquals(passed, channel.whole())
            channel.end("three")
            val (seen, end) = channel.piecewise()
            assertEquals("onetwothree", seen.joinToString(""))
            assertEquals(MessageEnd.Whole, end)
            assertEquals(0, channel.memory.out, "a piece lent again goes back to the memory it came from")
        }

    /** What is left of a message that a block was lent a piece of is not the message: a whole read says so, and takes nothing. */
    @Test
    fun aWholeReadAfterPiecesWereLentIsRefusedAndNotToldTheRest() =
        runTest {
            val channel = channel()
            channel.more("one")
            assertIs<MessageEnd.NotYet>(channel.piecewise().second)
            channel.more("two")
            channel.end("three")
            channel.end("next")
            val rest = ArrayList<String>()
            channel
                .receive {
                    assertSame(PartAlreadyRead, readAll().fold({ error("the rest was told as the whole") }, { it }))
                    readEach { rest += readString() }
                }.fold({ }, { error("$it") })
            assertEquals(listOf("two", "three"), rest, "the refusal took nothing: the pieces go on")
            assertEquals("next", channel.whole())
        }

    @Test
    fun aWholeReadInTheBlockThatWasLentAPieceIsRefused() =
        runTest {
            val channel = channel()
            channel.more("one")
            channel.end("two")
            channel.end("next")

            suspend fun ReceivedMessage<Unit>.first() {
                readEach { return }
            }
            val all =
                channel.receive {
                    first()
                    readAll()
                }
            assertSame(PartAlreadyRead, all.fold({ it.fold({ error("the rest was told as the whole") }, { why -> why }) }, { it }))
            assertEquals("next", channel.whole())
        }

    /** A piece with no bytes took nothing of the message: a block that was lent only that has still the whole to read. */
    @Test
    fun aPieceWithNoBytesLentIsNoPartOfTheMessage() =
        runTest {
            val channel = channel()
            channel.more("")
            assertIs<MessageEnd.NotYet>(channel.piecewise().second)
            channel.more("one")
            channel.end("two")
            assertEquals("onetwo", channel.whole())
        }

    /** A message that was read to its end is over: what the channel has next is another's, and no read of this one takes it. */
    @Test
    fun aMessageReadToItsEndHasNothingOfTheNext() =
        runTest {
            val channel = channel()
            channel.end("one")
            channel.end("two")
            channel.end("three")
            channel
                .receive {
                    assertEquals("one", readAll().fold({ it.readText(it.remaining()) }, { "$it" }))
                    assertSame(PartAlreadyRead, readAll().fold({ error("the next message was told as this one") }, { it }))
                    assertEquals(MessageEnd.Whole, readEach { error("a piece of the next message was lent as this one's") })
                }.fold({ }, { error("$it") })
            channel
                .receive {
                    assertEquals(MessageEnd.Whole, readEach { })
                    assertSame(PartAlreadyRead, readAll().fold({ error("the next message was told as this one") }, { it }))
                }.fold({ }, { error("$it") })
            assertEquals("three", channel.whole())
        }

    @Test
    fun aMessageTheChannelsEndCutSaysTheEndToEveryLaterRead() =
        runTest {
            val channel = channel()
            channel.more("one")
            channel.ends(End.PeerFinished)
            channel
                .receive {
                    assertIs<MessageEnd.Cut>(readEach { })
                    assertSame(End.PeerFinished, readAll().fold({ error("half a message") }, { it }))
                    assertSame(End.PeerFinished, assertIs<MessageEnd.Cut>(readEach { error("nothing is left") }).end)
                }.fold({ }, { error("$it") })
        }

    /** What is skipped of a message counts as what is read does: past the limit the channel is over, whatever the deadline. */
    @Test
    fun theSkippedRestOfAMessageCountsAgainstTheLimit() =
        runTest {
            val channel = channel((MessageLimit.of(100.bytes) as MessageLimit.Made.Limit).limit)
            channel.more("a")
            channel.receive(Deadline.UntilClosed) { }.fold({ }, { error("$it") })
            repeat(50) { channel.more("0123456789") }
            val over = assertIs<End.Overrun>(channel.receive(Deadline.UntilClosed) { readAll() }.fold({ error("lent") }, { it }))
            assertEquals(100, over.bound)
            assertEquals(1, channel.stops, "the engine is told once")
            assertTrue(channel.arrivals.isReady, "nothing is read past the limit")
            assertSame(over, channel.receive(Deadline.UntilClosed) { }.fold({ error("lent") }, { it }), "the channel is over for good")
        }

    /** An engine that always has a piece never suspends the read: one with no deadline still ends when its caller leaves. */
    @Test
    fun aCancelEndsAReadOfPiecesThatBringNothing() =
        runTest {
            for (skips in listOf(false, true)) {
                lateinit var reading: Job
                val asked =
                    object : MessagePieces<Unit> {
                        var count = 0
                        private val piece = MessagePiece(Unit)

                        override fun now(): Any {
                            if (++count == 1_000) reading.cancel()
                            check(count < 100_000) { "read on for ever" }
                            return piece.set(Unit, ReadBuffer.EMPTY_BUFFER, Boundary.More)
                        }

                        override suspend fun next(deadline: Duration): Any = now()

                        override fun stop(reason: End.Overrun) = Unit

                        override fun readBy(reader: ChannelReader) = Unit
                    }
                val message = ReceivedMessage(asked, MessageLimit.Default, BufferFactory.managed(), handClock())
                val channel =
                    object : MessageIn<Unit> {
                        override val readPolicy: Deadline = Deadline.UntilClosed
                        override val maxMessage: MessageLimit = MessageLimit.Default

                        @InternalIoApi
                        override val scopedMessages: ReceivedMessage<Unit> = message
                    }
                reading =
                    launch {
                        if (skips) channel.receive { }.fold({ }, { error("$it") })
                        channel.receive { readAll() }.fold({ }, { error("$it") })
                        error("a message was made of nothing")
                    }
                reading.join()
                assertTrue(reading.isCancelled)
            }
        }

    /** The caller that was lent the beginning is gone, and the rest must not look like a message. */
    @Test
    fun aCancelledReadPieceByPieceTakesItsMessageWithIt() =
        runTest {
            val channel = channel()
            channel.more("one")
            val reading = launch { channel.piecewise() }
            runCurrent()
            reading.cancelAndJoin()
            channel.end("two")
            channel.end("next")
            assertEquals("next", channel.whole())
        }

    @Test
    fun whatABlockLeavesUnreadIsStillSkippedAfterAReadOfItEnded() =
        runTest {
            val channel = channel()
            channel.more("one")
            assertEquals(passed, channel.whole())
            channel.more("two")
            channel.receive { }.fold({ }, { error("$it") })
            channel.end("three")
            channel.end("next")
            assertEquals("next", channel.whole())
            assertEquals(0, channel.memory.out)
        }

    @Test
    fun theChannelsEndCutsAMessageThatWaitedAndGivesItsPartBack() =
        runTest {
            val channel = channel()
            channel.more("one")
            assertEquals(passed, channel.whole())
            channel.ends(End.PeerFinished)
            assertEquals("${End.PeerFinished}", channel.whole())
            assertEquals(0, channel.memory.out)
        }

    @Test
    fun aChannelThatIsLeftGivesBackWhatItHeldAndTheRestIsNoMessage() =
        runTest {
            val channel = channel()
            channel.more("one")
            assertEquals(passed, channel.whole())
            channel.reader.leave()
            channel.reader.leave()
            assertEquals(0, channel.memory.out)
            channel.end("two")
            assertIs<End>(channel.receive { readAll() }.fold({ all -> all.fold({ error("half a message") }, { it }) }, { it }))
        }

    @Test
    fun aMessageOverTheLimitAcrossTwoReadsEndsTheChannelAndHoldsNothing() =
        runTest {
            val channel = channel((MessageLimit.of(5.bytes) as MessageLimit.Made.Limit).limit)
            channel.more("one")
            assertEquals(passed, channel.whole())
            channel.end("two")
            assertIs<End.Overrun>(channel.receive { readAll() }.fold({ all -> all.fold({ error("over the limit") }, { it }) }, { it }))
            assertEquals(0, channel.memory.out)
        }

    /** The time a block takes is not waited: what is left of the wait is there when it comes back for more. */
    @Test
    fun aBlockThatTakesLongerThanTheDeadlineDoesNotSpendIt() =
        runTest {
            val channel = channel()
            channel.more("one")
            launch {
                delay(35.seconds)
                channel.end("two")
            }
            val end = channel.receive { readEach { delay(30.seconds) } }.fold({ it }, { error("$it") })
            assertEquals(MessageEnd.Whole, end)
        }

    @Test
    fun aReceiveLoopEndsOnceNothingMoreOfTheMessageComes() =
        runTest {
            val channel = channel()
            channel.more("one")
            var blocks = 0
            val end =
                channel.receiveEach(Deadline.Within(10.seconds)) {
                    blocks++
                    readAll()
                }
            assertEquals(LossKind.IdleTimeout, assertIs<End.Lost>(end).why)
            assertEquals(1, blocks)
            assertEquals(20_000, currentTime, "the block's receive waited 10 s, and the one after it 10 s")
        }

    /** Empty pieces that are always there never make the call wait: the time they take is waited all the same. */
    @Test
    fun aRunOfPiecesThatBringNothingUsesUpTheWait() =
        runTest {
            val clock =
                object : Clock {
                    var reads = 0L

                    override fun now(): Nanos = Nanos(reads++ * 1_000_000_000L)

                    override suspend fun sleepUntil(time: Nanos) = error("no wait here")
                }
            val asked =
                object : MessagePieces<Unit> {
                    var count = 0
                    private val piece = MessagePiece(Unit)

                    override fun now(): Any {
                        check(++count < 100_000) { "read on for ever" }
                        return piece.set(Unit, ReadBuffer.EMPTY_BUFFER, Boundary.More)
                    }

                    override suspend fun next(deadline: Duration): Any = error("a piece is always there")

                    override fun stop(reason: End.Overrun) = Unit

                    override fun readBy(reader: ChannelReader) = Unit
                }
            val channel =
                object : MessageIn<Unit> {
                    override val readPolicy: Deadline = Deadline.Within(10.seconds)
                    override val maxMessage: MessageLimit = MessageLimit.Default

                    @InternalIoApi
                    override val scopedMessages: ReceivedMessage<Unit> =
                        ReceivedMessage(asked, MessageLimit.Default, BufferFactory.managed(), clock)
                }
            assertIs<DeadlinePassed>(channel.receive { readAll() }.fold({ all -> all.fold({ error("no message") }, { it }) }, { it }))
            // The message is skipped now, and that has the same end.
            channel.receive { }.fold({ }, { error("$it") })
            assertIs<DeadlinePassed>(channel.receive { readAll() }.fold({ error("no message") }, { it }))
        }

    /** The part of a message of one-byte pieces is held in little more than its size. */
    @Test
    fun smallPiecesAreJoinedAsTheyAreHeld() =
        runTest {
            val channel = channel()
            repeat(10_000) { channel.more("a") }
            assertEquals(passed, channel.whole())
            assertTrue(channel.memory.bytesTaken <= 30_000, "10,000 bytes were held in ${channel.memory.bytesTaken}")
            channel.end("b")
            assertEquals("a".repeat(10_000) + "b", channel.whole())
            assertEquals(0, channel.memory.out)
        }

    /** The same channel read as a stream: one wait for the next bytes, whatever empty pieces come. */
    @Test
    fun aReadOfTheChannelAsAStreamHasOneEndUnderEmptyPieces() =
        runTest {
            val channel = channel()
            launch {
                repeat(5) {
                    delay(9.seconds)
                    channel.more("")
                }
            }
            assertIs<DeadlinePassed>(channel.scopedMessages.nextStreamBytes(10.seconds))
            assertEquals(10_000, currentTime)
        }

    private companion object {
        fun bufferOf(text: String): ReadBuffer {
            val buffer = BufferFactory.managed().allocate(text.length.bytes)
            buffer.writeText(text)
            buffer.resetForRead()
            return buffer
        }
    }
}
