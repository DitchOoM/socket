package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.UnsafeMemory
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.Span
import com.ditchoom.quic.Bytes
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.observe.ConnCounts
import com.ditchoom.quic.quiche.core.testing.VirtualClock
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.yield
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * A connection's datagram send queue and the sender that feeds quiche from its head, on a stub quiche that takes as
 * many datagrams as the test lets it and holds them until the test has it write: refusal and eviction at the high-water
 * mark of the whole send path, the outgoing maximum age, the door, and callers waiting for room, woken in order at the
 * low-water mark.
 */
class DatagramSendQueueTests {
    /** A quiche whose datagram queue takes [room] more datagrams and [holds] them until written; records the first byte of each. */
    private class DatagramQuiche(
        private val inner: StubQuicheApi = StubQuicheApi(),
    ) : QuicheApi by inner {
        var room = Int.MAX_VALUE
        var refusal = 0
        var holds = 0
        val taken = ArrayList<List<Int>>()

        override fun connDgramSendQueueLen(conn: QuicheConn): Int = holds

        override fun connDgramPurgeOutgoing(conn: QuicheConn): Int = holds.also { holds = 0 }

        init {
            inner.dgramMaxWritableBytes = MAX
        }

        override fun connDgramSend(
            conn: QuicheConn,
            buf: Long,
            bufLen: Int,
        ): Int {
            if (refusal != 0) return refusal
            if (room == 0) return DONE
            room--
            holds++
            taken += List(bufLen) { UnsafeMemory.getByte(buf + it).toInt() and 0xFF }
            return bufLen
        }
    }

    private val quiche = DatagramQuiche()
    private val counts = ConnCounts()
    private val clock = VirtualClock()

    /** Every sender a test made: the queue's slots are I/O pool runs, given back when the connection ends. */
    private val made = ArrayList<DatagramSender>()

    @AfterTest
    fun endTheConnections() = made.forEach { it.close(ConnEnd.Released) }

    /** The sender a connection builds for a send queue of [depth]. */
    private fun sender(
        depth: Int,
        overflow: Overflow = Overflow.RefuseNew,
        outgoing: AgeBound = AgeBound.Unbounded,
    ): DatagramSender =
        DatagramRule
            .On(1, AgeBound.Unbounded, depth, overflow, outgoing)
            .sender(QuicheConnRef(quiche, QuicheConn(1L)), BufferPool.io, clock, counts)
            .also {
                made += it
                it.readRoom()
            }

    /** quiche writes [count] of the datagrams its queue holds into packets, and the connection is told it wrote. */
    private fun DatagramSender.written(count: Int = quiche.holds) {
        quiche.holds -= count
        quicheWrote()
    }

    /** Offers a datagram of [bytes], one byte each. */
    private fun DatagramSender.offer(vararg bytes: Int): Offered {
        val buffer = bufferOf(*bytes)
        return queue.offer(buffer, bytes.size).also { buffer.freeIfNeeded() }
    }

    private fun firstBytes(): List<Int> = quiche.taken.map { it.first() }

    @Test
    fun aQueueAtItsHighWaterMarkRefusesTheNewDatagramAndKeepsTheQueuedOnes() {
        val sender = sender(depth = 4)
        repeat(4) { assertEquals(Offered.Queued, sender.offer(it)) }
        assertEquals(Offered.Full, sender.offer(9), "the fifth is refused")
        assertEquals(4, sender.queue.size())
        sender.feed(clock.now())
        assertEquals(listOf(0, 1, 2, 3), firstBytes(), "the queued ones go, oldest first")
        assertEquals(Offered.Full, sender.offer(9), "in quiche's queue they still hold their places")
        sender.written()
        sender.feed(clock.now())
        assertEquals(Offered.Queued, sender.offer(4), "once quiche wrote them, the queue takes more")
    }

    @Test
    fun aPlaceIsFreeAsQuicheWritesItsDatagramNotAtTheNextFeed() {
        val sender = sender(depth = 4)
        repeat(4) { assertEquals(Offered.Queued, sender.offer(it)) }
        sender.feed(clock.now())
        assertEquals(Offered.Full, sender.offer(9), "all four hold their places in quiche's queue")
        sender.written(1)
        // The packet goes out of the host after this write: a peer that receives its datagram finds the place free.
        assertEquals(Offered.Queued, sender.offer(4), "the written datagram's place is free before the connection feeds again")
        assertEquals(Offered.Full, sender.offer(5), "and only that one")
    }

