package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.quic.quiche.core.loop.DatagramClass
import kotlin.test.Test
import kotlin.test.assertEquals

/** What the guard of the pool's runs counts as the loops' own: by the loops that are started, not by what a warm-up happened to start. */
class LoopResidentsTests {
    private val first = DatagramClass.entries.first()
    private val last = DatagramClass.entries.last()

    @Test
    fun theLoopsOwnRunsAreTheSumOverTheStartedLoops() {
        val residents = LoopResidents()
        residents.measured(first, 280)
        residents.measured(last, 292)
        assertEquals(2 * 280 + 292, residents.of(mapOf(first to 2, last to 1)))
    }

    /** A class that starts a loop the warm-up did not start holds 280 more runs, and none of them is the class's. */
    @Test
    fun aLoopStartedLaterIsResidentToo() {
        val residents = LoopResidents()
        residents.measured(first, 280)
        assertEquals(280, residents.of(mapOf(first to 1)))
        assertEquals(560, residents.of(mapOf(first to 2)))
    }

    @Test
    fun noLoopStartedMeansNothingResident() {
        val residents = LoopResidents()
        residents.measured(first, 280)
        assertEquals(0, residents.of(mapOf(first to 0)))
        assertEquals(0, residents.of(emptyMap()))
    }
}
