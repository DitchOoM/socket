package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Mark
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The inlet and outlet paths allocate nothing in steady state: bytes offered and read forward, pieces kept and
 * released, acks written into lent room and cut, the answers passed back as values. Driven through the harness with
 * the sample machine, whole and split mid-header and mid-body. Each round is measured on its own and the smallest must
 * be 0 B: a per-turn allocation shows in every round, a JIT compile request's one-off string resolution in one.
 */
class InletOutletAllocationTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    private object Released : LengthPrefixedEvents {
        var bytes = 0L

        override fun piece(
            kept: ByteSegments,
            mark: Mark,
        ) {
            bytes += kept.size.inWholeBytes
            kept.close()
        }

        override fun ended(end: Failure) {}
    }

    private val h = MachineHarness(LengthPrefixedMachine(LIMIT, IDLE.inWholeNanoseconds, Released))
    private val input = frames(3, 0, 1, 7, 40, 2)
    private val size = input.limit()

    private fun turn(split: Int) {
        input.setLimit(split)
        input.position(0)
        h.feed(input)
        input.setLimit(size)
        input.position(split)
        h.feed(input)
        h.room(Int.MAX_VALUE)
        h.discardOutput()
    }

    private fun round() {
        repeat(ROUND_TURNS) { turn(SPLITS[it % SPLITS.size]) }
    }

    @Test
    fun theSteadyStatePathAllocatesNothing() {
        h.room(Int.MAX_VALUE)
        repeat(WARM_UP) { round() }
        val id = Thread.currentThread().threadId()
        val perRound =
            LongArray(ROUNDS) {
                val before = threads.getThreadAllocatedBytes(id)
                round()
                threads.getThreadAllocatedBytes(id) - before
            }
        assertEquals(0L, perRound.min(), "bytes per round of $ROUND_TURNS turns (${ROUND_TURNS * 6} frames): ${perRound.toList()}")
        h.assertNothingKept()
    }

    private companion object {
        const val WARM_UP = 200
        const val ROUNDS = 8
        const val ROUND_TURNS = 1_000

        // Whole (at the end), mid-header, mid-body, on a boundary.
        val SPLITS = intArrayOf(65, 1, 3, 5, 30)
    }
}
