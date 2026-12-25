package com.ditchoom.http.h3

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds

/** The bucket of [StreamsGivenUp]: so many at once, so many more a second, never more than a full one. */
class StreamsGivenUpTests {
    private val clock = HeldClock()
    private val streams = StreamsGivenUp(clock)

    /** How many more streams the connection goes on after, now. */
    private fun room(): Int {
        var counted = 0
        while (streams.count() == AfterGivingUp.ConnectionGoesOn) counted++
        return counted
    }

    @Test
    fun theBucketEmptiesAtOnceAndFillsWithTime() {
        assertEquals(StreamsGivenUp.AT_ONCE, room())
        assertEquals(0, room())
        clock.advance(1.seconds)
        assertEquals(StreamsGivenUp.PER_SECOND, room())
        clock.advance(1.days)
        assertEquals(StreamsGivenUp.AT_ONCE, room())
    }
}
