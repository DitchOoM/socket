package com.ditchoom.socket.machine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.nanoseconds

/** Each test sequences whole operations in one chosen order; [OrderedRingLincheckTest] covers every interleaving. */
class OrderedRingTests {
    private class Wakes : LaneWake {
        var count = 0

        override fun wake() {
            count++
        }
    }

    private class Retired {
        val payloads = mutableListOf<Long>()
        val hows = mutableListOf<Settlement>()

        fun take(ring: OrderedRing): Int =
            ring.retire { payload, how ->
                payloads += payload
                hows += how
            }
    }

    private fun OrderedRing.take(payload: Long): Seq = reserve(payload, Nanos(0), { error("full at $payload") }) { it }

    @Test
    fun outOfOrderSettlesRetireInArrivalOrder() {
        val wakes = Wakes()
        val ring = OrderedRing(8, wakes)
        val seqs = (0L until 5L).map { ring.take(100 + it) }
        val out = Retired()

        assertEquals(Settle.Settled, ring.settle(seqs[3], Settlement.Done))
        assertEquals(Settle.Settled, ring.settle(seqs[1], Settlement.Done))
        assertEquals(0, wakes.count)
        assertEquals(0, out.take(ring))
        assertEquals(Settle.Settled, ring.settle(seqs[0], Settlement.Done))
        assertEquals(1, wakes.count)
        assertEquals(2, out.take(ring))
        assertEquals(Settle.Settled, ring.settle(seqs[2], Settlement.Abandoned))
        assertEquals(2, wakes.count)
        assertEquals(Settle.Settled, ring.settle(seqs[4], Settlement.Done))
        assertEquals(2, wakes.count)
        assertEquals(3, out.take(ring))

        assertEquals(listOf(100L, 101L, 102L, 103L, 104L), out.payloads)
        assertEquals(
            listOf(Settlement.Done, Settlement.Done, Settlement.Abandoned, Settlement.Done, Settlement.Done),
            out.hows,
        )
    }

    @Test
    fun aSettleAfterTheLaneStoppedAtItWakesTheLane() {
        val wakes = Wakes()
        val ring = OrderedRing(4, wakes)
        val first = ring.take(1)
        val second = ring.take(2)
        ring.settle(first, Settlement.Done)
        assertEquals(1, wakes.count)
        assertEquals(1, Retired().take(ring)) // the lane stops at `second`, open
        ring.settle(second, Settlement.Done)
        assertEquals(2, wakes.count)
        assertEquals(1, Retired().take(ring))
    }

    @Test
    fun aSettleBehindAnOpenPlaceDoesNotWake() {
        val wakes = Wakes()
        val ring = OrderedRing(4, wakes)
        ring.take(1)
        val second = ring.take(2)
        assertEquals(Settle.Settled, ring.settle(second, Settlement.Done))
        assertEquals(0, wakes.count)
    }

    @Test
    fun settlingTwiceIsRefused() {
        val ring = OrderedRing(4, Wakes())
        val seq = ring.take(1)
        ring.settle(seq, Settlement.Done)
        assertEquals(Settle.Gone.AlreadySettled, ring.settle(seq, Settlement.Abandoned))
        val out = Retired()
        out.take(ring)
        assertEquals(listOf(Settlement.Done), out.hows)
        assertEquals(Settle.Gone.AlreadySettled, ring.settle(seq, Settlement.Done))
    }

    @Test
    fun aStaleHolderCannotSettleTheSlotsNextOccupant() {
        val ring = OrderedRing(2, Wakes())
        val stale = ring.take(1)
        ring.settle(stale, Settlement.Done)
        Retired().take(ring)
        ring.take(2)
        val occupant = ring.take(3) // same slot as `stale`, one generation on
        assertEquals((stale.raw and 1), (occupant.raw and 1))

        assertEquals(Settle.Gone.Superseded, ring.settle(stale, Settlement.Done))
        val out = Retired()
        assertEquals(0, out.take(ring))
        assertEquals(Settle.Settled, ring.settle(occupant, Settlement.Done))
    }

    @Test
    fun aFullRingRefusesAndRoomReturnsAfterRetire() {
        val ring = OrderedRing(3, Wakes())
        val seqs = (0L until 3L).map { ring.take(it) }
        assertEquals("full", ring.reserve(9, Nanos(0), { "full" }) { "reserved" })
        ring.settle(seqs[1], Settlement.Done)
        Retired().take(ring)
        assertEquals("full", ring.reserve(9, Nanos(0), { "full" }) { "reserved" })
        ring.settle(seqs[0], Settlement.Done)
        assertEquals(2, Retired().take(ring))
        assertEquals("reserved", ring.reserve(9, Nanos(0), { "full" }) { "reserved" })
        assertEquals("reserved", ring.reserve(9, Nanos(0), { "full" }) { "reserved" })
        assertEquals("full", ring.reserve(9, Nanos(0), { "full" }) { "reserved" })
    }

