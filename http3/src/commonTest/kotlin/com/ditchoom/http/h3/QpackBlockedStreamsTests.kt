package com.ditchoom.http.h3

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** RFC 9204 §2.1.2's count of blocked streams: one compare-and-set decides every entry. */
class QpackBlockedStreamsTests {
    @Test
    fun aStreamRacingForTheLastPlaceCannotTakeItTwice() {
        val gate = QpackBlockedStreams()
        var inner: Boolean? = null
        // The other stream takes the last place between this one's read of the count and its attempt to change it.
        val outer = gate.tryEnter(limit = 1) { if (inner == null) inner = gate.tryEnter(limit = 1) }
        assertEquals(true, inner)
        assertFalse(outer, "the count changed under the attempt: it must be read again, and the place is gone")
        assertEquals(1, gate.count)
    }

    @Test
    fun aStreamRacingForOneOfTwoPlacesGetsTheOther() {
        val gate = QpackBlockedStreams()
        var inner = false
        val outer = gate.tryEnter(limit = 2) { if (!inner) inner = gate.tryEnter(limit = 2) }
        assertTrue(inner && outer)
        assertEquals(2, gate.count)
        gate.leave()
        assertEquals(1, gate.count)
    }

    @Test
    fun aStreamLeavingWhileAnotherEntersLeavesTheCountExact() {
        val gate = QpackBlockedStreams()
        assertTrue(gate.tryEnter(limit = 2))
        var left = false
        // The first leaves between the second's read (1) and its attempt: the stale 1 -> 2 must not be stored.
        val outer =
            gate.tryEnter(limit = 2) {
                if (!left) {
                    left = true
                    gate.leave()
                }
            }
        assertTrue(outer)
        assertEquals(1, gate.count, "one stream is blocked: the leaver's place was not counted again")
    }
}
