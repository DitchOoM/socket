package com.ditchoom.trace

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.nanoseconds

/** The `STREAM_WRITE`, `CLOSE_ASKED`, `PASS`, `ID_ISSUED` and `CALL` lines survive the text boundary a recording crosses. */
class DriverActionCodecTests {
    private val write = TraceEvent.StreamWrite(8_493_800L.nanoseconds, 0, 600, 600, "More")
    private val close = TraceEvent.CloseAsked(570_711_900L.nanoseconds, "Application", 256)
    private val pass = TraceEvent.Pass(3_498_083L.nanoseconds, 2, "All")
    private val id = TraceEvent.IdIssued(2_932_750L.nanoseconds, 3, "PushOut")
    private val owed = TraceEvent.StreamOwed(4_100_000L.nanoseconds, "CloseIssued", 4, 5_000, 5_000, 1_200)
    private val acks = TraceEvent.AcksAtClose(4_100_000L.nanoseconds, "NoneInClosePacket", "NotVisible", 9, 7, 1, 2_400)

    private val call = TraceEvent.DriverCall(5_200_000L.nanoseconds, "StreamRead", 1, 4, -6)

    @Test
    fun theLinesAreV1TimestampKindAndFields() {
        assertEquals("v1 8493800 STREAM_WRITE 0 600 600 More", write.toString())
        assertEquals("v1 570711900 CLOSE_ASKED Application 256", close.toString())
        assertEquals("v1 3498083 PASS 2 All", pass.toString())
        assertEquals("v1 2932750 ID_ISSUED 3 PushOut", id.toString())
        assertEquals("v1 4100000 STREAM_OWED CloseIssued 4 5000 5000 1200", owed.toString())
        assertEquals("v1 4100000 ACKS_AT_CLOSE NoneInClosePacket NotVisible 9 7 1 2400", acks.toString())
        assertEquals("v1 5200000 CALL StreamRead 1 4 -6", call.toString())
    }

    @Test
    fun eachRoundTripsAndIsAnObservation() {
        for (event in listOf(write, close, pass, id, owed, acks, call)) {
            assertEquals(event, TraceEvent.parse(event.toString()))
            assertTrue(!event.isInput, "what this endpoint's driver did is never injected from the far side: $event")
        }
    }

    @Test
    fun aLineMissingAFieldIsRefused() {
        assertFailsWith<IllegalArgumentException> { TraceEvent.parse("v1 1 STREAM_WRITE 0 600 600") }
        assertFailsWith<IllegalArgumentException> { TraceEvent.parse("v1 1 CLOSE_ASKED Transport") }
        assertFailsWith<IllegalArgumentException> { TraceEvent.parse("v1 1 PASS 2") }
        assertFailsWith<IllegalArgumentException> { TraceEvent.parse("v1 1 ID_ISSUED 3") }
        val owed = assertFailsWith<TraceLineFieldCount> { TraceEvent.parse("v1 1 STREAM_OWED Ended 4 5000 5000") }
        assertEquals(Triple("STREAM_OWED", 5, 4), Triple(owed.event, owed.expected, owed.got))
        val acks = assertFailsWith<TraceLineFieldCount> { TraceEvent.parse("v1 1 ACKS_AT_CLOSE NoneInClosePacket NotVisible 9 7 1") }
        assertEquals(Triple("ACKS_AT_CLOSE", 6, 5), Triple(acks.event, acks.expected, acks.got))
        val call = assertFailsWith<TraceLineFieldCount> { TraceEvent.parse("v1 1 CALL Ping 0 0") }
        assertEquals(Triple("CALL", 4, 3), Triple(call.event, call.expected, call.got))
    }
}
