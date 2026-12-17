package com.ditchoom.sansio

import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The in-flight table, one call at a time and with each race forced: an [Interleave] runs the racing call at a named
 * point inside the other, so every interleaving below happens on every run, on every platform.
 */
class InFlightTableTests {
    private class Calls : Op() {
        override fun save(into: CallBuilder) = Unit

        val log = StringBuilder()

        override fun run(now: Nanos) {
            log.append("run;")
        }

        override fun settled(outcome: OpResult) {
            log.append("settled ${outcome.raw};")
        }

        override fun ended(end: Failure) {
            log.append("ended $end;")
        }

        override fun reached(milestone: OpResult) {
            log.append("reached ${milestone.raw};")
        }
    }

    private class Wakes : LaneWake {
        var count = 0

        override fun wake() {
            count++
        }
    }

    /** Runs [race] once, the first time the table reaches [point]. */
    private class At(
        private val point: Int,
    ) : Interleave {
        var race: () -> Unit = {}

        override fun at(point: Int) {
            if (point != this.point) return
            val r = race
            race = {}
            r()
        }
    }

    private val wakes = Wakes()
    private val end = End.Lost(LossKind.Other)

    private fun InFlightTable.ran(
        op: Op,
        now: Long = 0,
    ): Long {
        val seq = reserve(op)
        assertEquals(Submit.Queued, submit(seq, wakes))
        drain(Nanos(now))
        return seq
    }

    @Test
    fun aReservedOpRunsOnceOnTheLaneAndSettlesOnce() {
        val table = InFlightTable(4, Interleave.None)
        val op = Calls()
        val seq = table.reserve(op)
        assertEquals("", op.log.toString(), "reserving runs nothing")
        assertEquals(Submit.Queued, table.submit(seq, wakes))
        assertEquals(1, wakes.count, "a submit wakes the lane")
        table.drain(Nanos(0))
        table.drain(Nanos(0))
        assertEquals(Settle.Settled, table.settle(seq, OpResult(7)))
        assertEquals(Settle.AlreadySettled, table.settle(seq, OpResult(8)))
        assertEquals("run;settled 7;", op.log.toString())
        assertEquals(0, table.inFlight)
    }

    @Test
    fun queuedOpsRunInSubmitOrder() {
        val table = InFlightTable(4, Interleave.None)
        val order = StringBuilder()
        val ops =
            List(3) { k ->
                object : Op() {
                    override fun save(into: CallBuilder) = Unit

                    override fun run(now: Nanos) {
                        order.append(k)
                    }

                    override fun settled(outcome: OpResult) = Unit

                    override fun ended(end: Failure) = Unit
                }
            }
        val seqs = ops.map { table.reserve(it) }
        for (k in listOf(2, 0, 1)) table.submit(seqs[k], wakes)
        table.drain(Nanos(0))
        assertEquals("201", order.toString())
    }

    @Test
    fun theTableRefusesPastItsMaximumAndRoomReturnsOnSettle() {
        val table = InFlightTable(2, Interleave.None)
        val a = table.ran(Calls())
        table.ran(Calls())
        assertEquals(InFlightTable.FULL, table.reserve(Calls()))
        table.settle(a, OpResult(0))
        assertEquals(true, table.reserve(Calls()) >= 0)
    }

    @Test
    fun aMaximumThatIsNoPowerOfTwoStillBounds() {
        val table = InFlightTable(3, Interleave.None)
        repeat(3) { table.ran(Calls()) }
        assertEquals(InFlightTable.FULL, table.reserve(Calls()))
    }

    @Test
    fun aStaleNumberNeverTouchesTheSlotsNextOccupant() {
        val table = InFlightTable(1, Interleave.None)
        val first = Calls()
        val old = table.ran(first)
        table.settle(old, OpResult(1))
        val second = Calls()
        val now = table.ran(second)
        assertEquals(Settle.Superseded, table.settle(old, OpResult(2)))
        assertEquals(Settle.Superseded, table.abandon(old))
        assertEquals(Submit.Gone, table.submit(old, wakes))
        assertEquals(Settle.Settled, table.settle(now, OpResult(3)))
        assertEquals("run;settled 1;", first.log.toString())
        assertEquals("run;settled 3;", second.log.toString())
    }

    @Test
    fun aPlaceIsSubmittedOnce() {
        val table = InFlightTable(2, Interleave.None)
        val op = Calls()
        val seq = table.reserve(op)
        assertEquals(Submit.Queued, table.submit(seq, wakes))
        assertEquals(Submit.Gone, table.submit(seq, wakes))
        table.drain(Nanos(0))
        assertEquals("run;", op.log.toString())
    }

    @Test
    fun abandoningAnUnsubmittedPlaceFreesIt() {
        val table = InFlightTable(1, Interleave.None)
        val op = Calls()
        val seq = table.reserve(op)
        assertEquals(Settle.Settled, table.abandon(seq))
        assertEquals(0, table.inFlight)
        assertEquals(Submit.Gone, table.submit(seq, wakes))
        table.drain(Nanos(0))
        assertEquals("", op.log.toString())
    }

