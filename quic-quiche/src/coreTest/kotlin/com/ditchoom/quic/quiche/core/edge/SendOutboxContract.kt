package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.UnsafeMemory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ChainedWriteBuffer
import com.ditchoom.buffer.writeBytes
import com.ditchoom.io.Deadline
import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.io.chunk.Staging
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.Gone
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.StreamRoom
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.stream.SendBook
import com.ditchoom.quic.quiche.core.stream.WriteEnd
import com.ditchoom.quic.quiche.core.testing.ByteSink
import com.ditchoom.quic.quiche.core.testing.HandClock
import com.ditchoom.sansio.testkit.conformance.HeldMemory
import com.ditchoom.sansio.testkit.conformance.assertBoundIsHeld
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** A connection as a send queue sees it, for tests: native pool memory, never ended, and a loop the test plays. */
internal class TestOutboxHost(
    override val bufferFactory: BufferFactory = leakedMemory(),
    override val firstCopyChunk: Int = OUTBOX_FIRST_COPY_CHUNK,
    private val built: Staging = Staging(bufferFactory),
) : OutboxHost {
    override val sentInline = InlineRun()

    override fun chain(): ChainedWriteBuffer = built.chain()

    override fun chainDone() = built.settled()

    val handed = ArrayList<ConnWork>()

    override val book = SendBook()

    override fun closePoint(): ClosePoint = ClosePoint.Before

    override fun end(): EdgeEnd = EdgeEnd.Open

    override fun handToLoop(work: ConnWork) {
        handed += work
    }
}

/**
 * What every [SendOutbox] does, as its users rely on it: the sender's bytes reach the loop in order and in place, room is
 * bounded and waited for through the [SenderGate], a value is placed whole or not at all, our FIN goes with the step that
 * ends where it was asked, and a reset or an end refuses every later send and answers the waiting sender. The test plays
 * the loop and quiche: it reads the head's memory by address and hands bytes as taken.
 */
abstract class SendOutboxContract {
    internal abstract fun make(
        host: OutboxHost,
        gate: SenderGate,
    ): SendOutbox

    private val host = TestOutboxHost()
    private val gate = SenderGate(HandClock().clocks())
    private val outbox by lazy { make(host, gate) }

    @AfterTest
    fun letGo() = outbox.letGo()

    @Test
    fun bytesReachTheLoopInOrderWhetherCopiedOrPlaced() {
        val first = bytes(0, 3_000)
        assertSame(Queued.All, outbox.queue(heap(first), 0, WriteEnd.More))
        assertSame(Queued.All, outbox.place(Unit, Counting(3_000, 5_000), WriteEnd.More))
        assertSame(Queued.All, outbox.queue(native(bytes(8_000, 100)), 0, WriteEnd.More))
        assertContentEquals(bytes(0, 8_100), drain())
        assertEquals(8_100L, outbox.headAt())
    }

    @Test
    fun aCopyReadsFromTheIndexGivenAndNeverMovesTheBuffer() {
        val source = heap(bytes(0, 100))
        source.position(10)
        assertSame(Queued.All, outbox.queue(source, source.position(), WriteEnd.More))
        assertEquals(10, source.position())
        assertEquals(100, source.limit())
        assertContentEquals(bytes(10, 90), drain())
    }

    @Test
    fun aFullQueueTakesPartAndTheLoopTakingBytesAnswersTheWaitingSender() =
        recordedBlocking {
            val offered = fill()
            assertEquals(OutboxReadiness.NotYet, outbox.ready(OutboxWants.Room))
            assertEquals(SenderClaim.Taken, gate.claim())
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { outbox.awaitRoom(Deadline.UntilClosed) }
            assertIs<OutboxSender.Waiting>(gate.now(), "the sender parks on the gate")
            assertEquals(offered, drain().size)
            assertSame<StreamRoom>(StreamRoom.Room, waiting.await())
            assertSame(OutboxSender.Sending, gate.now(), "the woken sender still holds the gate")
            gate.release()
        }

    @Test
    fun aWaitPastItsDeadlineAnswersSoAndLeavesTheGateHeld() =
        recordedBlocking {
            fill()
            assertEquals(SenderClaim.Taken, gate.claim())
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { outbox.awaitRoom(Deadline.Within(20.milliseconds)) }
            // The loop runs the feed: it arms the deadline of the wait that parked, which then passes.
            val feed = host.handed.filterIsInstance<OutboxFeed>().first()
            val armed = ArrayList<Duration>()
            feed.reconcile { bound -> Lease.None.also { armed += bound } }
            assertEquals(listOf(20.milliseconds), armed)
            feed.expired()
            assertSame<StreamRoom>(StreamRoom.DeadlinePassed, waiting.await())
            assertSame(OutboxSender.Sending, gate.now())
            gate.release()
        }

