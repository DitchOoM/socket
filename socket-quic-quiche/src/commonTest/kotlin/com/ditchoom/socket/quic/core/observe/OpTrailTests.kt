package com.ditchoom.socket.quic.core.observe

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The operation trail: records in claim order, a full ring keeps the newest, and the pending trails name what never came. */
class OpTrailTests {
    @Test
    fun aRecordClaimedFirstIsReadFirstWhateverOrderItWasWrittenIn() {
        val trail = OpTrail(8)
        val read = trail.mark(OpKind.Read)
        val submitted = trail.claim()
        trail.put(trail.claim(), 20L, FlightKind.OpPark, read, 0, 4L, 10_000L)
        trail.put(submitted, 10L, FlightKind.OpSubmit, read, OpPlace.InPlace.ordinal, 4L, 0L)

        val records = trail.records()
        assertEquals(listOf(10L, 20L), records.map { it.nanos })
        assertIs<OpStage.Submitted>(records[0].stage).also { assertEquals(OpPlace.InPlace, it.place) }
        assertIs<OpStage.Parked>(records[1].stage).also { assertEquals(10_000L, it.boundNanos) }
        assertEquals(OpKind.Read, records[0].mark.kind)
        assertEquals(4L, records[0].stream)
    }

    @Test
    fun aRecordClaimedAndNotYetWrittenIsSkipped() {
        val trail = OpTrail(8)
        val write = trail.mark(OpKind.Write)
        trail.claim()
        trail.put(trail.claim(), 5L, FlightKind.OpResume, write, OpThread.Caller.ordinal, 0L, 0L)
        assertEquals(1, trail.records().size)
    }

    @Test
    fun aFullTrailKeepsTheNewestRecords() {
        val trail = OpTrail(4)
        val open = trail.mark(OpKind.Open)
        repeat(10) { trail.put(trail.claim(), it.toLong(), FlightKind.OpResume, open, OpThread.Loop.ordinal, 0L, 0L) }
        assertEquals(listOf(6L, 7L, 8L, 9L), trail.records().map { it.nanos })
    }

    @Test
    fun thePendingTrailsNameTheStageThatNeverCame() {
        val trail = OpTrail(16)
        val parked = trail.mark(OpKind.Read)
        val done = trail.mark(OpKind.Write)
        trail.put(trail.claim(), MILLI, FlightKind.OpSubmit, parked, OpPlace.HandedToLoop.ordinal, 0L, 0L)
        trail.put(trail.claim(), 2 * MILLI, FlightKind.OpPark, parked, 0, 0L, 10_000 * MILLI)
        trail.put(trail.claim(), 3 * MILLI, FlightKind.OpSubmit, done, OpPlace.InPlace.ordinal, 0L, 0L)
        trail.put(trail.claim(), 4 * MILLI, FlightKind.OpComplete, done, OpOutcome.Written.ordinal, 0L, 100L)

        val pending = pendingTrails(trail.records(), 5_002 * MILLI)
        assertEquals(
            listOf(
                "read #0 on stream 0: SUBMITTED(handed to loop) 5001 ms ago, PARKED(deadline in 10000 ms) 5000 ms ago, never WOKEN",
            ),
            pending,
        )
        assertTrue(pending.none { it.startsWith("write") })
    }

    private companion object {
        const val MILLI = 1_000_000L
    }
}
