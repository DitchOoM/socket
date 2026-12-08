package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.buffer.managed
import com.ditchoom.socket.quic.Bytes
import com.ditchoom.socket.quic.Gone
import com.ditchoom.socket.quic.QuicAppErrorCode
import com.ditchoom.socket.quic.QuicStreamId
import com.ditchoom.socket.quic.core.stream.WriteEnd
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The streams of one connection under a process total the test fills: until it is half full a stream queues what it
 * always did; past that the connection is held to a limit that falls with the fill, and a stream with nothing queued
 * waits in line. The test plays the loop and quiche, which keeps pace: it charges what the senders queued, as the loop
 * does when it enters.
 */
class SendBudgetTests {
    private val capacity = 100L * 1024 * 1024
    private val total = SendTotal { capacity }
    private val budget = SendBudget(total)
    private val pool = CountedPool()
    private val host = TestOutboxHost(pool = EdgePool(pool.pool, IdleBuffers()), budget = budget)
    private val streams = ArrayList<StreamOutbox>()

    private fun stream(): StreamOutbox = StreamOutbox(host, QuicStreamId(4L * streams.size), SenderGate()).also { streams += it }

    @AfterTest
    fun letGo() {
        streams.forEach { it.letGo() }
        othersHold(0)
        assertEquals(0, budget.used(), "every byte the streams queued is uncounted once they let go")
        assertEquals(0, budget.claimed(), "and every byte claimed from the total is released")
        assertEquals(0L, total.claimed())
    }

    /** Other connections hold [percent] of the total. */
    private fun othersHold(percent: Int) {
        total.release(total.claimed())
        total.claim(capacity * percent / 100)
    }

    private fun queue(
        outbox: StreamOutbox,
        length: Int,
        end: WriteEnd = WriteEnd.More,
    ): Queued = outbox.queue(BufferFactory.managed().wrap(ByteArray(length)), 0, end)

    /** The loop enters the stream, which charges what its sender queued, and takes up to [most] bytes. */
    private fun loop(
        outbox: StreamOutbox,
        most: Int = 0,
    ): Int {
        if (outbox.loopEnters() == GateEntry.Closed) return 0
        val took = minOf(outbox.headPiece(), most)
        if (took > 0) outbox.handed(took)
        outbox.headPiece()
        outbox.loopLeaves()
        return took
    }

    @Test
    fun belowHalfFullAStreamQueuesWhatItAlwaysDid() {
        othersHold(49)
        val each = List(4) { stream() }
        each.forEach {
            assertSame(Queued.All, queue(it, OUTBOX_CAPACITY))
            loop(it)
        }
        assertEquals(4 * OUTBOX_CAPACITY, budget.used())
        assertEquals(OUTBOX_CAPACITY, budget.streamLimit(), "no tightening")
        each.forEach { assertSame(Queued.Part, queue(it, 1), "a stream's own bound is the only one") }
        assertEquals(4 * OUTBOX_CAPACITY, budget.claimed(), "claimed from the total in steps")
    }

    @Test
    fun pastHalfFullTheConnectionIsHeldToALimitThatFallsWithTheFill() {
        val limits = ArrayList<Int>()
        for (percent in listOf(55, 70, 85, 100, 120)) {
            othersHold(percent)
            val s = stream()
            queue(s, 20_000)
            loop(s)
            limits += budget.streamLimit()
        }
        assertTrue(limits.zipWithNext().all { (a, b) -> b <= a }, "a stream's share never grows as the total fills: $limits")
        assertTrue(limits.first() > limits.last(), "and it falls: $limits")
        assertTrue(limits.last() <= SEND_MINIMUM)
        println("[send budget] a connection's stream share at 55/70/85/100/120 % full: $limits")
    }

    @Test
    fun theConnectionsWithTheMostQueuedAreCutFirst() {
        othersHold(60)
        val busy = stream()
        queue(busy, OUTBOX_CAPACITY)
        loop(busy)
        val quiet = SendBudget(total)
        val host2 = TestOutboxHost(pool = EdgePool(pool.pool, IdleBuffers()), budget = quiet)
        val other = StreamOutbox(host2, QuicStreamId(0), SenderGate())
        try {
            assertSame(Queued.All, other.queue(BufferFactory.managed().wrap(ByteArray(8_000)), 0, WriteEnd.More))
            other.loopEnters()
            other.loopLeaves()
            assertEquals(OUTBOX_CAPACITY, quiet.streamLimit(), "a connection with little queued is not held back")
        } finally {
            other.letGo()
        }
    }

