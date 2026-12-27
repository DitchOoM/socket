package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.NextDue
import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.PollerAnswer
import com.ditchoom.io.loop.ReadyTokens
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.io.loop.WakeCause
import com.ditchoom.io.loop.WriteInterest
import com.ditchoom.quic.quiche.core.testing.VirtualClock
import com.ditchoom.quic.quiche.core.testing.loopOver
import kotlinx.coroutines.Runnable
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A system's timer may end a timed wait before its deadline (Windows' selector, a tick early) and the poller still answers
 * [WakeCause.Deadline]. QUIC's loop runs a deadline when its own clock has reached it, not when a wait says so: the clock is the test's,
 * the poller ends each wait [SHORT] early, and no real time passes. Red when a pass runs a deadline because its wait ended.
 */
class LoopEarlyWakeTests {
    @Test
    fun aDeadlineRunsWhenTheClockReachesItAndNotWhenAWaitThatEndedEarlySaysDeadline() {
        val clock = VirtualClock(Nanos(1_000L))
        val poller = EarlyPoller(clock)
        val loop = loopOver(poller, clock)
        var firedAt = -1L
        loop.port.arm(
            Nanos(DUE),
            Runnable {
                firedAt = clock.at.value
                loop.close(Runnable { })
            },
        )
        loop.run()
        assertEquals(DUE, firedAt, "the deadline ran at its time")
        assertEquals(listOf(DUE - SHORT, DUE), poller.endedAt, "the first wait ended early; the loop waited out the rest")
    }

    /** Every timed wait for a deadline ends [SHORT] before it, then at it; the answer is always [WakeCause.Deadline]. */
    private class EarlyPoller(
        private val clock: VirtualClock,
    ) : Poller {
        val endedAt = ArrayList<Long>()

        override fun add(
            socket: SocketRef,
            token: Int,
        ): PollerAnswer = PollerAnswer.Taken

        override fun remove(token: Int) = Unit

        override fun interest(
            token: Int,
            write: WriteInterest,
        ): PollerAnswer = PollerAnswer.Taken

        override fun await(
            until: NextDue,
            ready: ReadyTokens,
            now: Nanos,
        ): WakeCause {
            ready.clear()
            until.fold(
                none = { error("a wait with no deadline would never end") },
                due = { due ->
                    check(endedAt.size < 8) { "the deadline never ran" }
                    val to = if (clock.at.value < due - SHORT) due - SHORT else due
                    clock.at = Nanos(to)
                    endedAt += to
                },
            )
            return WakeCause.Deadline
        }

        override fun wake() = Unit

        override fun close() = Unit
    }

    private companion object {
        const val SHORT = 600_000L
        const val DUE = 20_000_000L
    }
}