    @Test
    fun aBurstBeforeTheConnectionFeedsIsTakenUpToTheWholeDepth() {
        val sender = sender(depth = 8)
        repeat(8) { assertEquals(Offered.Queued, sender.offer(it), "nothing is in quiche's queue or at the door: datagram $it has room") }
        assertEquals(Offered.Full, sender.offer(9), "the ninth is past the depth")
        assertEquals(8, sender.queue.size())
    }

    @Test
    fun datagramsInQuichesQueueHoldTheirPlacesUntilItWritesThem() {
        val sender = sender(depth = 8)
        repeat(8) { sender.offer(it) }
        quiche.room = 4
        sender.feed(clock.now())
        assertEquals(8, sender.queue.size(), "four in quiche's queue, one at the door, three queued")
        assertEquals(Offered.Full, sender.offer(9), "the send path holds the depth")
        sender.written(2)
        quiche.room = 2
        sender.feed(clock.now())
        assertEquals(6, sender.queue.size(), "two written left; the door's and the next went to quiche, the one after waits at the door")
        assertEquals(Offered.Queued, sender.offer(10))
        assertEquals(Offered.Queued, sender.offer(11))
        assertEquals(Offered.Full, sender.offer(12), "the depth again")
    }

    @Test
    fun evictingTheOldestKeepsTheFreshestDatagramsAndCountsEachEviction() {
        val sender = sender(depth = 4, overflow = Overflow.EvictOldest)
        repeat(10) { assertEquals(Offered.Queued, sender.offer(it), "an evicting queue takes every send") }
        assertEquals(6L, counts.datagramsEvicted)
        sender.feed(clock.now())
        assertEquals(listOf(6, 7, 8, 9), firstBytes(), "the four freshest are kept, in order")
    }

    @Test
    fun aDatagramPastItsOutgoingAgeIsDroppedWhenItReachesTheHeadAndCounted() {
        val sender = sender(depth = 8, outgoing = AgeBound.Within(Span(AGE)))
        sender.offer(1)
        clock.at = Nanos(AGE - 2)
        sender.offer(2)
        clock.at = Nanos(AGE + 1)
        sender.feed(clock.now())
        assertEquals(listOf(2), firstBytes(), "the older one expired at the head; the younger went")
        assertEquals(1L, counts.datagramsExpiredOutgoing)
    }

    @Test
    fun theDatagramQuicheRefusedForAFullQueueGoesFirstOnceItHasRoom() {
        val sender = sender(depth = 8)
        repeat(5) { sender.offer(it) }
        quiche.room = 2
        assertEquals(Refill.Moved, sender.feed(clock.now()))
        assertEquals(listOf(0, 1), firstBytes())
        assertEquals(5, sender.queue.size(), "two in quiche's queue, the third at the door, two queued: each holds its place")
        assertEquals(Refill.Nothing, sender.feed(clock.now()), "quiche is still full")
        quiche.room = Int.MAX_VALUE
        sender.written()
        sender.feed(clock.now())
        assertEquals(listOf(0, 1, 2, 3, 4), firstBytes(), "the door's datagram goes before the rest, in order")
        assertEquals(5L, sender.output)
    }

    @Test
    fun aRefusalThatEndsTheConnectionCountsTheDatagramAsUnsendable() {
        val sender = sender(depth = 4)
        repeat(3) { sender.offer(it) }
        quiche.refusal = TLS_FAIL
        assertEquals(TLS_FAIL, assertIs<Refill.Refused>(sender.feed(clock.now())).code)
        assertEquals(1L, counts.datagramsDroppedUnsendable, "the refused datagram is counted, not lost")
        assertEquals(2, sender.queue.size(), "the rest wait for the close point, which drops and counts them")
        sender.close(ConnEnd.Released)
        assertEquals(2L, counts.datagramsDroppedAtClose)
    }

    @Test
    fun aValueIsEncodedStraightIntoItsSlotAndAHeapPayloadIsLeftUnmoved() {
        val sender = sender(depth = 2)
        val payload = heapBufferOf(7, 8, 9)
        assertEquals(Offered.Queued, sender.queue.offer(payload, Prefixed(0x40), MAX))
        assertEquals(0, payload.position(), "the payload is the caller's again, unmoved")
        sender.feed(clock.now())
        assertEquals(listOf(listOf(0x40, 7, 8, 9)), quiche.taken)
    }

