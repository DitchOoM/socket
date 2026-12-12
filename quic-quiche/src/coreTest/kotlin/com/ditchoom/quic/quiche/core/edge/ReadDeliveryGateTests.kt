package com.ditchoom.quic.quiche.core.edge

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The read-delivery gate against the loop's own idle allocation: Windows' loop allocates about 31 B per echo while it
 * idles, more or less from one stretch of time to the next (run 47740678716 measured 31.2 B/echo over the parked half,
 * then 26.9 over the in-place half that followed it).
 */
class ReadDeliveryGateTests {
    @Test
    fun theSequentialHalvesWindowsRecordedFailTheGate() {
        assertFalse(parkedWithinMargin(parked = listOf(31.2), inPlace = listOf(26.9)))
    }

    @Test
    fun interleavedRoundsPutEachStretchOfIdleAllocationOnBothKinds() {
        val stretches = listOf(31.2, 31.2, 31.2, 31.2, 26.9, 26.9, 26.9, 26.9)
        val (parked, inPlace) = stretches.chunked(2).map { it[0] to it[1] }.unzip()
        assertTrue(parkedWithinMargin(parked, inPlace))
    }

    @Test
    fun aParkedAnswersStateAndResultBoxStillFail() {
        val inPlace = listOf(31.2, 31.2, 26.9, 26.9)
        assertFalse(parkedWithinMargin(parked = inPlace.map { it + PARKED_ANSWER_BYTES }, inPlace = inPlace))
    }

    private companion object {
        const val PARKED_ANSWER_BYTES = 48.0
    }
}
