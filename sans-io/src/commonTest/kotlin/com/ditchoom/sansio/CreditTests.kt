package com.ditchoom.sansio

import com.ditchoom.buffer.bytes
import kotlin.test.Test
import kotlin.test.assertEquals

/** [Credit]'s orders, each forced through the wake: the moment between a release's add and its wake is the race. */
class CreditTests {
    private val credit = Credit()
    private var wakes = 0
    private val wake = LaneWake { wakes++ }

    @Test
    fun aReleaseOnAnEmptySumWakesAndItsTakeEmptiesIt() {
        credit.released(5.bytes, wake)
        assertEquals(1, wakes)
        assertEquals(5L.bytes, credit.take())
        assertEquals(0L.bytes, credit.take())
    }

    @Test
    fun releasesBehindAWaitingSumAddWithoutWakingAgain() {
        credit.released(5.bytes, wake)
        credit.released(7.bytes, wake)
        assertEquals(1, wakes, "the first wake's flush takes the second release too")
        assertEquals(12L.bytes, credit.take())
        credit.released(1.bytes, wake)
        assertEquals(2, wakes, "after a take the next release wakes again")
    }

    @Test
    fun aTakeBetweenAReleasesAddAndItsWakeLosesNothing() {
        var takenInside = -1L
        // The lane takes while the releaser is past its add but not yet through its wake.
        credit.released(5.bytes, LaneWake { takenInside = credit.take().inWholeBytes })
        assertEquals(5L, takenInside)
        credit.released(3.bytes, wake)
        assertEquals(1, wakes, "the sum was emptied by that take, so this release wakes")
        assertEquals(3L.bytes, credit.take())
    }

    @Test
    fun aReleaseInsideAnotherReleasesWakeIsTakenByTheNextTake() {
        // A second holder releases while the first one's wake runs: the sum is not empty, so it does not wake.
        credit.released(5.bytes, LaneWake { credit.released(2.bytes, wake) })
        assertEquals(0, wakes)
        assertEquals(7L.bytes, credit.take())
    }
}
