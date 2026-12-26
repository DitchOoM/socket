package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.Deadline
import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.Gone
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.StreamRoom
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.stream.SendBook
import com.ditchoom.quic.quiche.core.testing.HandClock
import com.ditchoom.testkit.flight.recordedTest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

/**
 * A sending call that waits for our FIN to be taken, with a bound, is answered by exactly one of the loop (the FIN taken, or
 * the direction over), the deadline the loop armed for it, and the cancellation of its caller's job; and the deadline is
 * let go whichever answered. Each order is made by hand, the loop played by the test: no wait, no repeat.
 */
class FinishWaitTests {
    /** A connection as the send queue sees it, with every deadline lent and given back counted. */
    private class Host : OutboxHost {
        override val sentInline = InlineRun()
        override val bufferFactory: BufferFactory = leakedMemory()
        val handed = ArrayList<ConnWork>()
        var armed = ArrayList<Duration>()
        var released = 0

        override val book = SendBook()

        override fun closePoint(): ClosePoint = ClosePoint.Before

        override fun end(): EdgeEnd = EdgeEnd.Open

        override fun handToLoop(work: ConnWork) {
            handed += work
        }

        override fun letWaitGo(lease: Lease): Lease {
            released++
            return Lease.None
        }

        override fun letWaitAbandon(lease: Lease): Lease = letWaitGo(lease)
    }

    private class Rig {
        val host = Host()
        val gate = SenderGate(HandClock().clocks())
        val outbox = StreamOutbox(host, QuicStreamId(0), gate)
        val feed: OutboxFeed get() = host.handed.filterIsInstance<OutboxFeed>().first()

        init {
            assertSame(Queued.All, outbox.finishAsked())
            assertEquals(SenderClaim.Taken, gate.claim())
        }

        /** The loop runs the feed: it arms the deadline of the wait that parked, and lets go that of one that left. */
        fun loopRuns() {
            outbox.fed()
            feed.reconcile { bound -> Lease.None.also { host.armed += bound } }
        }

        /** The loop, in its run, hands quiche our FIN. */
        fun loopTakesFin() {
            assertEquals(GateEntry.In, outbox.loopEnters())
            outbox.finTaken()
            outbox.loopLeaves()
            loopRuns()
        }

        fun waitingNow(): OutboxSender.Waiting = assertIs<OutboxSender.Waiting>(gate.now(), "the sender parks on the gate")
    }

    private fun TestScope.finishWait(
        rig: Rig,
        bound: Deadline = Deadline.Within(1.hours),
    ): Deferred<StreamRoom> = async(start = CoroutineStart.UNDISPATCHED) { rig.outbox.awaitFinTaken(bound) }

    @Test
    fun theLoopTakingTheFinFirstAnswersTheWaitOnceAndLetsTheDeadlineGoAndALaterExpiryDoesNothing() =
        recordedTest {
            val rig = Rig()
            val wait = finishWait(rig)
            val waiting = rig.waitingNow()
            rig.loopRuns()
            assertEquals(listOf(1.hours), rig.host.armed, "the loop did not arm the wait's deadline")
            rig.loopTakesFin()
            assertSame<StreamRoom>(StreamRoom.Room, wait.await())
            assertEquals(1, rig.host.released, "the deadline was not let go")
            assertSame(OutboxSender.Sending, rig.gate.now())
            // The deadline that fell due as the FIN was taken is late.
            rig.feed.expired()
            rig.gate.expired(waiting)
            rig.gate.cancelledAt(rig.outbox, waiting.epoch)
            assertEquals(1, rig.host.released)
            assertSame(OutboxSender.Sending, rig.gate.now())
        }

    @Test
    fun theDeadlinePassingFirstAnswersDeadlinePassedOnceAndALaterFinTakenTouchesNothing() =
        recordedTest {
            val rig = Rig()
            val wait = finishWait(rig)
            rig.waitingNow()
            rig.loopRuns()
            rig.feed.expired()
            assertSame<StreamRoom>(StreamRoom.DeadlinePassed, wait.await())
            assertEquals(1, rig.host.released, "the deadline that fired was not let go")
            assertSame(OutboxSender.Sending, rig.gate.now())
            rig.loopTakesFin()
            assertEquals(1, rig.host.released, "a FIN taken after the deadline let go a deadline again")
            assertSame(OutboxSender.Sending, rig.gate.now())
            assertEquals(1, rig.host.armed.size)
        }

