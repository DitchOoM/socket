package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.stream.SendBook
import com.ditchoom.quic.quiche.core.stream.WriteEnd
import com.ditchoom.quic.quiche.core.testing.FixtureGiveBack
import com.ditchoom.quic.quiche.core.testing.HandClock
import com.ditchoom.testkit.flight.recordedTest
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The orders that lost a finish, or refused a reply for the send that caused it, made by hand: a thread that is between
 * its queueing and giving the sender back, and a loop that answers inside the hand-off. No wait, no repeat.
 */
class FinishOwedTests {
    private class Host : OutboxHost {
        override val sentInline = InlineRun()
        override val bufferFactory = com.ditchoom.buffer.pool.BufferPool.io
        val handed = ArrayList<ConnWork>()

        /** What the loop's reply finds when it runs inside the hand-off: the sender, if free, is taken and given back at once. */
        var replyFound: SenderClaim? = null
        var gate: SenderGate? = null

        override val book = SendBook()

        override fun closePoint(): ClosePoint = ClosePoint.Before

        override fun end(): EdgeEnd = EdgeEnd.Open

        override fun handToLoop(work: ConnWork) {
            handed += work
            val g = gate ?: return
            replyFound = g.claim().also { if (it == SenderClaim.Taken) g.release() }
        }
    }

    private object Ten : Encoder<Unit> {
        override fun encode(
            buffer: WriteBuffer,
            value: Unit,
            context: EncodeContext,
        ) {
            repeat(10) { buffer.writeByte(it.toByte()) }
        }
    }

    private class Rig {
        val host = Host()
        val gate = SenderGate(HandClock().clocks())
        val outbox = StreamOutbox(host, QuicStreamId(0), gate).also { host.gate = gate }

        init {
            // The outbox took pooled chunks for what was placed: the test lets it go, as the stream's end does.
            FixtureGiveBack.register { outbox.letGo() }
        }

        fun finishAsked() = outbox.stateNow() is OutboxState.FinishAsked
    }

    @Test
    fun aFinishOwedWhileTheSenderIsHeldGoesWhenItIsGivenBack() {
        val rig = Rig()
        assertEquals(SenderClaim.Taken, rig.gate.claim())
        rig.outbox.finishOwed()
        assertFalse(rig.finishAsked(), "asked while another call holds the sender")
        rig.gate.release()
        assertTrue(rig.finishAsked(), "the finish owed after the peer's end was lost")
        assertSame(OutboxSender.Free, rig.gate.now(), "the sender was not given back after the finish")
        assertTrue(rig.host.handed.any { it is OutboxFeed }, "the finish was not handed to the loop")
    }

    @Test
    fun aFinishOwedGoesAfterTheCallsAlreadyInLineAndWhileAWaiterHoldsTheSenderItWaits() =
        recordedTest {
            val rig = Rig()
            assertEquals(SenderClaim.Taken, rig.gate.claim())
            val turn = async(start = CoroutineStart.UNDISPATCHED) { rig.gate.awaitTurn(com.ditchoom.io.Deadline.UntilClosed) }
            assertFalse(turn.isCompleted)
            rig.outbox.finishOwed()
            rig.gate.release()
            // The call that was in line first holds the sender now: the finish is behind it.
            assertTrue(turn.await())
            assertFalse(rig.finishAsked(), "the finish jumped the line")
            assertSame(OutboxSender.Sending, rig.gate.now())
            rig.gate.release()
            assertTrue(rig.finishAsked(), "the finish was lost behind the call in line")
            assertSame(OutboxSender.Free, rig.gate.now())
        }

    @Test
    fun aFinishOwedOnAFreeSenderIsAskedAtOnce() {
        val rig = Rig()
        rig.outbox.finishOwed()
        assertTrue(rig.finishAsked())
        assertSame(OutboxSender.Free, rig.gate.now())
    }

    @Test
    fun theLoopIsHandedAQueueingOnlyAfterTheSenderIsGivenBack() {
        val rig = Rig()
        assertEquals(SenderClaim.Taken, rig.gate.claim())
        val placed = rig.outbox.sendingNow({ it }) { rig.outbox.place(Unit, Ten, WriteEnd.More) }
        assertSame(Queued.All, placed)
        assertTrue(rig.host.handed.any { it is OutboxFeed }, "the queueing was never handed to the loop")
        // A reply the loop made inside the hand-off found the sender free.
        assertEquals(SenderClaim.Taken, rig.host.replyFound, "the loop was handed the feed while the send still held the sender")
        assertIs<OutboxSender.Free>(rig.gate.now())
    }

    @Test
    fun aSendThatHoldsTheSenderAfterItsQueueingStillHandsTheLoopTheFeedOnce() {
        val rig = Rig()
        assertEquals(SenderClaim.Taken, rig.gate.claim())
        rig.outbox.sendingNow({ it }) { rig.outbox.place(Unit, Ten, WriteEnd.More) }
        assertEquals(1, rig.host.handed.count { it is OutboxFeed })
        // The next send, queued while the feed is still scheduled, hands nothing again and loses no wake.
        assertEquals(SenderClaim.Taken, rig.gate.claim())
        rig.outbox.sendingNow({ it }) { rig.outbox.place(Unit, Ten, WriteEnd.More) }
        assertEquals(1, rig.host.handed.count { it is OutboxFeed })
    }
}