    @Test
    fun aValuePastTheRoomIsTooLargeAfterItsEncodeAndEvictsNothing() {
        val sender = sender(depth = 2, overflow = Overflow.EvictOldest)
        repeat(2) { sender.offer(it) }
        val payload = heapBufferOf(*IntArray(MAX))
        val refused = assertIs<Offered.TooLarge>(sender.queue.offer(payload, Prefixed(0x40), MAX))
        assertEquals(MAX + 1, refused.needed, "the count the encode reached past the room")
        assertEquals(0L, counts.datagramsEvicted, "nothing is evicted for a datagram that is not queued")
        assertEquals(2, sender.queue.size())
        sender.feed(clock.now())
        assertEquals(listOf(0, 1), firstBytes())
    }

    @Test
    fun anEncodersFailureIsRethrownWithItsSlotBackAndNothingQueued() {
        val sender = sender(depth = 1)
        val failure = IllegalStateException("the encoder fails")
        val thrown = assertFailsWith<IllegalStateException> { sender.queue.offer(Unit, Throwing(failure), MAX) }
        assertSame(failure, thrown, "rethrown unchanged")
        assertEquals(0, sender.queue.size())
        assertEquals(Offered.Queued, sender.offer(5), "the queue's one place is free")
        sender.feed(clock.now())
        assertEquals(listOf(5), firstBytes())
    }

    /** [prefix], then a payload's remaining bytes, with neither size stated. */
    private class Prefixed(
        private val prefix: Int,
    ) : Encoder<ReadBuffer> {
        override fun encode(
            buffer: WriteBuffer,
            value: ReadBuffer,
            context: EncodeContext,
        ) {
            buffer.writeByte(prefix.toByte())
            Bytes.encode(buffer, value, context)
        }

        override fun wireSize(
            value: ReadBuffer,
            context: EncodeContext,
        ): WireSize = WireSize.atLeast(ByteCount.ZERO)
    }

    /** Writes a byte, then throws [failure]. */
    private class Throwing(
        private val failure: Exception,
    ) : Encoder<Unit> {
        override fun encode(
            buffer: WriteBuffer,
            value: Unit,
            context: EncodeContext,
        ) {
            buffer.writeByte(1)
            throw failure
        }
    }

    @Test
    fun waitersAreWokenInArrivalOrderAtTheLowWaterMarkNotForOneFreeSlot() =
        recordedBlocking {
            val sender = sender(depth = 8)
            repeat(8) { sender.offer(it) }
            val woken = ArrayList<Int>()
            val waiters = List(3) { n -> wait(sender) { woken += n } }
            quiche.room = 1
            sender.feed(clock.now())
            yield()
            assertEquals(8, sender.queue.size(), "one in quiche's queue, the next at the door")
            assertEquals(emptyList(), woken, "a datagram handed to quiche is not room: the send path is full")
            quiche.room = 3
            sender.written()
            sender.feed(clock.now())
            yield()
            assertEquals(7, sender.queue.size(), "one written; the door's and two more in quiche's queue; the next at the door")
            assertEquals(emptyList(), woken, "above the low-water mark")
            sender.written()
            sender.feed(clock.now())
            yield()
            assertEquals(4, sender.queue.size(), "three more written")
            assertEquals(listOf(0, 1, 2), woken, "at the low-water mark every waiter goes, in the order it began to wait")
            waiters.forEach { it.join() }
        }

    @Test
    fun aCancelledWaiterTakesNoWakeFromTheOthers() =
        recordedBlocking {
            val sender = sender(depth = 4)
            repeat(4) { sender.offer(it) }
            val woken = ArrayList<Int>()
            val waiters = List(3) { n -> wait(sender) { woken += n } }
            waiters[0].cancel()
            yield()
            sender.feed(clock.now())
            sender.written()
            sender.feed(clock.now())
            yield()
            assertEquals(listOf(1, 2), woken, "the cancelled first waiter is passed over and the others still go")
            waiters.forEach { it.join() }
        }

    @Test
    fun aWithdrawnWaiterIsNotAnsweredAndTheOthersAre() =
        recordedBlocking {
            val sender = sender(depth = 4)
            repeat(4) { sender.offer(it) }
            val woken = ArrayList<Int>()
            val waits = ArrayList<RoomWait>()
            val waiters = List(3) { n -> wait(sender, waits) { woken += n } }
            waiters[1].cancel()
            sender.withdraw(waits[1])
            sender.feed(clock.now())
            sender.written()
            sender.feed(clock.now())
            yield()
            assertEquals(listOf(0, 2), woken)
            waiters.forEach { it.join() }
        }