    @Test
    fun theCallersJobCancelledFirstCancelsTheWaitOnceAndTheLoopLetsTheDeadlineGo() =
        recordedTest {
            val rig = Rig()
            val wait = finishWait(rig)
            val waiting = rig.waitingNow()
            rig.loopRuns()
            val before = rig.host.handed.size
            wait.cancel()
            assertFailsWith<CancellationException> { wait.await() }
            assertSame(OutboxSender.Sending, rig.gate.now(), "the cancelled wait stayed on the gate")
            assertEquals(before + 1, rig.host.handed.size, "the loop was not told the wait left")
            rig.loopRuns()
            assertEquals(1, rig.host.released)
            // An answer and an expiry after the cancellation are late.
            rig.loopTakesFin()
            rig.gate.expired(waiting)
            assertEquals(1, rig.host.released)
            assertSame(OutboxSender.Sending, rig.gate.now())
        }

    @Test
    fun aCallerCancelledBeforeItsWaitIsPublishedIsCancelledOutOfItAndLeavesNothingOnTheGate() =
        recordedTest {
            val rig = Rig()
            val wait =
                async(start = CoroutineStart.UNDISPATCHED) {
                    currentCoroutineContext().cancel()
                    assertFalse(currentCoroutineContext().isActive)
                    rig.outbox.awaitFinTaken(Deadline.Within(1.hours))
                }
            runCurrent()
            assertFailsWith<CancellationException> { wait.await() }
            assertSame(OutboxSender.Sending, rig.gate.now())
        }

    @Test
    fun theConnectionEndingAnswersTheWaitWithItsEndAndLetsTheDeadlineGo() =
        recordedTest {
            val rig = Rig()
            val wait = finishWait(rig)
            rig.waitingNow()
            rig.loopRuns()
            rig.feed.connectionEnded(ConnEnd.Released)
            val answer = wait.await()
            assertIs<Gone.ConnectionEnded>(answer)
            assertEquals(1, rig.host.released)
            assertSame(OutboxSender.Sending, rig.gate.now())
        }

    @Test
    fun aLateAnswerOfAnEarlierWaitNeverTouchesTheNextWait() =
        recordedTest {
            val rig = Rig()
            val first = finishWait(rig)
            val earlier = rig.waitingNow()
            rig.loopRuns()
            rig.feed.expired()
            assertSame<StreamRoom>(StreamRoom.DeadlinePassed, first.await())
            val second = finishWait(rig)
            val later = rig.waitingNow()
            assertTrue(earlier !== later)
            // Everything that was owed the first wait arrives now, one after another.
            rig.gate.expired(earlier)
            rig.gate.cancelledAt(rig.outbox, earlier.epoch)
            rig.feed.expired()
            runCurrent()
            assertFalse(second.isCompleted, "an answer made for the first wait reached the second")
            assertSame(later, rig.gate.now())
            rig.loopRuns()
            rig.loopTakesFin()
            assertSame<StreamRoom>(StreamRoom.Room, second.await())
        }

    @Test
    fun aFinAlreadyTakenAnswersAtOnceWithNothingArmedAndNothingHandedToTheLoop() =
        recordedTest {
            val rig = Rig()
            rig.loopTakesFin()
            val handed = rig.host.handed.size
            assertSame<StreamRoom>(StreamRoom.Room, rig.outbox.awaitFinTaken(Deadline.Within(1.hours)))
            assertEquals(0, rig.host.armed.size)
            assertEquals(handed, rig.host.handed.size)
            assertSame(OutboxSender.Sending, rig.gate.now())
        }

    @Test
    fun aWaitWithNoBoundArmsNoDeadlineAndNeedsNoRunOfTheLoop() =
        recordedTest {
            val rig = Rig()
            // The feed ran for the FIN's ask; the loop owes the wait nothing but its answer.
            rig.outbox.fed()
            val handed = rig.host.handed.size
            val wait = finishWait(rig, Deadline.UntilClosed)
            rig.waitingNow()
            assertEquals(handed, rig.host.handed.size, "an unbounded wait handed the loop a run")
            rig.loopRuns()
            assertEquals(0, rig.host.armed.size)
            rig.loopTakesFin()
            assertSame<StreamRoom>(StreamRoom.Room, wait.await())
            assertEquals(0, rig.host.released)
        }

    @Test
    fun aBoundedWaitThatParksAfterTheLastRunHandsTheLoopTheFeedToArmItsDeadline() =
        recordedTest {
            val rig = Rig()
            rig.outbox.fed()
            val handed = rig.host.handed.size
            val wait = finishWait(rig)
            rig.waitingNow()
            assertEquals(handed + 1, rig.host.handed.size, "the loop was not handed a run to arm the deadline")
            rig.loopRuns()
            assertEquals(1, rig.host.armed.size)
            rig.loopTakesFin()
            assertSame<StreamRoom>(StreamRoom.Room, wait.await())
        }
}
