package com.ditchoom.io.loop.testkit

import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.NextDue
import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.PollerAnswer
import com.ditchoom.io.loop.ReadyTokens
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.io.loop.WakeCause
import com.ditchoom.io.loop.WriteInterest

/**
 * A poller whose timed waits end a little early, by hand, on a clock the test holds: what a timer tick does to
 * `Selector.select(ms)` on Windows, where a 20 ms wait ended after 19.4 ms. The first wait for a deadline moves the clock to [shortBy]
 * before it and answers [WakeCause.Deadline] all the same; the next wait for it moves the clock to the deadline. A loop that took the
 * answer for "the deadline has passed" would run it early. No real time passes: [read] and [moveTo] are the test's clock.
 *
 * It watches nothing, and a wait with no deadline is a fault of the test (it would wait for ever).
 */
class EarlyWakePoller(
    private val read: () -> Long,
    private val moveTo: (Long) -> Unit,
    private val shortBy: Long,
) : Poller {
    /** Every wait so far: the deadline it was given and the clock when it ended, in order. */
    val ends = ArrayList<WaitEnd>()

    /** What one timed wait was asked for and where it left the clock. */
    class WaitEnd(
        val due: Long,
        val clockAtEnd: Long,
    ) {
        /** Whether the wait answered before its deadline. */
        val early: Boolean get() = clockAtEnd < due
    }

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
            none = { error("a wait with no deadline would never end: the test armed nothing") },
            due = { due ->
                check(ends.size < MAX_WAITS) { "the loop waited $MAX_WAITS times and its deadline never ran" }
                val shortOf = due - shortBy
                val to = if (read() < shortOf) shortOf else maxOf(due, read())
                moveTo(to)
                ends += WaitEnd(due, to)
            },
        )
        return WakeCause.Deadline
    }

    override fun wake() = Unit

    override fun close() = Unit

    private companion object {
        const val MAX_WAITS = 8
    }
}
