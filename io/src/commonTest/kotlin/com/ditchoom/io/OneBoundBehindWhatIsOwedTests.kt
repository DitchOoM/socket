@file:OptIn(ExperimentalSansIoApi::class, ExperimentalCoroutinesApi::class, InternalIoApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.managed
import com.ditchoom.io.chunk.SendBudget
import com.ditchoom.io.chunk.WriteRoute
import com.ditchoom.io.message.Boundary
import com.ditchoom.io.message.MessageChannel
import com.ditchoom.io.message.MessageLimit
import com.ditchoom.io.message.MessageSends
import com.ditchoom.io.message.SendsOver
import com.ditchoom.io.message.asStream
import com.ditchoom.io.testkit.MemoryStreamCode
import com.ditchoom.io.testkit.message.MemoryKind
import com.ditchoom.io.testkit.message.memoryMessagePair
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TransferFailed
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.OneShot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A bounded write that waits for what is queued has one bound, counted on the link's clock from the call on: for the room, for the drain
 * and for its own bytes. The clock here moves by hand and is not the time of the coroutines, so a wait on another clock never ends.
 */
class OneBoundBehindWhatIsOwedTests {
    /** A clock that moves only when told; a wake is made in the call that brings its time. */
    private class ByHand : Clock {
        private class Wake(
            val at: Nanos,
            val wake: LaneWake,
        )

        private var time = 0L
        private val set = ArrayList<Wake>()

        override fun now(): Nanos = Nanos(time)

        override suspend fun sleepUntil(time: Nanos): Unit = awaitCancellation()

        override fun wakeAt(
            time: Nanos,
            on: CoroutineContext,
            wake: LaneWake,
        ): OneShot {
            val one = Wake(time, wake).also { set += it }
            return OneShot { set -= one }
        }

        fun advance(by: Duration) {
            time += by.inWholeNanoseconds
            for (due in set.filter { it.at.raw <= time }) {
                set -= due
                due.wake.wake()
            }
        }
    }

    /** A link that takes each write when the test says so, and says the bound it was given. */
    private class Link(
        override val clock: Clock,
    ) : WriteRoute,
        ThrownFailures {
        class Asked(
            val bytes: Int,
            val bound: Duration,
        ) {
            val taken = CompletableDeferred<Unit>()
        }

        val asked = ArrayList<Asked>()

        override suspend fun write(
            bytes: ReadBuffer,
            deadline: Duration,
        ) = take(bytes.remaining(), deadline)

        override suspend fun writeGroup(
            buffers: List<ReadBuffer>,
            deadline: Duration,
        ) = take(buffers.sumOf { it.remaining() }, deadline)

        private suspend fun take(
            bytes: Int,
            deadline: Duration,
        ) {
            val one = Asked(bytes, deadline).also { asked += it }
            clock.within(deadline, { throw Late() }) { one.taken.await() }
        }

        override fun failure(thrown: Throwable): TransferFailed = if (thrown is Late) DeadlinePassed(0) else throw thrown

        private class Late : Exception()
    }

    private class Filled(
        private val size: Int,
    ) : Codec<Byte> {
        override val wireSize: WireSize = WireSize.exact(size.bytes)

        override fun encode(
            buffer: WriteBuffer,
            value: Byte,
            context: EncodeContext,
        ) = repeat(size) { buffer.writeByte(value) }

        override fun decode(
            buffer: ReadBuffer,
            context: DecodeContext,
        ): Byte = error("only written")
    }

    private class Rig(
        test: TestScope,
    ) : ByteOut {
        val clock = ByHand()
        val link = Link(clock)
        val sends =
            ChunkedSends(
                link,
                link,
                { BufferFactory.managed() },
                { SendBudget(highBytes = 2 * RUN, lowBytes = RUN, runBytes = RUN) },
                StandardTestDispatcher(test.testScheduler),
            )
        override val writePolicy: Deadline get() = Deadline.UntilClosed
        override val scopedSends: ScopedSends get() = sends
    }

    /** What the link has queued when the bounded write comes: one run, under way. */
    private suspend fun TestScope.owing(): Rig {
        val rig = Rig(this)
        rig.queue(1, Filled(RUN)).ok()
        runCurrent()
        assertEquals(1, rig.link.asked.size, "the owed run is under way")
        return rig
    }

    private fun Outcome<Unit, Failure>.ok() = fold({ }, { error("$it") })

    private fun Outcome<Unit, Failure>.passed(): DeadlinePassed = assertIs<DeadlinePassed>(fold({ error("it went") }, { it }))

    private fun buffer(): PlatformBuffer =
        BufferFactory.managed().allocate(4.bytes).also {
            it.writeInt(7)
            it.resetForRead()
        }

    @Test
    fun theWaitForWhatIsOwedAndTheWriteShareOneBound() =
        runTest {
            val rig = owing()
            val writing = async(start = CoroutineStart.UNDISPATCHED) { rig.write(buffer(), Deadline.Within(1.seconds)) }
            rig.clock.advance(700.milliseconds)
            rig.link.asked[0]
                .taken
                .complete(Unit)
            runCurrent()
            assertEquals(300.milliseconds, rig.link.asked[1].bound, "what is left of the one second")
            rig.clock.advance(300.milliseconds)
            runCurrent()
            assertTrue(writing.isCompleted, "one second after the call")
            assertEquals(0L, writing.await().passed().bytesTaken)
        }

    @Test
    fun theWaitForWhatIsOwedIsCountedOnTheLinksClock() =
        runTest {
            val rig = owing()
            val writing = async(start = CoroutineStart.UNDISPATCHED) { rig.write(buffer(), Deadline.Within(1.seconds)) }
            testScheduler.advanceTimeBy(1.seconds * 100)
            runCurrent()
            assertFalse(writing.isCompleted, "no time passed on the link's clock")
            rig.clock.advance(1.seconds)
            runCurrent()
            assertTrue(writing.isCompleted, "its bound passed")
            assertEquals(0L, writing.await().passed().bytesTaken)
            assertEquals(1, rig.link.asked.size, "nothing of it was begun")
        }

    /** The last owed byte leaves in the moment the bound passes, and the bound is heard first. */
    @Test
    fun whatIsOwedLeavingAsTheBoundPassesIsNoFailureOfTheFlush() =
        runTest {
            val rig = owing()
            val flushing = async(start = CoroutineStart.UNDISPATCHED) { rig.sends.flushed(Deadline.Within(1.seconds)) }
            rig.link.asked[0]
                .taken
                .complete(Unit)
            rig.clock.advance(1.seconds)
            runCurrent()
            assertEquals<Any>(Unit, flushing.await(), "all of it went")
        }

    @Test
    fun aLargeValueHasOneBoundForTheRoomTheDrainAndItself() =
        runTest {
            val rig = Rig(this)
            repeat(3) { rig.queue(1, Filled(RUN * 2 / 3)).ok() }
            runCurrent()
            val large = Filled(3 * RUN)
            val writing = async(start = CoroutineStart.UNDISPATCHED) { rig.queue(2, large, Deadline.Within(1.seconds)) }
            repeat(4) {
                if (rig.link.asked
                        .last()
                        .bytes == 3 * RUN
                ) {
                    return@repeat
                }
                rig.clock.advance(200.milliseconds)
                rig.link.asked
                    .last()
                    .taken
                    .complete(Unit)
                runCurrent()
            }
            assertEquals(
                3 * RUN,
                rig.link.asked
                    .last()
                    .bytes,
                "it came to the large value",
            )
            val before = (rig.link.asked.size - 1) * 200
            assertEquals(
                1.seconds - before.milliseconds,
                rig.link.asked
                    .last()
                    .bound,
            )
            writing.cancel()
        }

    /** None of it left, so the link goes on, as after a plain write that was late. */
    @Test
    fun aLargeValueThatWasLateWithNoneOfItOutEndsNothing() =
        runTest {
            val rig = Rig(this)
            val large = Filled(3 * RUN)
            val writing = async(start = CoroutineStart.UNDISPATCHED) { rig.queue(2, large, Deadline.Within(1.seconds)) }
            runCurrent()
            rig.clock.advance(1.seconds)
            runCurrent()
            assertEquals(0L, writing.await().passed().bytesTaken)
            val next = async(start = CoroutineStart.UNDISPATCHED) { rig.queue(3, large, Deadline.Within(1.seconds)) }
            runCurrent()
            rig.link.asked
                .last()
                .taken
                .complete(Unit)
            runCurrent()
            next.await().ok()
        }

    /** A channel seen as bytes cuts a write into messages; they are one write, with one bound, and it says what went of all of them. */
    @Test
    fun theMessagesOfOneWriteOfAStreamViewShareItsBound() =
        runTest {
            val clock = ByHand()
            val sends = PieceByPiece(clock)
            val (left, _) = memoryMessagePair(rightReceives = (MessageLimit.of(3.bytes) as MessageLimit.Made.Limit).limit, clock = clock)
            val channel =
                object : MessageChannel<MemoryKind, MemoryStreamCode> by left {
                    override val scopedMessageSends: MessageSends<MemoryKind> = sends
                }
            val stream = channel.asStream(MemoryKind.Binary)
            val bytes = BufferFactory.managed().allocate(8.bytes)
            repeat(8) { bytes.writeByte(1) }
            bytes.resetForRead()
            val writing = async(start = CoroutineStart.UNDISPATCHED) { stream.write(bytes, Deadline.Within(1.seconds)) }
            clock.advance(400.milliseconds)
            sends.asked[0].taken.complete(Unit)
            runCurrent()
            clock.advance(400.milliseconds)
            sends.asked[1].taken.complete(Unit)
            runCurrent()
            assertEquals(listOf(1_000, 600, 200), sends.asked.map { it.bound.inWholeMilliseconds.toInt() })
            clock.advance(200.milliseconds)
            runCurrent()
            assertEquals(6L, writing.await().passed().bytesTaken, "two messages of three bytes went")
        }

    /** Takes each piece when the test says so. */
    private class PieceByPiece(
        override val clock: Clock,
    ) : MessageSends<MemoryKind> {
        val asked = ArrayList<Link.Asked>()
        override val memory: BufferFactory = BufferFactory.managed()
        override val over: SendsOver = SendsOver()

        override suspend fun pieceWaiting(
            kind: MemoryKind,
            bytes: ReadBuffer,
            boundary: Boundary,
            deadline: Duration,
        ): Any {
            val one = Link.Asked(bytes.remaining(), deadline).also { asked += it }
            return clock.within<Any>(deadline, { DeadlinePassed(0) }) {
                one.taken.await()
                bytes.position(bytes.limit())
            }
        }

        override fun abandon() = Unit
    }

    private companion object {
        const val RUN = 1_024
    }
}
