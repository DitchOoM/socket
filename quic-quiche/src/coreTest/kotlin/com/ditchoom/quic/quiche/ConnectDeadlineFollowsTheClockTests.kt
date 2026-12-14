@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.io.Clocks
import com.ditchoom.io.InternalIoApi
import com.ditchoom.quic.quiche.core.edge.ConnectDeadline
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.testkit.VirtualClock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * A connect's deadline, and the handshake budget its server check shares, run on the clocks the connect was given: what is
 * left falls as the virtual clock moves and is zero at the timeout, with no real time passing, and the check reads the
 * calendar from the same clocks.
 */
class ConnectDeadlineFollowsTheClockTests {
    private class Calendar(
        var at: Instant,
    ) : kotlin.time.Clock {
        override fun now(): Instant = at
    }

    @Test
    fun theDeadlineAndTheBudgetItSharesFallWithTheVirtualClockAndNotWithTheMachines() {
        val monotonic = VirtualClock()
        val deadline = ConnectDeadline.after(10.seconds, Clocks(monotonic, Calendar(Instant.fromEpochSeconds(0))))
        val budget = deadline.budget()
        assertEquals(10.seconds, deadline.remaining())
        monotonic.advance(4.seconds.inWholeNanoseconds)
        assertEquals(6.seconds, deadline.remaining())
        assertEquals(6.seconds, budget.remaining())
        monotonic.advance(7.seconds.inWholeNanoseconds)
        assertEquals(Duration.ZERO, deadline.remaining())
        assertEquals(Duration.ZERO, budget.remaining())
    }

    @Test
    fun theServerChecksCalendarIsTheInjectedWallClock() {
        val calendar = Calendar(Instant.fromEpochSeconds(86_400))
        val deadline = ConnectDeadline.after(10.seconds, Clocks(VirtualClock(), calendar))
        assertEquals(
            Instant.fromEpochSeconds(86_400),
            deadline
                .budget()
                .clocks.wall
                .now(),
        )
        calendar.at = Instant.fromEpochSeconds(172_800)
        assertEquals(
            Instant.fromEpochSeconds(172_800),
            deadline
                .budget()
                .clocks.wall
                .now(),
        )
    }
}
