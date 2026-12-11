@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.core.observe.Landed
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/**
 * A parked read's caller is resumed once, by whichever of the loop's answer and its job's cancellation moves the read off
 * the hold first, and its watch is let go when it is. Each order is made by hand: no wait, no repeat.
 */
class ReadWaitCancelTests {
    private fun parked(
        hold: HoldModel,
        need: Int = 4,
    ): HoldModel.ParkedRead {
        hold.holds(need)
        return hold.parks(need).also { assertEquals(true, it.published) }
    }

    @Test
    fun aCancellationBeforeTheAnswerResumesTheCallerCancelledOnceAndTheLaterAnswerIsLate() {
        val hold = HoldModel()
        val read = parked(hold)
        hold.cancelledAt(read.waiting.epoch)
        assertEquals(1, read.caller.resumed.load())
        assertEquals(1, read.caller.cancelled.load(), "the caller was not resumed cancelled")
        assertEquals(1, read.caller.let.load(), "the watch was not let go")
        assertSame(ReadHold.Idle, hold.now())
        assertEquals(1, hold.handedToLoop.load(), "the loop was not told the read withdrew")
        assertSame(Landed.Late, hold.lendsLastTo(read.waiting))
        assertEquals(1, read.caller.resumed.load(), "an answer after the cancellation resumed the caller again")
    }

    @Test
    fun anAnswerBeforeTheCancellationResumesTheCallerWithItsBytesOnceAndTheCancellationLeavesItAlone() {
        val hold = HoldModel()
        val read = parked(hold)
        assertSame(Landed.First, hold.answersWaiting())
        assertEquals(1, read.caller.resumed.load())
        assertEquals(0, read.caller.cancelled.load())
        assertEquals(1, read.caller.let.load(), "the watch was not let go")
        hold.cancelledAt(read.waiting.epoch)
        assertEquals(1, read.caller.resumed.load(), "a cancellation after the answer resumed the caller again")
        assertEquals(1, read.caller.let.load(), "a cancellation after the answer let the watch go again")
        assertSame(ReadHold.Lent, hold.now(), "a cancellation after the answer took the bytes back from the caller's block")
        assertEquals(0, hold.handedToLoop.load())
    }

    @Test
    fun aCallerCancelledAfterTheLendThrowsWithoutItsBlockAndTheNextReadGetsTheSameBytesFirst() {
        val hold = HoldModel()
        val read = parked(hold)
        assertSame(Landed.First, hold.answersWaiting())
        assertEquals(1, read.caller.resumed.load())
        // The job is cancelled after the answer landed: nothing the watch does reaches the read, the caller's take does.
        hold.cancelledAt(read.waiting.epoch)
        assertSame(ReadHold.Lent, hold.now())
        hold.cancelledAfterLend()
        assertSame(ReadHold.Idle, hold.now(), "the bytes lent to the cancelled caller were not given back")
        assertEquals(false, hold.blockOut())
        assertEquals(0, hold.seenCount(), "the cancelled caller's block ran")
        assertEquals(4, hold.kept(), "the bytes lent to the cancelled caller are not all still the stream's")
        val next = hold.parks(4)
        assertEquals(true, next.published)
        assertSame(Landed.First, hold.answersWaiting())
        hold.blockReturns(4)
        assertEquals(4, hold.seenCount(), "the next read did not get the bytes the cancelled one was lent")
        assertEquals(false, hold.sawAByteTwice())
        assertEquals(false, hold.lost())
    }

    @Test
    fun aCancellationOfAnEarlierReadNeverTouchesTheNextOne() {
        val hold = HoldModel()
        val first = parked(hold)
        assertSame(Landed.First, hold.answersWaiting())
        hold.blockReturns(4)
        val second = hold.parks(4)
        assertEquals(true, second.published)
        hold.cancelledAt(first.waiting.epoch)
        assertIs<ReadHold.Waiting>(hold.now())
        assertSame(second.waiting, hold.now())
        assertEquals(0, second.caller.resumed.load(), "the earlier read's cancellation resumed the next read")
        assertEquals(1, first.caller.resumed.load())
    }

    @Test
    fun theConnectionsEndResumesAWaitingReadOnceAndALaterCancellationDoesNothing() {
        val hold = HoldModel()
        val read = parked(hold)
        hold.end()
        assertEquals(1, read.caller.resumed.load())
        assertEquals(0, read.caller.cancelled.load())
        assertEquals(1, read.caller.let.load())
        hold.cancelledAt(read.waiting.epoch)
        assertEquals(1, read.caller.resumed.load(), "a cancellation after the end resumed the caller again")
    }

    @Test
    fun aReadWhoseBufferIsNotTheLoopsIsNotPublished() {
        val hold = HoldModel()
        hold.holds(4)
        hold.stop()
        val read = hold.parks(4)
        assertEquals(false, read.published)
        assertEquals(0, read.caller.resumed.load())
    }
}