    @Test
    fun ourFinGoesWithTheStepThatEndsWhereItWasAsked() =
        recordedBlocking {
            assertSame(Queued.All, outbox.queue(heap(bytes(0, 10)), 0, WriteEnd.More))
            assertSame(Queued.All, outbox.queue(heap(bytes(10, 20)), 0, WriteEnd.Finish))
            assertFalse(outbox.isOpen())
            assertEquals(WriteEnd.Finish, stepEnd(outbox.stateNow(), 0, 30))
            assertEquals(WriteEnd.More, stepEnd(outbox.stateNow(), 0, 10))
            assertEquals(SenderClaim.Taken, gate.claim())
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { outbox.awaitFinTaken(Deadline.UntilClosed) }
            assertEquals(30, drain().size)
            assertFalse(waiting.isCompleted, "bytes taken are not our FIN taken")
            assertEquals(GateEntry.In, outbox.loopEnters())
            outbox.finTaken()
            outbox.loopLeaves()
            assertSame<StreamRoom>(StreamRoom.Room, waiting.await())
            gate.release()
        }

    @Test
    fun aFinishedDirectionRefusesEveryLaterSend() {
        assertSame(Queued.All, outbox.finishAsked())
        assertEquals(0L, (outbox.stateNow() as OutboxState.FinishAsked).at)
        assertSame(Queued.FinishedHere, outbox.finishAsked())
        assertSame(Queued.FinishedHere, outbox.queue(heap(bytes(0, 1)), 0, WriteEnd.More))
        assertSame(Queued.FinishedHere, outbox.place(Unit, Counting(0, 1), WriteEnd.More))
    }

    @Test
    fun anEmptyValueWithFinishAsksForOurFin() {
        assertSame(Queued.All, outbox.place(Unit, Counting(0, 0), WriteEnd.Finish))
        assertIs<OutboxState.FinishAsked>(outbox.stateNow())
    }

    @Test
    fun aResetAnswersTheWaitingSenderAndShutsTheLoopOut() =
        recordedBlocking {
            fill()
            assertEquals(SenderClaim.Taken, gate.claim())
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { outbox.awaitRoom(Deadline.UntilClosed) }
            outbox.resetHere()
            assertEquals(Gone.Finished, waiting.await())
            gate.release()
            assertSame(Queued.FinishedHere, outbox.queue(heap(bytes(0, 1)), 0, WriteEnd.More))
            assertEquals(GateEntry.Closed, outbox.loopEnters())
        }

    /** The caller's reset and the loop's word of it both come while the sender is inside: the sender's leave gives each chunk back, once. */
    @Test
    fun aResetToldTwiceWhileASenderWritesGivesEachChunkBackOnce() {
        val memory = EachOnce()
        val held = make(TestOutboxHost(memory), SenderGate(HandClock().clocks()))
        assertSame(Queued.All, held.queue(native(bytes(0, 100)), 0, WriteEnd.More))
        var whileInside = 0
        held.place(
            Unit,
            Meanwhile(3_000) {
                held.resetHere()
                held.resetHere()
                whileInside = memory.out()
            },
            WriteEnd.More,
        )
        assertTrue(whileInside > 0, "a chunk went back under the sender that writes into it")
        held.resetHere()
        held.letGo()
        assertEquals(0, memory.out())
        assertEquals(0, memory.givenTwice())
    }

    @Test
    fun anEndAnswersTheWaitingSenderWithItsWhyAndEverySendAfter() =
        recordedBlocking {
            fill()
            val why = Gone.PeerStopped(QuicAppErrorCode(7))
            assertEquals(SenderClaim.Taken, gate.claim())
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { outbox.awaitRoom(Deadline.UntilClosed) }
            outbox.over(why)
            assertEquals(why, waiting.await())
            gate.release()
            assertEquals(why, (outbox.queue(heap(bytes(0, 1)), 0, WriteEnd.More) as OutboxState.Over).why)
        }

    @Test
    fun aSendHandsTheFeedToTheLoopOnceUntilTheLoopPicksItUp() {
        outbox.queue(heap(bytes(0, 1)), 0, WriteEnd.More)
        outbox.queue(heap(bytes(1, 1)), 0, WriteEnd.More)
        assertEquals(1, host.handed.size)
        outbox.fed()
        outbox.queue(heap(bytes(2, 1)), 0, WriteEnd.More)
        assertEquals(2, host.handed.size)
        assertTrue(host.handed.all { it is OutboxFeed })
    }

    @Test
    fun aValueThatFitsIsPlacedWholeAndReachesTheLoop() {
        assertSame(Queued.All, outbox.place(Unit, Filler(1_000), WriteEnd.Finish))
        assertIs<OutboxState.FinishAsked>(outbox.stateNow())
        assertContentEquals(bytes(0, 1_000), drain())
    }

    @Test
    fun aValuePastTheBoundIsTooLargeWithTheBytesItNeedsAndNothingQueued() {
        val needed = VALUE_MAX_BYTES + 1
        assertEquals(needed, assertIs<Placed.TooLarge>(outbox.place(Unit, Filler(needed), WriteEnd.More)).needed)
        val measured = outbox.place(Unit, Filler(needed, WireSize.atLeast(ByteCount.ZERO)), WriteEnd.More)
        assertEquals(needed, assertIs<Placed.TooLarge>(measured).needed, "a size found by encoding is the size needed")
        assertTrue(host.handed.isEmpty())
        assertEquals(0, drain().size)
        assertTrue(outbox.isOpen())
    }

