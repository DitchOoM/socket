package com.ditchoom.socket.quic.core.edge

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** One connection's send limit and the process total behind it, moved the way the loop moves them. */
class SendLimitsTests {
    private val total = SendTotal(4L * SEND_MOST)

    private fun budget(
        total: SendTotal = this.total,
        reserve: Int = SEND_RESERVE,
    ) = SendBudget(SendLimits.Default, reserve, total)

    @Test
    fun aConnectionBeginsAtTheStartLimitAndHoldsNothingFromTheTotal() {
        val budget = budget()
        assertEquals(SEND_START, budget.limit())
        assertEquals(0, budget.claimed())
        assertEquals(4L * SEND_MOST, total.free())
    }

    @Test
    fun aPeerThatKeepsUpDoublesTheLimitToTheMostAndNoFurther() {
        val budget = budget()
        var steps = 0
        while (budget.limit() < SEND_MOST) {
            budget.queued(budget.limit())
            budget.gone(budget.used())
            val before = budget.limit()
            budget.drained(Drain.KeptUp, pressed = true)
            assertEquals(before * 2, budget.limit())
            steps++
        }
        assertEquals(4, steps, "64 KiB doubles four times to 1 MiB")
        budget.drained(Drain.KeptUp, pressed = true)
        assertEquals(SEND_MOST, budget.limit())
    }

    @Test
    fun aQueueUnderHalfTheLimitMovesNothing() {
        val budget = budget()
        assertEquals(false, budget.pressed())
        budget.drained(Drain.KeptUp, pressed = false)
        budget.drained(Drain.Stuck, pressed = false)
        assertEquals(SEND_START, budget.limit())
    }

    @Test
    fun aPeerThatTakesNothingHalvesTheLimitDownToTheFloorAndGivesWhatItHeldBack() {
        val budget = budget()
        repeat(4) { budget.drained(Drain.KeptUp, pressed = true) }
        budget.queued(SEND_MOST - OUTBOX_CAPACITY)
        budget.room(0)
        assertEquals(SEND_MOST - SEND_FLOOR, budget.claimed(), "the limit above the floor is held, in one grant")
        while (budget.limit() > SEND_FLOOR) budget.drained(Drain.Stuck, pressed = true)
        assertEquals(SEND_FLOOR, budget.limit())
        assertEquals(0, budget.claimed(), "a connection at its floor holds nothing from the total")
        assertEquals(4L * SEND_MOST, total.free())
    }

    @Test
    fun aQueueDownToTheFloorGivesTheClaimBackWithoutTouchingTheLimit() {
        val budget = budget()
        repeat(4) { budget.drained(Drain.KeptUp, pressed = true) }
        budget.queued(SEND_MOST / 2)
        budget.room(0)
        assertTrue(budget.claimed() > 0)
        budget.gone(SEND_MOST / 2)
        budget.drained(Drain.KeptUp, pressed = false)
        assertEquals(0, budget.claimed())
        assertEquals(SEND_MOST, budget.limit())
        assertEquals(4L * SEND_MOST, total.free())
    }

    @Test
    fun aTotalWithNothingLeftLeavesEveryConnectionItsFloorAndEveryStreamItsReserve() {
        val spent = SendTotal(0L)
        val budget = budget(spent)
        repeat(4) { budget.drained(Drain.KeptUp, pressed = true) }
        budget.queued(SEND_FLOOR)
        assertEquals(0, budget.claimed())
        assertEquals(SEND_RESERVE, budget.room(0), "past the floor a stream still has its own reserve")
        assertTrue(budget.room(SEND_RESERVE) <= 0, "and no more")
    }

    @Test
    fun aStuckConnectionDoesNotStopAnother() {
        val tight = SendTotal(SEND_MOST.toLong())
        val stuck = budget(tight)
        val other = budget(tight)
        repeat(4) { stuck.drained(Drain.KeptUp, pressed = true) }
        stuck.queued(SEND_MOST - SEND_FLOOR)
        stuck.room(0)
        assertTrue(tight.free() < SEND_MOST / 2, "the stuck connection holds most of the total")
        // The peer does not read: every drain takes nothing, and the limit and its claim shrink.
        while (stuck.limit() > SEND_FLOOR) stuck.drained(Drain.Stuck, pressed = true)
        assertEquals(0, stuck.claimed())
        repeat(4) { other.drained(Drain.KeptUp, pressed = true) }
        other.queued(SEND_MOST / 2)
        assertTrue(other.room(0) > 0, "the other connection may queue, with what the stuck one gave back")
        assertTrue(other.claimed() > 0)
    }

    @Test
    fun aConnectionThatEndedGivesItsClaimBackOnceAndTakesNothingMore() {
        val budget = budget()
        repeat(4) { budget.drained(Drain.KeptUp, pressed = true) }
        budget.queued(SEND_MOST / 2)
        budget.room(0)
        val held = budget.claimed()
        assertTrue(held > 0)
        budget.close()
        budget.close()
        assertEquals(4L * SEND_MOST, total.free())
        budget.room(0)
        assertEquals(0, budget.claimed())
        assertEquals(4L * SEND_MOST, total.free(), "a sender that asks after the end takes nothing")
    }
}