    @Test
    fun afterTheEndTheQueueTakesNothingAndEveryWaiterGoesOn() =
        recordedBlocking {
            val sender = sender(depth = 2)
            repeat(2) { sender.offer(it) }
            val woken = ArrayList<Int>()
            val waiter = wait(sender) { woken += 0 }
            quiche.room = 0
            sender.close(ConnEnd.Released)
            yield()
            assertEquals(listOf(0), woken, "a waiter goes on when the connection ends")
            assertIs<QueueLife.Closed>(sender.offer(5))
            assertEquals(2L, counts.datagramsDroppedAtClose, "what was queued at the close point is dropped and counted")
            assertEquals(0, sender.queue.size(), "a closed queue counts nothing as admitted")
            waiter.join()
        }

    @Test
    fun aWaiterWhenTheQueueIsAlreadyLowGoesOnAtOnce() =
        recordedBlocking {
            val sender = sender(depth = 8)
            repeat(4) { sender.offer(it) }
            val woken = ArrayList<Int>()
            wait(sender) { woken += 0 }.join()
            assertEquals(listOf(0), woken)
        }

    @Test
    fun evictingWhileTheConnectionHoldsTheOldestEvictsTheOldestStillQueuedAndNeverWaits() {
        val sender = sender(depth = 4, overflow = Overflow.EvictOldest)
        repeat(4) { sender.offer(it) }
        val held = assertIs<DatagramSlot>(sender.queue.take(), "the connection holds the oldest, as it does while quiche copies it")
        assertEquals(Offered.Queued, sender.offer(8), "the full send path takes the new datagram at once")
        assertEquals(1L, counts.datagramsEvicted, "one eviction: the oldest the connection does not hold")
        sender.queue.done(held)
        sender.queue.left(1)
        sender.feed(clock.now())
        assertEquals(listOf(2, 3, 8), firstBytes())
    }

    @Test
    fun anEvictingQueueOfTheSmallestDepthWithItsPathFullEvictsItsOneQueuedDatagram() {
        val sender = sender(depth = MIN_SEND_DEPTH, overflow = Overflow.EvictOldest)
        repeat(MIN_SEND_DEPTH) { assertEquals(Offered.Queued, sender.offer(it)) }
        // One in quiche's queue, one at the door: each holds its place.
        val downstream = List(2) { assertIs<DatagramSlot>(sender.queue.take()) }
        assertEquals(Offered.Queued, sender.offer(9), "the one still queued is evicted for the new one")
        assertEquals(1L, counts.datagramsEvicted)
        assertEquals(MIN_SEND_DEPTH, sender.queue.size())
        downstream.forEach { sender.queue.done(it) }
        sender.queue.left(2)
    }

    @Test
    fun aRefusingQueueCountsADatagramUntilItLeavesTheSendPath() {
        val sender = sender(depth = 4)
        repeat(4) { sender.offer(it) }
        assertEquals(Offered.Full, sender.offer(8), "four queued: the bound")
        val held = assertIs<DatagramSlot>(sender.queue.take())
        assertEquals(Offered.Full, sender.offer(9), "a taken datagram still holds its place")
        sender.queue.done(held)
        sender.queue.left(1)
        assertEquals(Offered.Queued, sender.offer(10), "once it left the send path there is room, and no refusal is spurious")
        assertEquals(Offered.Full, sender.offer(11), "and the bound holds again")
    }

    @Test
    fun aFeedWhileQuicheIsFullStillWakesWaitersOnceTheQueueIsLow() =
        recordedBlocking {
            val sender = sender(depth = 8)
            repeat(8) { sender.offer(it) }
            quiche.room = 1
            sender.feed(clock.now())
            val woken = ArrayList<Int>()
            val waiter = wait(sender) { woken += 0 }
            // The send path falls to its low-water mark by a way other than this feed's own takes.
            repeat(4) {
                sender.queue.done(assertIs<DatagramSlot>(sender.queue.take()))
                sender.queue.left(1)
            }
            assertEquals(4, sender.queue.size())
            assertEquals(Refill.Nothing, sender.feed(clock.now()), "quiche is full and has written nothing: it is not asked")
            yield()
            assertEquals(listOf(0), woken, "a feed that returns early still wakes the waiters of a low queue")
            waiter.join()
        }

    @Test
    fun aFeedOfAClosedQueueWakesWaitersOnceItIsLow() =
        recordedBlocking {
            val sender = sender(depth = 8)
            repeat(8) { sender.offer(it) }
            val woken = ArrayList<Int>()
            val waiter = wait(sender) { woken += 0 }
            repeat(5) {
                sender.queue.done(assertIs<DatagramSlot>(sender.queue.take()))
                sender.queue.left(1)
            }
            sender.queue.close(ConnEnd.Released)
            sender.feed(clock.now())
            yield()
            assertEquals(listOf(0), woken)
            waiter.join()
        }

