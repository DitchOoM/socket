@file:OptIn(InternalSansIoApi::class)

package com.ditchoom.sansio

import com.ditchoom.outcome.End
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A pass that moved a transfer costs 0 B: with no callback (one check), with a callback (queued on the board, told at the pass's end), and
 * with the callback's own work being a read of the counters. Each round is measured on its own and the smallest must be 0 B. Holds with
 * `-XX:TieredStopAtLevel=1` too (`jvmAllocationC1Test`).
 */
class TransferAllocationTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    private val board = TransferBoard()
    private val plain = board.meter()
    private val watched = board.meter()
    private var sink = 0L

    init {
        watched.progress.onChange { p -> sink += p.sent.inWholeBytes + p.received.inWholeBytes }
    }

    private fun pass() {
        plain.sent(100)
        plain.received(100)
        watched.sent(100)
        watched.received(100)
        board.endPass()
    }

    private fun round() = repeat(ROUND_PASSES) { pass() }

    @Test
    fun aPassThatMovedATransferAllocatesNothingWithOrWithoutACallback() {
        repeat(WARM_UP) { round() }
        val id = Thread.currentThread().id
        val perRound =
            LongArray(ROUNDS) {
                val before = threads.getThreadAllocatedBytes(id)
                round()
                threads.getThreadAllocatedBytes(id) - before
            }
        assertEquals(0L, perRound.min(), "bytes per round of $ROUND_PASSES passes: ${perRound.toList()}")
    }

    @Test
    fun theEndIsToldOnceAndTheCountersStayReadable() {
        val calls = ArrayList<TransferState>()
        val m = board.meter()
        m.progress.onChange { calls += it.state }
        m.sent(5)
        board.endPass()
        m.sent(5)
        m.over(End.WeFinished)
        m.over(End.WeFinished)
        board.endPass()
        board.endPass()
        assertEquals(2, calls.size)
        assertEquals(TransferState.Moving, calls[0])
        assertEquals(10L, m.progress.sent.inWholeBytes)
        assertEquals(TransferCallback.Done, m.progress.callback)
    }

    private companion object {
        const val WARM_UP = 2_000
        const val ROUNDS = 8
        const val ROUND_PASSES = 10_000
    }
}
