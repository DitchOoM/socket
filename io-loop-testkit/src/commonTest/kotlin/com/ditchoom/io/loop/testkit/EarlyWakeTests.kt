package com.ditchoom.io.loop.testkit

import com.ditchoom.io.loop.AfterPass
import com.ditchoom.io.loop.DeadlineFired
import com.ditchoom.io.loop.InboxItem
import com.ditchoom.io.loop.LoopPass
import com.ditchoom.io.loop.LoopPort
import com.ditchoom.io.loop.LoopTime
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.NextDue
import com.ditchoom.io.loop.PollingDriver
import com.ditchoom.io.loop.PortWork
import com.ditchoom.io.loop.ReadyTokens
import com.ditchoom.io.loop.SkippedSleep
import kotlinx.coroutines.Runnable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A poller may end a timed wait before its deadline (Windows ends `Selector.select(20)` up to a timer tick early) and still say
 * [com.ditchoom.io.loop.WakeCause.Deadline]: the promise that no deadline runs before its time is the loop's, kept by comparing each
 * deadline with the loop's own clock. Here the clock is held and the poller ends every wait [SHORT] early, so no real time passes and no
 * machine can break it. Red when a pass runs a deadline because the wait ended.
 */
class EarlyWakeTests {
    private var clock = 0L
    private val time = LoopTime { Nanos(clock) }
    private val poller = EarlyWakePoller({ clock }, { clock = it }, SHORT)
    private val port = LoopPort(poller, {}, Kind)
    private val ready = ReadyTokens(4)

    private class Task : InboxItem<Task>() {
        override fun self(): Task = this
    }

    private object End

    private object Kind : PortWork<Task, End> {
        override fun run(
            work: Task,
            port: LoopPort<Task, End>,
        ) = Unit

        override fun gone(
            work: Task,
            end: End,
        ) = Unit
    }

    /** The reference loop's pass, without its thread: runs what is due, and ends once [done]. */
    private inner class Pass(
        private val done: () -> Boolean,
    ) : LoopPass {
        override fun pass(now: Nanos): NextDue {
            port.fireDue(now)
            port.runWork()
            port.endPass()
            return port.nextDue(now)
        }

        override fun passed(
            began: Nanos,
            ended: Nanos,
        ): AfterPass = if (done()) AfterPass.End else AfterPass.Wait

        override fun skipped(): SkippedSleep = SkippedSleep.Pass

        override fun failed(failure: Throwable) = throw failure
    }

    @Test
    fun aDeadlineRunsAfterTheRestOfAWaitThatEndedEarlyNotAtTheWakeThatSaidItWasDue() {
        var firedAt = NOT_FIRED
        clock = 1_000L
        port.arm(Nanos(DUE), Runnable { firedAt = clock })
        PollingDriver(poller, port, time, ready).drive(Pass { firedAt != NOT_FIRED })
        assertEquals(DUE, firedAt, "it ran when the clock reached it, not when the first wait said Deadline")
        assertEquals(listOf(true, false), poller.ends.map { it.early }, "the first wait ended early, the loop waited out the rest")
        assertEquals(DUE - SHORT, poller.ends.first().clockAtEnd)
    }

    @Test
    fun aRearmableDeadlineRunsAfterTheRestOfAWaitThatEndedEarlyToo() {
        var firedAt = NOT_FIRED
        val deadline = port.rearmable(DeadlineFired { firedAt = clock })
        clock = 1_000L
        port.arm(deadline, Nanos(DUE))
        PollingDriver(poller, port, time, ready).drive(Pass { firedAt != NOT_FIRED })
        assertEquals(DUE, firedAt)
        assertEquals(listOf(true, false), poller.ends.map { it.early })
    }

    @Test
    fun anEarlierDeadlineRunsAtItsTimeAndALaterOneOnlyAtItsOwnAfterAnEarlyWake() {
        val fired = ArrayList<Pair<Long, Long>>()
        clock = 1_000L
        port.arm(Nanos(DUE + 5 * SHORT), Runnable { fired += (DUE + 5 * SHORT) to clock })
        port.arm(Nanos(DUE), Runnable { fired += DUE to clock })
        PollingDriver(poller, port, time, ready).drive(Pass { fired.size == 2 })
        assertEquals(listOf(DUE to DUE, (DUE + 5 * SHORT) to (DUE + 5 * SHORT)), fired)
        assertTrue(poller.ends.any { it.early }, "the poller did end a wait early")
    }

    private companion object {
        /** How much earlier than its deadline each wait ends: a timer tick is some milliseconds. */
        const val SHORT = 600_000L
        const val DUE = 20_000_000L
        const val NOT_FIRED = -1L
    }
}