    @Test
    fun aQueueThatIsNeverOfferedADatagramMakesNoRingAndNoMemory() {
        val sender = sender(depth = 1024)
        sender.feed(clock.now())
        sender.trim(clock.now())
        assertIs<QueueParts.Unmade>(sender.queue.parts())
    }

    @Test
    fun aSteadyOccupancyOfOneKeepsTheMemoryOfAFewSlotsAfterManySends() {
        val sender = sender(depth = 1024)
        repeat(SENDS) {
            sender.offer(it and 0xFF)
            clock.at = Nanos(clock.at.value + STEP)
            sender.feed(clock.now())
            sender.written()
            sender.trim(clock.now())
        }
        val slots = assertIs<QueueParts.Made>(sender.queue.parts()).slots
        assertTrue(slots.made() <= 2, "one slot in use at a time: ${slots.made()} made")
        assertTrue(slots.keptWithMemory() <= 4, "a few kept: ${slots.keptWithMemory()}")
    }

    @Test
    fun aQueueThatWasFullOnceLetsTheMemoryGoOnceItHasBeenLowForAWhile() {
        val sender = sender(depth = 256)
        repeat(256) { sender.offer(it and 0xFF) }
        sender.feed(clock.now())
        sender.written()
        repeat(3) {
            clock.at = Nanos(clock.at.value + WINDOW)
            sender.offer(1)
            sender.feed(clock.now())
            sender.written()
            sender.trim(clock.now())
        }
        val slots = assertIs<QueueParts.Made>(sender.queue.parts()).slots
        assertTrue(slots.keptWithMemory() <= 4, "memory follows occupancy: ${slots.keptWithMemory()} slots keep memory")
    }

    @Test
    fun aFactoryThatThrowsLeavesTheQueueWorking() {
        val failing = FailingFactory()
        val q = QuicheConnRef(quiche, QuicheConn(1L))
        val sender =
            DatagramSender(q, DatagramQueue(4, Overflow.RefuseNew, failing, clock, counts), AgeBound.Unbounded, counts)
                .also { it.readRoom() }
        failing.failing = true
        val refused = assertIs<Offered.NoMemory>(sender.offer(1), "the factory's failure is the offer's answer, not a throw")
        assertIs<IllegalStateException>(refused.failure)
        assertEquals(0, sender.queue.size(), "a send whose memory failed holds no place")
        failing.failing = false
        repeat(4) { assertEquals(Offered.Queued, sender.offer(it), "the queue takes datagrams after the failure") }
        sender.feed(clock.now())
        assertEquals(listOf(0, 1, 2, 3), firstBytes())
        val slots = assertIs<QueueParts.Made>(sender.queue.parts()).slots
        sender.close(ConnEnd.Released)
        assertEquals(0, slots.holdingMemory(), "every slot's memory was freed at the close")
    }

    /** Makes network buffers, or throws while [failing]. */
    private class FailingFactory : BufferFactory by BufferPool.io {
        var failing = false

        override fun allocate(
            size: ByteCount,
            byteOrder: com.ditchoom.buffer.ByteOrder,
        ): PlatformBuffer {
            check(!failing) { "the factory fails" }
            return BufferPool.io.allocate(size, byteOrder)
        }
    }

    /** A caller parked in [sender] the way a [RoomWait] parks it inside a connection; runs [then] once woken. */
    private fun kotlinx.coroutines.CoroutineScope.wait(
        sender: DatagramSender,
        made: MutableList<RoomWait> = ArrayList(),
        then: () -> Unit,
    ): Job =
        launch(start = CoroutineStart.UNDISPATCHED) {
            suspendCancellableCoroutine { caller ->
                val wait = RoomWait(caller)
                made += wait
                sender.awaitRoom(wait)
            }
            then()
        }

    private fun bufferOf(vararg bytes: Int): PlatformBuffer =
        BufferPool.io.allocate((maxOf(bytes.size, 1)).bytes).apply {
            bytes.forEach { writeByte(it.toByte()) }
            resetForRead()
        }

    private fun heapBufferOf(vararg bytes: Int): PlatformBuffer =
        BufferFactory.managed().allocate(bytes.size.bytes).apply {
            bytes.forEach { writeByte(it.toByte()) }
            resetForRead()
        }

    private companion object {
        const val MAX = 1200
        const val DONE = -1
        const val TLS_FAIL = -10
        const val AGE = 10_000_000L
        const val SENDS = 10_000
        const val STEP = 1_000_000L
        const val WINDOW = 1_100_000_000L
    }
}
