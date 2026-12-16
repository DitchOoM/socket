@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class, InternalIoApi::class)

package com.ditchoom.transport

import com.ditchoom.sansio.Watch
import com.ditchoom.io.Clocks
import com.ditchoom.io.InternalIoApi
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.testkit.VirtualClock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * What an observer is told of a connect is timed on the clocks the connect's config holds: a virtual clock that moves 7 s
 * makes a 7 s phase, and the connect's start is the virtual wall clock's, never the machine's.
 */
class ObserverTimingFollowsTheClockTests {
    private class FixedWall(
        private val at: Instant,
    ) : kotlin.time.Clock {
        override fun now(): Instant = at
    }

    @Test
    fun aConnectsTimingAndStartAreTheInjectedClocks() {
        val monotonic = VirtualClock()
        val wall = Instant.fromEpochSeconds(1_000_000)
        val recorder =
            ConnectRecorder(
                Watch.of(Observer { }, DrainStart { }) as Watch.On,
                LinkNames.next("tcp"),
                443,
                tlsFollows = false,
                clocks = Clocks(monotonic, FixedWall(wall)),
            )
        monotonic.advance(7.seconds.inWholeNanoseconds)
        val timing = recorder.timing()
        assertEquals(wall, timing.startedAt)
        assertEquals(7.seconds, timing.total)
    }
}