    @Test
    fun anAbandonedRunningPlaceStaysUntilSettledAndItsOpIsNotCalled() {
        val table = InFlightTable(1, Interleave.None)
        val op = Calls()
        val seq = table.ran(op)
        assertEquals(Settle.Settled, table.abandon(seq))
        assertEquals(Settle.AlreadySettled, table.abandon(seq))
        assertEquals(1, table.inFlight, "the protocol still owns the place")
        assertEquals(Settle.Settled, table.settle(seq, OpResult(1)))
        assertEquals(0, table.inFlight)
        assertEquals("run;", op.log.toString())
    }

    @Test
    fun anAbandonedQueuedOpStillRuns() {
        val table = InFlightTable(1, Interleave.None)
        val op = Calls()
        val seq = table.reserve(op)
        table.submit(seq, wakes)
        assertEquals(Settle.Settled, table.abandon(seq))
        table.drain(Nanos(0))
        assertEquals("run;", op.log.toString(), "the protocol settles what it was given")
        table.settle(seq, OpResult(0))
        assertEquals("run;", op.log.toString())
    }

    @Test
    fun settlingAPlaceThatNeverRanIsRefusedTyped() {
        val table = InFlightTable(2, Interleave.None)
        val seq = table.reserve(Calls())
        assertEquals(seq, assertFailsWith<PlaceNotRun> { table.settle(seq, OpResult(0)) }.seq.raw)
        table.submit(seq, wakes)
        assertEquals(seq, assertFailsWith<PlaceNotRun> { table.settle(seq, OpResult(0)) }.seq.raw)
    }

    @Test
    fun theSweepEndsEveryHeldPlaceOnceAndSealsTheTable() {
        val table = InFlightTable(4, Interleave.None)
        val reserved = Calls()
        val queued = Calls()
        val running = Calls()
        val abandoned = Calls()
        val r = table.reserve(reserved)
        table.submit(table.reserve(queued), wakes)
        val ran = table.ran(running)
        val gone = table.reserve(abandoned)
        table.submit(gone, wakes)
        table.drain(Nanos(0))
        table.abandon(gone)
        table.sweep(end)
        assertEquals("ended $end;", reserved.log.toString())
        assertEquals("run;ended $end;", queued.log.toString(), "queued before the drain above")
        assertEquals("run;ended $end;", running.log.toString())
        assertEquals("run;", abandoned.log.toString())
        assertEquals(0, table.inFlight)
        assertEquals(InFlightTable.ENDED, table.reserve(Calls()))
        assertEquals(Submit.Gone, table.submit(r, wakes))
        assertEquals(Settle.AlreadySettled, table.settle(ran, OpResult(0)))
    }