    @Test
    fun whatAnEncoderThrowsIsRethrownUnchangedWithNothingPublished() {
        val failure = IllegalStateException("the encoder's own")
        assertSame(failure, assertFailsWith<IllegalStateException> { outbox.place(Unit, Refusing(failure), WriteEnd.Finish) })
        assertTrue(host.handed.isEmpty())
        assertEquals(0, drain().size)
        assertSame(OutboxState.Open, outbox.stateNow())
    }

    /** Queues until the queue takes only part; answers the bytes it took. */
    private fun fill(): Int {
        var taken = 0
        while (true) {
            val chunk = heap(bytes(taken, FILL))
            val before = outbox.queuedEver()
            val sent = outbox.queue(chunk, 0, WriteEnd.More)
            taken += (outbox.queuedEver() - before).toInt()
            if (sent === Queued.Part) return taken
        }
    }

    /** The loop and quiche: takes every byte that waits, in order, by address. */
    private fun drain(): ByteArray {
        val out = ByteSink()
        assertEquals(GateEntry.In, outbox.loopEnters())
        try {
            while (true) {
                val piece = outbox.headPiece()
                if (piece == 0) break
                val at = outbox.headAddress()
                repeat(piece) { out.write(UnsafeMemory.getByte(at + it).toInt()) }
                outbox.handed(piece)
            }
        } finally {
            outbox.loopLeaves()
        }
        return out.toByteArray()
    }

    private fun bytes(
        from: Int,
        count: Int,
    ): ByteArray = ByteArray(count) { (from + it).toByte() }

    private fun heap(of: ByteArray): PlatformBuffer = BufferFactory.managed().wrap(of)

    private fun native(of: ByteArray): PlatformBuffer =
        BufferFactory.Default.allocate(of.size.bytes).apply {
            writeBytes(of)
            resetForRead()
        }

    private companion object {
        const val FILL = 4_096
    }
}

class StreamOutboxContractTests : SendOutboxContract() {
    override fun make(
        host: OutboxHost,
        gate: SenderGate,
    ): SendOutbox = StreamOutbox(host, QuicStreamId(0), gate)

    /** Values of 5,500 bytes, which no chunk holds whole numbers of, until the queue takes no more: a value goes on in the next chunk. */
    @Test
    fun itsBoundCountsTheMemoryItsValuesHold() {
        val held = HeldMemory(BufferPool.io)
        val outbox = StreamOutbox(TestOutboxHost(held), QuicStreamId(0), SenderGate(HandClock().clocks()))
        // The value that passes the bound, and the rest of the chunk it ends in.
        assertBoundIsHeld("a stream's unsent values", held, bound = OUTBOX_CAPACITY.bytes, beside = (2 * OUTBOX_COPY_CHUNK).bytes) {
            repeat(1_000) { outbox.place(Unit, Counting(0, 5_500), WriteEnd.More) }
        }
        outbox.letGo()
        assertEquals(0.bytes, held.now)
    }
}

class OneBufferOutboxContractTests : SendOutboxContract() {
    override fun make(
        host: OutboxHost,
        gate: SenderGate,
    ): SendOutbox = OneBufferOutbox(host, QuicStreamId(0), gate)
}

/** Writes [count] bytes, and does [meanwhile] in the middle of it. */
private class Meanwhile(
    private val count: Int,
    private val meanwhile: () -> Unit,
) : com.ditchoom.buffer.codec.Encoder<Unit> {
    override fun encode(
        buffer: com.ditchoom.buffer.WriteBuffer,
        value: Unit,
        context: com.ditchoom.buffer.codec.EncodeContext,
    ) {
        repeat(count / 2) { buffer.writeByte(1) }
        meanwhile()
        repeat(count - count / 2) { buffer.writeByte(2) }
    }

    override fun wireSize(
        value: Unit,
        context: com.ditchoom.buffer.codec.EncodeContext,
    ): com.ditchoom.buffer.codec.WireSize =
        com.ditchoom.buffer.codec.WireSize
            .exact(count.bytes)
}

/** [count] bytes, the low bytes of [from] counting up, its size stated. */
private class Counting(
    private val from: Int,
    private val count: Int,
) : com.ditchoom.buffer.codec.Encoder<Unit> {
    override fun encode(
        buffer: com.ditchoom.buffer.WriteBuffer,
        value: Unit,
        context: com.ditchoom.buffer.codec.EncodeContext,
    ) {
        for (i in from until from + count) buffer.writeByte(i.toByte())
    }

    override fun wireSize(
        value: Unit,
        context: com.ditchoom.buffer.codec.EncodeContext,
    ): com.ditchoom.buffer.codec.WireSize =
        com.ditchoom.buffer.codec.WireSize
            .exact(count.bytes)
}
