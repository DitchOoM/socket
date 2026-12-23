package com.ditchoom.quic.quiche.core.observe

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
    fun aReadStopsAtAWakeClaimedAndNotYetWrittenAndTheNextReadTakesItFirst() {
        val trail = OpTrail(8)
        val read = trail.mark(OpKind.Read)
        // The waker claims its wake, then resumes the caller before it writes the wake.
        val wake = trail.claim()
        trail.put(trail.claim(), 20L, FlightKind.OpResume, read, OpThread.Caller.ordinal, 4L, 0L)
        trail.put(trail.claim(), 30L, FlightKind.OpComplete, read, OpOutcome.Data.ordinal, 4L, 100L)

        val before = ArrayList<OpRecord>()
        val upTo = trail.read(0L, before)
        assertEquals(emptyList(), before.map { it.stage })
        assertEquals(wake, upTo)

        trail.put(wake, 10L, FlightKind.OpWake, read, OpThread.Loop.ordinal, 4L, Landed.First.ordinal.toLong())
        val after = ArrayList<OpRecord>()
        trail.read(upTo, after)
        assertEquals(listOf("Woken", "Resumed", "Completed"), after.map { it.stage::class.simpleName })
    }

    @Test
    fun aClaimTheRingHasLappedNoLongerHoldsBackTheRecordsAfterIt() {
        val trail = OpTrail(4)
        val open = trail.mark(OpKind.Open)
        trail.claim()
        repeat(5) { trail.put(trail.claim(), it.toLong(), FlightKind.OpResume, open, OpThread.Loop.ordinal, 0L, 0L) }
        assertEquals(listOf(1L, 2L, 3L, 4L), trail.records().map { it.nanos })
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
        val done = trail.mark(OpKind.DatagramSend)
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
        assertTrue(pending.none { it.startsWith("datagram send") })
    }

    private companion object {
        const val MILLI = 1_000_000L
    }
}