    // ── forced interleavings ─────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun abandonBetweenASettlesReadAndItsFreeWinsAndTheOpIsNotCalled() {
        val at = At(Interleave.SETTLE_READ)
        val table = InFlightTable(1, at)
        val op = Calls()
        val seq = table.ran(op)
        var abandoned = Settle.Superseded
        at.race = { abandoned = table.abandon(seq) }
        assertEquals(Settle.Settled, table.settle(seq, OpResult(1)))
        assertEquals(Settle.Settled, abandoned, "the abandon decided first")
        assertEquals("run;", op.log.toString(), "an abandoned op is never settled")
        assertEquals(0, table.inFlight)
    }

    @Test
    fun abandonAfterTheSettleFreedThePlaceAnswersAlreadySettled() {
        val table = InFlightTable(1, Interleave.None)
        val op = Calls()
        val seq = table.ran(op)
        table.settle(seq, OpResult(1))
        assertEquals(Settle.AlreadySettled, table.abandon(seq))
        assertEquals("run;settled 1;", op.log.toString())
    }

    @Test
    fun aSweepWhileAReserverHoldsItsSlotUnpublishedEndsTheReserveNotTheOp() {
        val at = At(Interleave.RESERVE_CLAIMED)
        val table = InFlightTable(2, at)
        at.race = { table.sweep(end) }
        val op = Calls()
        assertEquals(InFlightTable.ENDED, table.reserve(op))
        assertEquals("", op.log.toString(), "one answer: the reserve's, not also ended")
        assertEquals(0, table.inFlight)
    }

    @Test
    fun aSweepAfterAReserverPublishedEndsTheOpAndTheReserveKeepsItsNumber() {
        val at = At(Interleave.RESERVE_STORED)
        val table = InFlightTable(2, at)
        at.race = { table.sweep(end) }
        val op = Calls()
        val seq = table.reserve(op)
        assertEquals(true, seq >= 0)
        assertEquals("ended $end;", op.log.toString(), "one answer: ended, on the lane")
        assertEquals(Submit.Gone, table.submit(seq, wakes))
        assertEquals(0, table.inFlight)
    }

    @Test
    fun aDrainBetweenASubmitsQueueAndItsInboxStoreFindsNothingAndTheSubmitWakesAfter() {
        val at = At(Interleave.SUBMIT_QUEUED)
        val table = InFlightTable(2, at)
        val op = Calls()
        val seq = table.reserve(op)
        at.race = {
            table.drain(Nanos(0))
            assertEquals("", op.log.toString())
            assertEquals(0, wakes.count, "the wake comes after the store")
        }
        assertEquals(Submit.Queued, table.submit(seq, wakes))
        assertEquals(1, wakes.count)
        table.drain(Nanos(0))
        assertEquals("run;", op.log.toString())
    }

    @Test
    fun aSubmitRacingTheEndIsEndedOnceAndNeverRuns() {
        val at = At(Interleave.SUBMIT_QUEUED)
        val table = InFlightTable(2, at)
        val op = Calls()
        val seq = table.reserve(op)
        at.race = { table.sweep(end) }
        assertEquals(Submit.Queued, table.submit(seq, wakes))
        table.drain(Nanos(0))
        assertEquals("ended $end;", op.log.toString())
    }

    @Test
    fun anAbandonOnceTheEndHasSealedLeavesThePlaceToTheSweepWhichEndsItsOp() {
        val at = At(Interleave.SWEEP_SEALED)
        val table = InFlightTable(2, at)
        val op = Calls()
        val seq = table.ran(op)
        var abandoned = Settle.Settled
        at.race = { abandoned = table.abandon(seq) }
        table.sweep(end)
        assertEquals(Settle.AlreadySettled, abandoned, "the end came first: the op is called")
        assertEquals("run;ended $end;", op.log.toString())
    }

    // ── milestones ───────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun milestonesAreToldInOrderAndThePlaceStaysUntilSettled() {
        val table = InFlightTable(1, Interleave.None)
        val op = Calls()
        val seq = table.ran(op)
        assertEquals(Settle.Settled, table.reach(seq, OpResult(3)))
        assertEquals(Settle.Settled, table.reach(seq, OpResult(4)))
        assertEquals(1, table.inFlight, "a milestone frees nothing")
        assertEquals(Settle.Settled, table.settle(seq, OpResult(5)))
        assertEquals(Settle.AlreadySettled, table.reach(seq, OpResult(6)))
        assertEquals("run;reached 3;reached 4;settled 5;", op.log.toString())
    }

    @Test
    fun aMilestoneForAPlaceNotRunIsRefusedTypedAndForAnotherNumberIsSuperseded() {
        val table = InFlightTable(1, Interleave.None)
        val seq = table.reserve(Calls())
        assertFailsWith<PlaceNotRun> { table.reach(seq, OpResult(1)) }
        assertEquals(Settle.Superseded, table.reach(seq + 1, OpResult(1)))
    }

    @Test
    fun aMilestoneAfterTheCallerAbandonedTellsNoOne() {
        val table = InFlightTable(1, Interleave.None)
        val op = Calls()
        val seq = table.ran(op)
        assertEquals(Settle.Settled, table.abandon(seq))
        assertEquals(Settle.Settled, table.reach(seq, OpResult(3)), "the place is still held")
        assertEquals(Settle.Settled, table.settle(seq, OpResult(5)))
        assertEquals("run;", op.log.toString())
    }

    @Test
    fun anAbandonAfterAMilestoneReadItsPlaceIsOrderedAfterItAndNothingIsToldThen() {
        val at = At(Interleave.REACH_READ)
        val table = InFlightTable(1, at)
        val op = Calls()
        val seq = table.ran(op)
        var abandoned = Settle.Superseded
        at.race = { abandoned = table.abandon(seq) }
        assertEquals(Settle.Settled, table.reach(seq, OpResult(3)))
        assertEquals(Settle.Settled, abandoned, "the caller left after the milestone")
        assertEquals(Settle.Settled, table.reach(seq, OpResult(4)))
        assertEquals(Settle.Settled, table.settle(seq, OpResult(5)))
        assertEquals("run;reached 3;", op.log.toString(), "the milestone under way finished; nothing after it")
        assertEquals(0, table.inFlight)
    }

    @Test
    fun aSlotNamesOnePlaceAtATime() {
        val table = InFlightTable(3, Interleave.None)
        val seqs = LongArray(3) { table.reserve(Calls()) }
        val slots = seqs.map { table.slotOf(it) }
        assertEquals(3, slots.toSet().size)
        assertEquals(true, slots.all { it in 0 until table.size })
        assertEquals(Settle.Settled, table.abandon(seqs[1]))
        val again = table.reserve(Calls())
        assertEquals(false, table.slotOf(again) == slots[0] || table.slotOf(again) == slots[2], "a held slot is never handed out")
    }
}
