package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.sched.NextPass
import com.ditchoom.testshared.AllocationWindows
import kotlinx.coroutines.Runnable
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * What a lane itself allocates while its connection goes from pass to pass: nothing, neither for a step that asks for the next pass,
 * as a write of more than a pass gives does at each of them, nor for steps left by a pass whose time is spent.
 */
class InsideLaneAllocationTests {
    private val waiting = ArrayDeque<ConnWork>(4)
    private var passes = 0L
    private var clock = 0L
    private val lane =
        InsideLane(
            object : LaneHost {
                override fun handToLoop(work: LaneWork) = waiting.addLast(work)

                override fun inNextPass(work: LaneWork) = NextPass { waiting.addLast(work) }

                override fun pass(): Long = passes

                override fun place(): StepPlace = StepPlace.Inside

                override fun afterEnd(steps: Runnable) = error("the connection lives")

                override fun stepsTook(nanos: Long) = Unit

                override fun nowNanos(): Long = clock

                override val turnNanos: Long get() = 50
            },
        )

    @Test
    fun aStepThatGoesOnInEachPassAllocatesNothing() {
        lateinit var step: Runnable
        var ran = 0
        step =
            Runnable {
                ran++
                lane.nextPass(step)
            }
        lane.turn { lane.nextPass(step) }
        exactlyNothing { ran }
    }

    @Test
    fun stepsLeftByASpentPassAllocateNothing() {
        lateinit var step: Runnable
        var ran = 0
        step =
            Runnable {
                ran++
                clock += 50
                lane.dispatch(EmptyCoroutineContext, step)
            }
        lane.turn { lane.dispatch(EmptyCoroutineContext, step) }
        exactlyNothing { ran }
    }

    private inline fun exactlyNothing(ran: () -> Int) {
        repeat(WARM_UP) { pass() }
        val before = ran()
        val least = AllocationWindows.smallestOf(ROUNDS) { repeat(PASSES) { pass() } }
        assertEquals(ROUNDS * PASSES, ran() - before, "one step a pass")
        assertEquals(0L, least, "bytes allocated in $PASSES passes")
    }

    private fun pass() {
        passes++
        (waiting.removeFirst() as LaneWork).inTurn()
    }

    private companion object {
        const val WARM_UP = 20_000
        const val PASSES = 10_000
        const val ROUNDS = 5
    }
}
