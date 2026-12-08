package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.socket.quic.Bytes
import com.ditchoom.socket.quic.Gone
import com.ditchoom.socket.quic.QuicAppErrorCode
import com.ditchoom.socket.quic.QuicStreamId
import com.ditchoom.socket.quic.core.stream.WriteEnd
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The streams of one connection, a budget between them: one that sends and others that are stuck. The test plays the loop and quiche. */
class SendBudgetTests {
    private val budget = SendBudget(most = 2 * OUTBOX_CAPACITY)
    private val pool = CountedPool()
    private val host = TestOutboxHost(pool = EdgePool(pool.pool, IdleBuffers()), budget = budget)
    private val streams = List(4) { StreamOutbox(host, QuicStreamId(4L * it), SenderGate()) }
    private val sender = streams.last()

    @AfterTest
    fun letGo() {
        streams.forEach { it.letGo() }
        assertEquals(0, budget.used(), "every byte the streams queued is uncounted once they let go")
        assertEquals(0, pool.out())
    }

    private fun stickOthers() = streams.take(2).forEach { assertSame(Queued.All, queue(it, OUTBOX_CAPACITY)) }

    private fun queue(
        outbox: StreamOutbox,
        length: Int,
        end: WriteEnd = WriteEnd.More,
    ): Queued = outbox.queue(BufferFactory.managed().wrap(ByteArray(length)), 0, end)

    private fun loopTakes(
        outbox: StreamOutbox,
        most: Int,
    ): Int {
        if (outbox.loopEnters() == GateEntry.Closed) return 0
        val took = minOf(outbox.headPiece(), most)
        if (took > 0) outbox.handed(took)
        outbox.headPiece()
        outbox.loopLeaves()
        return took
    }

    @Test
    fun aSpentBudgetLeavesEveryStreamItsReserveAndNoMore() {
        stickOthers()
        assertSame(Queued.Part, queue(sender, 2 * SEND_RESERVE))
        assertEquals(SEND_RESERVE, sender.queued())
        assertSame(Queued.Part, queue(sender, 1), "past the reserve a send waits")
        assertSame(Queued.Part, sender.place(BufferFactory.managed().wrap(ByteArray(1)), Bytes, WriteEnd.More))
        assertSame(OutboxReadiness.NotYet, sender.ready(OutboxWants.Room))
        assertEquals(budget.used(), streams.sumOf { it.queued() })
    }

    @Test
    fun aStreamGoesOnThroughItsReserveWhileTheOthersStayStuck() {
        stickOthers()
        var sent = 0
        repeat(100) {
            queue(sender, SEND_RESERVE)
            while (true) sent += loopTakes(sender, 1_000).also { if (it == 0) return@repeat }
        }
        assertEquals(100 * SEND_RESERVE, sent)
    }

    @Test
    fun aStreamThatMayNotQueueIsReadyAgainOnceItsOwnBytesLeave() {
        stickOthers()
        queue(sender, 2 * SEND_RESERVE)
        loopTakes(sender, SEND_RESERVE / 2)
        assertSame(OutboxReadiness.NotYet, sender.ready(OutboxWants.Room))
        loopTakes(sender, 1)
        assertIs<OutboxReadiness.Now>(sender.ready(OutboxWants.Room))
        assertTrue(sender.room() > 0, "a sender told of room finds some")
    }

    @Test
    fun aValueIsTakenWholeWhileThereIsRoom() {
        stickOthers()
        assertSame(Queued.All, sender.place(BufferFactory.managed().wrap(ByteArray(10_000)), Bytes, WriteEnd.More))
        assertEquals(10_000, sender.queued())
    }

    @Test
    fun everyEndOfAStreamUncountsExactlyWhatItHeld() {
        val ends =
            listOf<Pair<String, (StreamOutbox) -> Unit>>(
                "reset" to { it.resetHere() },
                "stopped" to { it.over(Gone.PeerStopped(QuicAppErrorCode(1))) },
                "let go" to { it.letGo() },
            )
        for ((name, ends) in ends) {
            val stream = StreamOutbox(host, QuicStreamId(40), SenderGate())
            queue(stream, 10_000)
            loopTakes(stream, 4_000)
            assertEquals(6_000, budget.used(), name)
            ends(stream)
            ends(stream)
            stream.letGo()
            assertEquals(0, budget.used(), name)
        }
    }

    @Test
    fun aResetWhileTheLoopIsInsideUncountsOnceItLeft() {
        queue(sender, 10_000)
        sender.loopEnters()
        assertTrue(sender.headPiece() > 0)
        sender.resetHere()
        sender.handed(4_000)
        assertEquals(6_000, budget.used())
        sender.loopLeaves()
        assertEquals(0, budget.used())
    }

    @Test
    fun aFinishedStreamUncountsAll() {
        queue(sender, 10_000, WriteEnd.Finish)
        loopTakes(sender, 10_000)
        sender.finTaken()
        sender.letGo()
        assertEquals(0, budget.used())
    }
}
