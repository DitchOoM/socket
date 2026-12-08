package com.ditchoom.socket.internal.sansio

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [LaneSignal]'s two races, each forced at its named point: a test holds one side there and runs the other side in
 * full before letting it go. Lincheck explores the rest (`LaneSignalLincheckTest`, JVM).
 */
class LaneSignalTests {
    private var rouses = 0
    private val rouse = Rouse { rouses++ }

    @Test
    fun aPostThatReadTheStateBeforeTheLaneParkedStillRousesIt() {
        lateinit var signal: LaneSignal
        var parkedWith = -1
        var held = false
        signal =
            LaneSignal { point ->
                if (point == SignalPause.POST_READ && !held) {
                    held = true
                    // The poster read "nothing pending, not parked"; the lane now looks, finds nothing and parks.
                    parkedWith = signal.takeOrPark(rouse)
                }
            }
        signal.post(4)
        assertEquals(0, parkedWith, "the lane parked: nothing was posted when it looked")
        assertEquals(1, rouses, "the post's compare-and-set failed, it read again, found the lane parked and roused it")
        assertFalse(signal.isParked)
        assertEquals(4, signal.take(), "the bits the post brought are the lane's")
    }

    @Test
    fun aPostThatLandsAfterTheLaneStoredItsRouseIsTakenAndNothingParks() {
        lateinit var signal: LaneSignal
        var held = false
        signal =
            LaneSignal { point ->
                if (point == SignalPause.PARK_STORED && !held) {
                    held = true
                    signal.post(2)
                }
            }
        assertEquals(2, signal.takeOrPark(rouse), "the lane's park compare-and-set failed and it took the bits instead")
        assertFalse(signal.isParked)
        assertEquals(0, rouses, "a lane that never parked is never roused")
    }

    @Test
    fun postsWhileTheLaneRunsGatherIntoOneTake() {
        val signal = LaneSignal()
        signal.post(1)
        signal.post(8)
        signal.post(1)
        assertEquals(9, signal.takeOrPark(rouse))
        assertEquals(0, signal.takeOrPark(rouse))
        assertTrue(signal.isParked)
        signal.post(16)
        signal.post(2)
        assertEquals(1, rouses, "only the first post after a park rouses")
        assertEquals(18, signal.take())
    }
}
