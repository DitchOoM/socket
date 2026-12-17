package com.ditchoom.testkit.flight

import com.ditchoom.trace.FlightSide
import com.ditchoom.trace.LiveAnswer
import com.ditchoom.trace.LiveFlight
import com.ditchoom.trace.LiveFlights
import com.ditchoom.trace.LiveRead
import com.ditchoom.trace.LiveTicket
import com.ditchoom.trace.LiveWatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/** A watch's listing is its own: what one watch does late never reaches the next one's. */
class LiveListingTests {
    private class Running(
        override val side: FlightSide,
    ) : LiveFlight {
        override fun ask(): LiveAnswer = LiveAnswer { LiveRead.Waiting("Open", emptyList()) }
    }

    @Test
    fun aWatchThatEndsLateLeavesTheNextOneListing() {
        val first = LiveFlights.start()
        val second = LiveFlights.start()
        val flight = Running(FlightSide.Server)
        LiveFlights.register(flight)
        first.end() // the timer's thread got here only after the next test had begun
        assertSame(LiveWatch.On, LiveFlights.state())
        assertEquals(listOf<LiveFlight>(flight), LiveFlights.running())
        second.end()
    }

    @Test
    fun endingHandsOverWhatRanAndListsNothingMore() {
        val listing = LiveFlights.start()
        val freed = LiveFlights.register(Running(FlightSide.Client))
        val flight = Running(FlightSide.Server)
        LiveFlights.register(flight)
        freed.freed()
        assertEquals(listOf<LiveFlight>(flight), listing.end())
        assertSame(LiveWatch.Off, LiveFlights.state())
        assertEquals(emptyList(), LiveFlights.running())
        assertSame(LiveTicket.Unwatched, LiveFlights.register(Running(FlightSide.Client)))
    }
}
