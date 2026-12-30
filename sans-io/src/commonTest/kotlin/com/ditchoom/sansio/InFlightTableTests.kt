package com.ditchoom.sansio

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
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
    private class Calls(
        private val holds: Int = 0,
    ) : Op() {
        override fun save(into: CallBuilder) = Unit

        override val sendBytes: ByteCount get() = holds.bytes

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

        /** Runs once, while the lane asks this op. */
        var whileAsked: () -> Unit = {}
        var releases = 0

        override fun offline(now: Nanos): Due {
            log.append("asked;")
            val happens = whileAsked
            whileAsked = {}
            happens()
            return Due.Never
        }

        override fun cancelled(now: Nanos) {
            log.append("cancelled;")
        }

        override fun released() {
            releases++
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

    private fun bounded(bytes: Long) = InFlightTable(1_024, Interleave.None, maxWaitingBytes = bytes)

    /** With no link the queue is bounded by what it holds, long before its places are used up. */
    @Test
    fun theOpsThatWaitForALinkAreBoundedByTheirBytes() {
        val table = bounded(100)
        repeat(10) { table.submit(table.reserve(Calls(10)), wakes) }
        assertEquals(100, table.waitingBytes)
        assertEquals(InFlightTable.FULL, table.reserve(Calls(1)))
        assertEquals(10, table.inFlight, "a refused op holds no place")
        assertEquals(true, table.reserve(Calls(0)) >= 0, "one that holds nothing is not refused for its bytes")
        table.drain(Nanos(0))
        assertEquals(0, table.waitingBytes, "a link ran them: they are the link's queue now")
        assertEquals(true, table.reserve(Calls(100)) >= 0)
    }

    @Test
    fun anOpLargerThanTheBoundIsTakenWhenNothingElseWaits() {
        val table = bounded(100)
        val large = table.reserve(Calls(500))
        assertEquals(true, large >= 0)
        assertEquals(InFlightTable.FULL, table.reserve(Calls(1)))
        assertEquals(Settle.Settled, table.abandon(large))
        assertEquals(true, table.reserve(Calls(1)) >= 0)
    }

    /** However a waiting place is given up, its bytes are given back with it, once. */
    @Test
    fun everyWayOutOfTheQueueGivesTheBytesBack() {
        val table = bounded(100)
        assertEquals(Settle.Settled, table.abandon(table.reserve(Calls(100))))
        assertEquals(0, table.waitingBytes, "abandoned before it was submitted")
        assertEquals(QueuedCancel.Cancelled, table.cancelQueued(table.reserve(Calls(100)), wakes))
        assertEquals(0, table.waitingBytes, "cancelled before it was submitted")
        val queued = table.reserve(Calls(100))
        table.submit(queued, wakes)
        assertEquals(QueuedCancel.Cancelled, table.cancelQueued(queued, wakes))
        assertEquals(0, table.waitingBytes, "cancelled in the queue")
        val asked = Calls(100)
        val seq = table.reserve(asked)
        table.submit(seq, wakes)
        asked.whileAsked = { assertEquals(QueuedCancel.Cancelled, table.cancelQueued(seq, wakes)) }
        table.offline(Nanos(0), table.ready())
        assertEquals(0, table.waitingBytes, "cancelled while it was asked")
        val expired = Calls(100)
        val late = table.reserve(expired)
        table.submit(late, wakes)
        expired.whileAsked = { assertEquals(Settle.Settled, table.settle(late, OpResult(1))) }
        table.offline(Nanos(0), table.ready())
        assertEquals(0, table.waitingBytes, "settled itself with no link")
        table.submit(table.reserve(Calls(100)), wakes)
        table.sweep(end, Nanos(0))
        assertEquals(0, table.waitingBytes, "the session ended")
    }

    /** A slot used again counts what its new op holds, and an op a link ran is not counted off a second time as it settles. */
    @Test
    fun aSlotUsedAgainCountsItsNewOp() {
        val table = InFlightTable(1, Interleave.None, maxWaitingBytes = 100)
        for (bytes in listOf(100, 0, 30, 100)) {
            val seq = table.reserve(Calls(bytes))
            assertEquals(bytes.toLong(), table.waitingBytes)
            table.submit(seq, wakes)
            table.drain(Nanos(0))
            table.settle(seq, OpResult(0))
            assertEquals(0, table.waitingBytes)
        }
        table.ran(Calls(100))
        table.sweep(end, Nanos(0))
        assertEquals(0, table.waitingBytes, "swept after it ran")
    }

    @Test
    fun anAbandonedOpInTheQueueHoldsItsBytesUntilALinkRunsIt() {
        val table = bounded(100)
        val seq = table.reserve(Calls(100))
        table.submit(seq, wakes)
        assertEquals(Settle.Settled, table.abandon(seq))
        assertEquals(100, table.waitingBytes, "it is still sent, so its bytes are still held")
        table.drain(Nanos(0))
        assertEquals(0, table.waitingBytes)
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
        table.sweep(end, Nanos(0))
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
        at.race = { table.sweep(end, Nanos(0)) }
        val op = Calls()
        assertEquals(InFlightTable.ENDED, table.reserve(op))
        assertEquals("", op.log.toString(), "one answer: the reserve's, not also ended")
        assertEquals(0, table.inFlight)
    }

    @Test
    fun aSweepAfterAReserverPublishedEndsTheOpAndTheReserveKeepsItsNumber() {
        val at = At(Interleave.RESERVE_STORED)
        val table = InFlightTable(2, at)
        at.race = { table.sweep(end, Nanos(0)) }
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
        at.race = { table.sweep(end, Nanos(0)) }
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
        table.sweep(end, Nanos(0))
        assertEquals(Settle.AlreadySettled, abandoned, "the end came first: the op is called")
        assertEquals("run;ended $end;", op.log.toString())
    }

    // ── a cancel against the lane that takes the place, both orders forced at each point ────────────────────────────────

    private fun InFlightTable.queued(op: Op): Long = reserve(op).also { assertEquals(Submit.Queued, submit(it, wakes)) }

    /** The two ways the lane takes a queued place: a link runs it, an offline pass asks it. */
    private val takes =
        listOf<Pair<String, (InFlightTable) -> Unit>>(
            "run;" to { it.drain(Nanos(0)) },
            "asked;" to { it.offline(Nanos(0), it.ready()) },
        )

    @Test
    fun aCancelBetweenTheLanesReadAndItsTakeWinsAndTheOpIsNeverRunOrAsked() {
        for ((_, take) in takes) {
            val at = At(Interleave.TAKE_READ)
            val table = InFlightTable(1, at)
            val op = Calls()
            val seq = table.queued(op)
            val answers = ArrayList<QueuedCancel>()
            at.race = { answers += table.cancelQueued(seq, wakes) }
            take(table)
            // The lane's next turn, which the cancel's wake asked for.
            table.drain(Nanos(0))
            assertEquals(listOf<QueuedCancel>(QueuedCancel.Cancelled), answers)
            assertEquals("cancelled;", op.log.toString())
            assertEquals(1, op.releases)
            assertEquals(0, table.inFlight, "its place is free")
        }
    }

    /** Waits until 5, and says how often it was asked. */
    private class DueAtFive : Op() {
        val log = StringBuilder()

        override fun save(into: CallBuilder) = Unit

        override fun run(now: Nanos) = Unit

        override fun settled(outcome: OpResult) = Unit

        override fun ended(end: Failure) = Unit

        override fun offline(now: Nanos): Due {
            log.append("asked@${now.raw};")
            return if (now.raw < 5) Due.at(Nanos(5)) else Due.Never
        }

        override fun cancelled(now: Nanos) {
            log.append("cancelled;")
        }
    }

    /** Ends a pass that meets one given-up operation again and again: it would never end by itself. */
    private class MetOnce : Takes() {
        var missed = 0

        override fun took(
            seq: Long,
            fate: Int,
        ) = Unit

        override fun passedOver(seq: Long) = Unit

        override fun missed(seq: Long) {
            missed++
            check(missed == 1) { "the pass meets the cancelled operation for ever" }
        }

        override fun stored(
            place: Long,
            how: Settlement,
        ) = Unit
    }

    @Test
    fun aCancelAsADueOperationIsAskedAgainEndsThePassAndTheNextOneTellsTheOperation() {
        val at = At(Interleave.TAKE_READ)
        val table = InFlightTable(4, at)
        val op = DueAtFive()
        val seq = table.queued(op)
        table.offline(Nanos(0), table.ready())
        assertEquals(5L, table.earliestDue())
        val meets = MetOnce().also { table.takes = it }
        at.race = { assertEquals(QueuedCancel.Cancelled, table.cancelQueued(seq, wakes)) }
        table.offline(Nanos(5), 0)
        assertEquals(1, meets.missed)
        assertEquals(Due.NEVER, table.earliestDue(), "nothing is due any more")
        assertEquals("asked@0;", op.log.toString())
        // The pass that the cancel's wake asked for.
        table.offline(Nanos(5), 0)
        assertEquals("asked@0;cancelled;", op.log.toString())
        assertEquals(0, table.inFlight, "its place is free")
    }

    @Test
    fun aLinkThatRunsTheOpBetweenACancelsReadAndItsDecisionIsFaster() {
        val at = At(Interleave.CANCEL_READ)
        val table = InFlightTable(1, at)
        val op = Calls()
        val seq = table.queued(op)
        at.race = { table.drain(Nanos(0)) }
        assertEquals(QueuedCancel.LaneWasFaster, table.cancelQueued(seq, wakes))
        assertEquals("run;", op.log.toString())
        assertEquals(0, op.releases, "the protocol still holds it")
        table.settle(seq, OpResult(1))
        assertEquals(1, op.releases)
    }

    @Test
    fun aPassThatAskedTheOpBetweenACancelsReadAndItsDecisionLeavesItQueuedAndTheCancelWins() {
        val at = At(Interleave.CANCEL_READ)
        val table = InFlightTable(1, at)
        val op = Calls()
        val seq = table.queued(op)
        at.race = { table.offline(Nanos(0), table.ready()) }
        assertEquals(QueuedCancel.Cancelled, table.cancelQueued(seq, wakes))
        assertEquals(1, table.inFlight, "the lane frees it")
        table.offline(Nanos(0), table.ready())
        assertEquals("asked;cancelled;", op.log.toString())
        assertEquals(1, op.releases)
        assertEquals(0, table.inFlight)
    }

    @Test
    fun aLinksTurnBetweenACancelsWinAndItsWordToTheLaneFreesThePlaceOnce() {
        val at = At(Interleave.CANCEL_WON)
        val table = InFlightTable(1, at)
        val op = Calls()
        val seq = table.queued(op)
        table.offline(Nanos(0), table.ready())
        val next = Calls()
        at.race = {
            table.drain(Nanos(0))
            assertEquals(true, table.queued(next) >= 0, "the place is another's already")
        }
        assertEquals(QueuedCancel.Cancelled, table.cancelQueued(seq, wakes))
        table.offline(Nanos(0), table.ready())
        table.drain(Nanos(0))
        assertEquals("asked;cancelled;", op.log.toString())
        assertEquals("asked;run;", next.log.toString(), "a late word about the slot does nothing to its next owner")
        assertEquals(1, op.releases)
        assertEquals(1, table.inFlight)
    }

    @Test
    fun aCancelWhileTheOpIsAskedIsCarriedOutWhenItAnswered() {
        val table = InFlightTable(1, Interleave.None)
        val op = Calls()
        val seq = table.queued(op)
        op.whileAsked = {
            assertEquals(QueuedCancel.Cancelled, table.cancelQueued(seq, wakes))
            assertEquals(Settle.AlreadySettled, table.settle(seq, OpResult(1)), "the cancel is the one answer")
            assertEquals(0, op.releases, "the op is still being asked")
        }
        table.offline(Nanos(0), table.ready())
        assertEquals("asked;cancelled;", op.log.toString())
        assertEquals(1, op.releases)
        assertEquals(0, table.inFlight)
    }

    @Test
    fun aCancelAgainstTheEndIsDecidedOnceEachWay() {
        val at = At(Interleave.CANCEL_READ)
        val swept = InFlightTable(1, at)
        val first = Calls()
        val seq = swept.queued(first)
        at.race = { swept.sweep(end, Nanos(0)) }
        assertEquals(QueuedCancel.LaneWasFaster, swept.cancelQueued(seq, wakes))
        assertEquals("ended $end;", first.log.toString())
        assertEquals(1, first.releases)

        val sealing = At(Interleave.SWEEP_SEALED)
        val table = InFlightTable(1, sealing)
        val second = Calls()
        val other = table.queued(second)
        sealing.race = { assertEquals(QueuedCancel.Cancelled, table.cancelQueued(other, wakes)) }
        table.sweep(end, Nanos(0))
        assertEquals("cancelled;", second.log.toString(), "its removal is still told")
        assertEquals(1, second.releases)
        assertEquals(0, table.inFlight)
    }

    @Test
    fun cancelledPlacesAreUsedAgainForEverWithoutALink() {
        val table = InFlightTable(2, Interleave.None)
        val stays = Calls()
        table.queued(stays)
        repeat(3 * table.size) {
            val op = Calls()
            val seq = table.queued(op)
            assertEquals(QueuedCancel.Cancelled, table.cancelQueued(seq, wakes))
            table.offline(Nanos(0), table.ready())
            assertEquals("cancelled;", op.log.toString())
        }
        assertEquals(1, table.inFlight)
        table.drain(Nanos(0))
        assertEquals("asked;run;", stays.log.toString())
    }

    @Test
    fun aPlaceCancelledBeforeItWasSubmittedIsFreeAtOnce() {
        val table = InFlightTable(1, Interleave.None)
        val op = Calls()
        val seq = table.reserve(op)
        assertEquals(QueuedCancel.Cancelled, table.cancelQueued(seq, wakes))
        assertEquals(Submit.Gone, table.submit(seq, wakes))
        assertEquals(1, op.releases)
        assertEquals(0, table.inFlight)
    }

    @Test
    fun onlyAnOpThatRanOrIsAskedBeginsAnAppend() {
        val table = InFlightTable(1, Interleave.None)
        val op = Calls()
        val seq = table.queued(op)
        assertFailsWith<PlaceNotRun> { table.storing(seq) }
        val asked = ArrayList<StorePlace>()
        op.whileAsked = { asked += table.storing(seq) }
        table.offline(Nanos(0), table.ready())
        table.drain(Nanos(0))
        val second = table.storing(seq)
        assertEquals(Settle.Superseded, table.stored(asked.single(), Settlement.Done, wakes), "one append at a time")
        assertEquals(Settle.Settled, table.stored(second, Settlement.Done, wakes))
        assertEquals(Settle.AlreadySettled, table.stored(second, Settlement.Done, wakes))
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