    @Test
    fun aSettleAfterResetTouchesNothingOnTheNewEpoch() {
        val wakes = Wakes()
        val ring = OrderedRing(2, wakes)
        val old = ring.take(10)
        val oldSettled = ring.take(11)
        ring.settle(oldSettled, Settlement.Done)

        val dropped = mutableListOf<Pair<Long, Unretired>>()
        assertEquals(2, ring.reset { payload, was -> dropped += payload to was })
        assertEquals(listOf(10L to Unretired.Open, 11L to Unretired.Done), dropped)

        assertEquals(Settle.Gone.Superseded, ring.settle(old, Settlement.Done))
        val fresh = ring.take(20)
        val reused = ring.take(21) // the slot `old` had
        assertEquals(old.raw and 1, fresh.raw and 1)
        assertEquals(Settle.Gone.Superseded, ring.settle(old, Settlement.Done))
        assertEquals(Settle.Gone.Superseded, ring.settle(oldSettled, Settlement.Done))
        assertEquals(0, Retired().take(ring))

        val before = wakes.count
        ring.settle(reused, Settlement.Done)
        assertEquals(before, wakes.count)
        ring.settle(fresh, Settlement.Done)
        assertEquals(before + 1, wakes.count)
        val out = Retired()
        assertEquals(2, out.take(ring))
        assertEquals(listOf(20L, 21L), out.payloads)
    }

    @Test
    fun aCancelledHandlerAbandonsItsPlaceInOrder() =
        runTest {
            val ring = OrderedRing(4, Wakes())
            val first = ring.take(1)
            val second = ring.take(2)
            val started = CompletableDeferred<Unit>()
            val handler =
                launch {
                    ring.settleAfter(first) {
                        started.complete(Unit)
                        CompletableDeferred<Unit>().await()
                    }
                }
            started.await()
            ring.settleAfter(second) { }
            handler.cancel()
            handler.join()

            val out = Retired()
            assertEquals(2, out.take(ring))
            assertEquals(listOf(Settlement.Abandoned, Settlement.Done), out.hows)
        }

    @Test
    fun aThrowingHandlerAbandonsAndRethrows() {
        val ring = OrderedRing(4, Wakes())
        val seq = ring.take(1)
        assertFailsWith<CancellationException> { ring.settleAfter(seq) { throw CancellationException("stop") } }
        val out = Retired()
        out.take(ring)
        assertEquals(listOf(Settlement.Abandoned), out.hows)
    }

    @Test
    fun numbersWrapPastTheirLargestValue() {
        val wakes = Wakes()
        val ring = OrderedRing(4, wakes, OrderedRing.SEQ_MASK - 2)
        val out = Retired()
        val seen = mutableListOf<Long>()
        repeat(12) { round ->
            val a = ring.take(round * 2L)
            val b = ring.take(round * 2L + 1)
            seen += a.raw
            seen += b.raw
            ring.settle(b, Settlement.Done)
            assertEquals(round, wakes.count)
            ring.settle(a, Settlement.Done)
            assertEquals(round + 1, wakes.count)
            assertEquals(2, out.take(ring))
        }
        assertEquals((0L until 24L).toList(), out.payloads)
        assertEquals(OrderedRing.SEQ_MASK - 2, seen.first())
        assertEquals(0L, seen[3])
        assertEquals(12, wakes.count)
    }

    @Test
    fun aStaleHolderAcrossTheWrapIsRefused() {
        val ring = OrderedRing(1, Wakes(), OrderedRing.SEQ_MASK)
        val stale = ring.take(1)
        ring.settle(stale, Settlement.Done)
        Retired().take(ring)
        val wrapped = ring.take(2)
        assertEquals(0L, wrapped.raw)
        assertEquals(Settle.Gone.Superseded, ring.settle(stale, Settlement.Done))
        assertEquals(Settle.Settled, ring.settle(wrapped, Settlement.Done))
    }

    @Test
    fun lagReportsTheOldestUnretiredPlace() {
        val ring = OrderedRing(4, Wakes())
        assertEquals(Lag.None, ring.lag(Nanos(5)))
        val first = ring.reserve(1, Nanos(100), { error("full") }) { it }
        ring.reserve(2, Nanos(150), { error("full") }) { it }
        val behind = assertIs<Lag.Behind>(ring.lag(Nanos(400)))
        assertEquals(2, behind.unretired)
        assertEquals(300.nanoseconds, behind.oldest)
        ring.settle(first, Settlement.Done)
        Retired().take(ring)
        assertEquals(250.nanoseconds, assertIs<Lag.Behind>(ring.lag(Nanos(400))).oldest)
    }

    @Test
    fun aSettleOfAPlaceNeverReservedIsSuperseded() {
        val ring = OrderedRing(4, Wakes())
        assertEquals(Settle.Gone.Superseded, ring.settle(Seq(2), Settlement.Done))
        assertEquals(Settle.Gone.Superseded, ring.settle(Seq(OrderedRing.SEQ_MASK), Settlement.Done))
    }

    @Test
    fun capacityOutsideItsRangeIsRefusedTyped() {
        assertEquals(0, assertFailsWith<CapacityOutOfRange> { OrderedRing(0, Wakes()) }.capacity)
        assertFailsWith<CapacityOutOfRange> { OrderedRing(OrderedRing.MAX_CAPACITY + 1, Wakes()) }
        assertEquals(65_535, OrderedRing(65_535, Wakes()).capacity)
    }
}
