package com.ditchoom.trace

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** A file from a newer recorder holds kinds this reader does not know: it reads on, and each such line stays in the trace, to be counted. */
class UnrecognizedCodecTests {
    private val known = "v1 1 TIMER_FIRED"
    private val newer = listOf("v1 2 TIDE_TURNED 7 at noon", "v1 3 SUNSET")

    @Test
    fun aLineOfAKindFromANewerRecorderIsKeptAsItStands() {
        val read = TraceEvent.parseAll(listOf(known) + newer + known)
        assertEquals(listOf(known) + newer + known, read.map { it.toString() })
        assertEquals(listOf("TIDE_TURNED", "SUNSET"), read.filterIsInstance<TraceEvent.Unrecognized>().map { it.kind })
        assertEquals(listOf(false, false), read.filterIsInstance<TraceEvent.Unrecognized>().map { it.isInput })
    }

    @Test
    fun whatIsNoTraceLineIsStillRefused() {
        assertFailsWith<IllegalArgumentException> { TraceEvent.parse("v2 1 TIMER_FIRED") }
        assertFailsWith<IllegalArgumentException> { TraceEvent.parse("v1 1 not a kind") }
        assertFailsWith<IllegalArgumentException> { TraceEvent.parse("v1 1 ") }
    }
}
