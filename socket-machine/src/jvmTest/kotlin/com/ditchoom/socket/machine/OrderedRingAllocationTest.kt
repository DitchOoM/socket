package com.ditchoom.socket.machine

import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Reserve, settle (in order, reversed, and through [settleAfter]) and retire allocate nothing. Each round is measured
 * on its own and the smallest must be 0 B: a per-operation allocation shows in every round, a JIT compile request's
 * one-off string resolution in one.
 */
class OrderedRingAllocationTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    private val ring = OrderedRing(64, Wake)
    private val seqs = LongArray(64)
    private var sink = 0L

    private object Wake : LaneWake {
        var count = 0L

        override fun wake() {
            count++
        }
    }

    private fun batch(reversed: Boolean) {
        for (k in 0 until 64) seqs[k] = ring.reserve(k.toLong(), Nanos(k.toLong()), { -1L }) { it.raw }
        for (k in 0 until 64) {
            val seq = Seq(seqs[if (reversed) 63 - k else k])
            if (k % 3 == 0) ring.settleAfter(seq) { sink += 1 } else ring.settle(seq, Settlement.Done)
        }
        sink += ring.retire { payload, how -> sink += payload + how.ordinal }
    }

    private fun round() {
        repeat(ROUND_BATCHES) { batch(reversed = it % 2 == 1) }
    }

    @Test
    fun theSteadyStatePathAllocatesNothing() {
        repeat(WARM_UP) { round() }
        val id = Thread.currentThread().id
        val perRound =
            LongArray(ROUNDS) {
                val before = threads.getThreadAllocatedBytes(id)
                round()
                threads.getThreadAllocatedBytes(id) - before
            }
        assertEquals(0L, perRound.min(), "bytes per round of ${ROUND_BATCHES * 64} messages: ${perRound.toList()}")
    }

    private companion object {
        const val WARM_UP = 2_000
        const val ROUNDS = 8
        const val ROUND_BATCHES = 1_000
    }
}
