package com.ditchoom.quic.quiche.core.observe

import kotlin.test.Test
import kotlin.test.assertEquals

/** A trail makes its words at the first stage put, and a ring that is full keeps the last [CAPACITY] stages. */
class OpTrailLazyTests {
    @Test
    fun aTrailThatRecordedNothingReadsNothingAndAFullOneKeepsTheLastStages() {
        val trail = OpTrail(CAPACITY)
        val none = ArrayList<OpRecord>()
        assertEquals(0L, trail.read(0L, none))
        assertEquals(0, none.size)

        val claimed = (0 until STAGES).map { trail.claim() }
        // Claimed and not yet put: nothing is published, the next read starts at the oldest the ring could still hold.
        assertEquals((STAGES - CAPACITY).toLong(), trail.read(0L, none))
        assertEquals(0, none.size)

        val mark = trail.mark(OpKind.Read)
        claimed.forEach { n -> trail.put(n, n * 10, FlightKind.OpSubmit, mark, 0, 0L, 0L) }
        val read = ArrayList<OpRecord>()
        assertEquals(STAGES.toLong(), trail.read(0L, read))
        assertEquals(CAPACITY, read.size)
        assertEquals(((STAGES - CAPACITY) until STAGES).map { it * 10L }, read.map { it.nanos })
    }

    private companion object {
        const val CAPACITY = 4
        const val STAGES = 6
    }
}