    @Test
    fun aFullTotalLeavesAConnectionItsMinimumAndNotAMinimumAStream() {
        othersHold(100)
        var queued = 0
        for (i in 0 until 1000) {
            val s = stream()
            queue(s, 8 * 1024)
            loop(s)
        }
        queued = budget.used()
        println(
            "[send budget] 1000 stuck streams on one connection, the total full: $queued B queued (minimum $SEND_MINIMUM, a stream may start with $NEWCOMER)",
        )
        assertTrue(
            queued <= SEND_MINIMUM + 8 * 1024,
            "the connection holds its minimum and the one send that crossed it, not a minimum a stream: $queued",
        )
    }

    @Test
    fun aStreamThatMayNotStartWaitsInLineAndIsWokenWhenBytesLeave() {
        othersHold(100)
        val stuck = List(40) { stream() }
        stuck.forEach {
            queue(it, 1_000)
            loop(it)
        }
        val waiting = stream()
        assertSame(Queued.Part, queue(waiting, 100), "no headroom: the newcomer takes nothing")
        assertSame(OutboxReadiness.NotYet, waiting.ready(OutboxWants.Room))
        assertEquals(0, waiting.queued())
        var asked = false
        assertEquals(SenderClaim.Taken, waiting.gate.claim())
        val wait: suspend () -> Unit = { waiting.awaitRoom(WritePolicy.UntilClosed).let { } }
        wait.startCoroutine(Continuation(EmptyCoroutineContext) { asked = true })
        assertTrue(!asked)
        // The others' bytes leave: the loop looks, and the newcomer is woken.
        stuck.forEach { loop(it, 1_000) }
        assertIs<OutboxReadiness.Now>(waiting.ready(OutboxWants.Room))
        assertTrue(asked, "the line woke the stream")
    }

    @Test
    fun everyEndOfAStreamUncountsExactlyWhatItHeld() {
        val ends =
            listOf<Pair<String, (StreamOutbox) -> Unit>>(
                "reset" to { it.resetHere() },
                "stopped" to { it.over(Gone.PeerStopped(QuicAppErrorCode(1))) },
                "let go" to { it.letGo() },
            )
        for ((name, end) in ends) {
            val s = stream()
            queue(s, 10_000)
            loop(s, 4_000)
            assertEquals(6_000, budget.used(), name)
            end(s)
            end(s)
            s.letGo()
            assertEquals(0, budget.used(), name)
        }
    }

    @Test
    fun aResetWhileTheLoopIsInsideUncountsOnceItLeft() {
        val s = stream()
        queue(s, 10_000)
        s.loopEnters()
        assertTrue(s.headPiece() > 0)
        s.resetHere()
        s.handed(4_000)
        assertEquals(6_000, budget.used())
        s.loopLeaves()
        assertEquals(0, budget.used())
    }

    @Test
    fun aValueIsTakenWholeWhileThereIsRoom() {
        val s = stream()
        assertSame(Queued.All, s.place(BufferFactory.managed().wrap(ByteArray(10_000)), Bytes, WriteEnd.More))
        assertEquals(10_000, s.queued())
    }

    @Test
    fun tenThousandStuckConnectionsHoldTheirMinimumEach() {
        val capacityTotal = SendTotal { capacity }
        val connections = List(10_000) { SendBudget(capacityTotal) }
        // Filled past full, as 10,000 connections of 16 KiB would: every one is held at its minimum.
        capacityTotal.claim(capacity)
        var held = 0L
        for (c in connections) {
            c.charged(SEND_MINIMUM + NEWCOMER, fresh = true)
            held += c.used()
        }
        println("[send budget] 10,000 stuck connections, the total full: $held B queued, ${held / connections.size} B a connection")
        assertTrue(held <= connections.size.toLong() * (SEND_MINIMUM + NEWCOMER))
        connections.forEach { it.took(SEND_MINIMUM + NEWCOMER, drained = true) }
        assertEquals(capacity, capacityTotal.claimed(), "what the connections claimed went back")
    }
}
