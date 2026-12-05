package com.ditchoom.socket.testkit.trace

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.nanoseconds

/** The `OP` line, one stage of a caller's operation, survives the text boundary a recording crosses. */
class OpCodecTests {
    private val event = TraceEvent.Op(1_250L.nanoseconds, "PARKED", "Read", 12, 4L, "Bound", 10_000_000_000L)

    @Test
    fun theLineIsV1TimestampOpAndItsSixFields() {
        assertEquals("v1 1250 OP PARKED Read 12 4 Bound 10000000000", event.toString())
    }

    @Test
    fun itRoundTripsAndIsAnObservation() {
        assertEquals(event, TraceEvent.parse(event.toString()))
        assertTrue(!event.isInput, "what this endpoint's callers did is never injected as a network input")
    }

    @Test
    fun aLineMissingAFieldIsRefused() {
        assertFailsWith<IllegalArgumentException> { TraceEvent.parse("v1 1250 OP PARKED Read 12 4 Bound") }
    }
}
