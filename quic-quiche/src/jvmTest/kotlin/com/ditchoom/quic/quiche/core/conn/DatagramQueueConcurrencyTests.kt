package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.UnsafeMemory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.observe.ConnCounts
import com.ditchoom.quic.quiche.core.testing.VirtualClock
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Many threads offering to one datagram send queue while one takes from its head and holds what it took, as the
 * connection does while quiche copies a datagram: no datagram is lost, duplicated or torn, each sender's datagrams leave
 * in the order it offered them, an evicting queue evicts no more than it took, a refusal comes only at the bound, and a close
 * while offers run drops and counts what is queued and frees every slot's memory.
 */
class DatagramQueueConcurrencyTests {
    @Test
    fun refusingOffersFromManyThreadsAreEachQueuedOnceOrRefusedAtTheBound() = run(Overflow.RefuseNew)

    @Test
    fun evictingOffersFromManyThreadsAreEachTakenOnceOrEvictedAndAllButNeverRefused() = run(Overflow.EvictOldest)

    @Test
    fun refusingOffersFromManyThreadsWithNoTakerQueueExactlyTheBound() {
        val counts = ConnCounts()
        val queue = queue(Overflow.RefuseNew, counts)
        val queued = AtomicLong()
        val full = AtomicLong()
        val start = CountDownLatch(1)
        val senders =
            List(SENDERS) {
                thread {
                    val buffer = datagram()
                    start.await()
                    repeat(OFFERS / 10) {
                        when (queue.offer(buffer, SIZE)) {
                            is Offered.Queued -> queued.incrementAndGet()
                            is Offered.Full -> full.incrementAndGet()
                            is Offered.Contended, is Offered.NoMemory, is Offered.TooLarge, is QueueLife.Closed ->
                                error(
                                    "nothing contends without a taker",
                                )
                        }
                    }
                }
            }
        start.countDown()
        senders.forEach { it.join() }
        assertEquals(DEPTH.toLong(), queued.get(), "the bound is filled exactly: no place lost, none given twice")
        assertEquals(DEPTH, queue.size())
        assertEquals((SENDERS * OFFERS / 10).toLong() - DEPTH, full.get())
        queue.close(ConnEnd.Released)
    }

    @Test
    fun anEvictingOfferWhileTheConnectionHoldsTheOldestEvictsOneAndReturnsOnAnotherThread() {
        val counts = ConnCounts()
        val queue = queue(Overflow.EvictOldest, counts)
        val buffer = datagram()
        repeat(DEPTH) { assertEquals(Offered.Queued, queue.offer(buffer, SIZE)) }
        val held = assertIs<DatagramSlot>(queue.take())
        assertEquals(DEPTH, queue.size(), "the held one keeps its place: the send path is full")
        val answer = AtomicReference<Offered>()
        val done = CountDownLatch(1)
        thread {
            answer.set(queue.offer(buffer, SIZE))
            done.countDown()
        }
        assertTrue(done.await(WAIT_SECONDS, TimeUnit.SECONDS), "the offer returned while the oldest was still held")
        assertEquals(Offered.Queued, answer.get())
        assertEquals(1L, counts.datagramsEvicted, "one eviction, not one per cell the held datagram blocked")
        queue.done(held)
        queue.close(ConnEnd.Released)
    }

