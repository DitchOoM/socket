package com.ditchoom.trace

import com.ditchoom.buffer.bytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.nanoseconds

/** The `HANDOFF`, `SEND_GATE` and `WAKE` lines survive the text boundary a recording crosses, as observations. */
class SendLinesCodecTests {
    private val handOff =
        TraceEvent.HandOff(
            174_441_700L.nanoseconds,
            286.bytes,
            "WouldBlock",
            138_079_400L.nanoseconds,
            HandOffTag.Known("e86b1d2a9c0f3e51"),
        )
    private val gate = TraceEvent.SendGate(36_362_300L.nanoseconds, "Full", 2)
    private val wake = TraceEvent.Wake(174_405_400L.nanoseconds, "Writable", 137_900_000L.nanoseconds)

    @Test
    fun theLinesAreV1TimestampKindAndFields() {
        assertEquals("v1 174441700 HANDOFF 286 WouldBlock 138079400 e86b1d2a9c0f3e51", handOff.toString())
        assertEquals("v1 36362300 SEND_GATE Full 2", gate.toString())
        assertEquals("v1 174405400 WAKE Writable 137900000", wake.toString())
    }

    @Test
    fun eachRoundTripsAndIsAnObservation() {
        for (event in listOf(handOff, gate, wake)) {
            assertEquals(event, TraceEvent.parse(event.toString()))
            assertTrue(!event.isInput, "what this endpoint's socket and loop did is never injected: $event")
        }
    }

    @Test
    fun aDatagramWithNoTagIsWrittenAsUnknownAndReadBack() {
        val unknown =
            TraceEvent.HandOff(
                at = handOff.at,
                len = handOff.len,
                outcome = handOff.outcome,
                heldFor = handOff.heldFor,
                tag = HandOffTag.Unknown,
            )
        assertEquals("v1 174441700 HANDOFF 286 WouldBlock 138079400 unknown", unknown.toString())
        assertEquals(unknown, TraceEvent.parse(unknown.toString()))
    }

    @Test
    fun anOldRecordingsAllZeroTagReadsAsUnknownAndAnyOtherTagAsItself() {
        val old = TraceEvent.parse("v1 174441700 HANDOFF 1200 Sent 0 0000000000000000")
        assertEquals(HandOffTag.Unknown, assertIs<TraceEvent.HandOff>(old).tag)
        val tagged = TraceEvent.parse("v1 174441700 HANDOFF 286 Sent 0 0000000000c001ff")
        assertEquals(HandOffTag.Known("0000000000c001ff"), assertIs<TraceEvent.HandOff>(tagged).tag)
    }

    @Test
    fun aLineMissingAFieldIsRefused() {
        assertFailsWith<IllegalArgumentException> { TraceEvent.parse("v1 1 HANDOFF 286 Sent 5") }
        assertFailsWith<IllegalArgumentException> { TraceEvent.parse("v1 1 SEND_GATE Full") }
        assertFailsWith<IllegalArgumentException> { TraceEvent.parse("v1 1 WAKE Writable") }
    }
}
