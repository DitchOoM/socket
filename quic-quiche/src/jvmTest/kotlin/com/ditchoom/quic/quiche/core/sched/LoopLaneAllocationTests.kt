package com.ditchoom.quic.quiche.core.sched

import com.ditchoom.quic.quiche.core.testing.StillClock
import com.ditchoom.testshared.AllocationWindows
import kotlinx.coroutines.Runnable
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/** A step its loop resumes on a lane that loop runs, and a step such a step resumes, allocate nothing. JVM: it reads the thread's allocation counter. */
class LoopLaneAllocationTests {
    @Test
    fun aStepDispatchedOnItsLoopsThreadAllocatesNothing() {
        val loop = LoopHandlers(Runnable { }, "allocation", 1.seconds, clock = StillClock)
        val lanes = List(LANES) { loop.lane(LaneName("c$it"), ::testContained) }
        var ran = 0L
        val second = Runnable { ran++ }
        val firsts =
            lanes.map { lane ->
                Runnable {
                    ran++
                    lane.dispatch(EmptyCoroutineContext, second)
                }
            }

        fun pass() {
            loop.outbox.begin()
            for (i in lanes.indices) repeat(STEPS) { lanes[i].dispatch(EmptyCoroutineContext, firsts[i]) }
            loop.outbox.end()
            while (loop.pool(::testContained).hasWork()) {
                loop.outbox.begin()
                loop.outbox.end()
            }
        }
        repeat(WARM_UP) { pass() }
        ran = 0
        val rounds = AllocationWindows.roundsOn(longArrayOf(Thread.currentThread().id), ROUNDS) { repeat(PASSES) { pass() } }
        assertEquals(2L * ROUNDS * PASSES * LANES * STEPS, ran, "every step ran")
        // The least of the rounds: a compile request allocates 64 B on the thread that makes it.
        assertEquals(0L, rounds.smallest(0), "bytes per round: ${rounds.all(0)}")
    }

    private companion object {
        const val LANES = 8
        const val STEPS = 10
        const val WARM_UP = 5_000
        const val PASSES = 1_000
        const val ROUNDS = 8
    }
}