    @Test
    fun aCloseWhileOffersRunDropsAndCountsWhatIsQueuedAndFreesEverySlot() {
        val counts = ConnCounts()
        val queue = queue(Overflow.RefuseNew, counts)
        val queued = AtomicLong()
        val start = CountDownLatch(1)
        val senders =
            List(SENDERS) {
                thread {
                    val buffer = datagram()
                    start.await()
                    repeat(OFFERS) {
                        when (queue.offer(buffer, SIZE)) {
                            is Offered.Queued -> queued.incrementAndGet()
                            is Offered.Full, is Offered.Contended, is QueueLife.Closed -> Unit
                            is Offered.NoMemory, is Offered.TooLarge -> error("network memory is made, and every payload fits")
                        }
                    }
                }
            }
        start.countDown()
        var taken = 0L
        repeat(TAKES) {
            when (val slot = queue.take()) {
                is DatagramSlot -> {
                    queue.done(slot)
                    queue.left(1)
                    taken++
                }
                is Head.Empty -> Unit
            }
        }
        // The first offer makes the queue's parts; on a slow machine the takes above can finish before any sender ran.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (queued.get() == 0L) {
            assertTrue(System.nanoTime() < deadline, "no offer was queued within $WAIT_SECONDS s")
            Thread.onSpinWait()
        }
        val slots = assertIs<QueueParts.Made>(queue.parts()).slots
        queue.close(ConnEnd.Released)
        senders.forEach { it.join() }
        assertEquals(queued.get(), taken + counts.datagramsDroppedAtClose, "queued = taken + dropped at the close")
        assertEquals(0, slots.holdingMemory(), "every slot's memory is freed once the last offer left")
    }

    private fun run(overflow: Overflow) {
        val counts = ConnCounts()
        val queue = queue(overflow, counts)
        val queued = AtomicLong()
        val full = AtomicLong()
        val contended = AtomicLong()
        val start = CountDownLatch(1)
        val senders =
            List(SENDERS) { sender ->
                thread {
                    val buffer = datagram()
                    start.await()
                    for (n in 0 until OFFERS) {
                        UnsafeMemory.putInt(addressOf(buffer), sender)
                        UnsafeMemory.putInt(addressOf(buffer) + 4, n)
                        when (queue.offer(buffer, SIZE)) {
                            is Offered.Queued -> queued.incrementAndGet()
                            is Offered.Full -> full.incrementAndGet()
                            is Offered.Contended -> contended.incrementAndGet()
                            is QueueLife.Closed, is Offered.NoMemory, is Offered.TooLarge ->
                                error(
                                    "the queue is open, its memory made, and every payload fits",
                                )
                        }
                    }
                }
            }
        val last = IntArray(SENDERS) { -1 }
        var taken = 0L
        start.countDown()

        fun takeAll() {
            while (true) {
                val slot =
                    when (val head = queue.take()) {
                        is Head.Empty -> return
                        is DatagramSlot -> head
                    }
                val bytes = assertIs<SlotMemory.Made>(slot.memory).bytes
                val sender = UnsafeMemory.getInt(bytes.address)
                val n = UnsafeMemory.getInt(bytes.address + 4)
                assertEquals(SIZE, slot.length)
                assertTrue(n > last[sender], "sender $sender's datagram $n came after ${last[sender]}: each leaves once, in order")
                last[sender] = n
                // Held a moment, as the connection holds it while quiche copies it.
                Thread.onSpinWait()
                queue.done(slot)
                queue.left(1)
                taken++
            }
        }
        while (senders.any { it.isAlive }) takeAll()
        senders.forEach { it.join() }
        takeAll()
        assertEquals((SENDERS * OFFERS).toLong(), queued.get() + full.get() + contended.get(), "attempts = queued + refused")
        assertEquals(queued.get(), taken + counts.datagramsEvicted, "queued = taken + evicted")
        assertTrue(counts.datagramsEvicted <= queued.get(), "never more evictions than datagrams")
        when (overflow) {
            Overflow.RefuseNew -> assertEquals(0L, counts.datagramsEvicted)
            Overflow.EvictOldest -> assertEquals(0L, full.get(), "an evicting queue is never at its bound for a send")
        }
        queue.close(ConnEnd.Released)
    }

    private fun queue(
        overflow: Overflow,
        counts: ConnCounts,
    ) = DatagramQueue(DEPTH, overflow, BufferPool.io, VirtualClock(), counts)

    /** Every datagram a test made: an offer copies, and the buffer stays the offerer's, given back when the test is over. */
    private val made = java.util.concurrent.ConcurrentLinkedQueue<PlatformBuffer>()

    @kotlin.test.AfterTest
    fun giveBackTheDatagrams() = generateSequence { made.poll() }.forEach { it.freeNativeMemory() }

    private fun datagram(): PlatformBuffer =
        BufferPool.io.allocate(SIZE.bytes).apply {
            repeat(SIZE) { writeByte(0) }
            resetForRead()
            made += this
        }

    private fun addressOf(buffer: PlatformBuffer): Long =
        com.ditchoom.quic.quiche.core.udp.NativeBytes
            .addressing(buffer, { it }) { error("network memory has an address") }

    private companion object {
        const val DEPTH = 64
        const val SENDERS = 4
        const val OFFERS = 50_000
        const val SIZE = 16
        const val TAKES = 20_000
        const val WAIT_SECONDS = 5L
    }
}
