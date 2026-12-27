package com.ditchoom.trace

import com.ditchoom.testshared.pathOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.nanoseconds

/** The `QLOG_UNAVAILABLE` line (a build with no qlog) survives the text boundary a walk's trace file crosses. */
class QlogUnavailableCodecTests {
    private val event = TraceEvent.QlogUnavailable(3_000_000L.nanoseconds, pathOf("/data/user/0/app/files/qlog/conn-0003.sqlog"))

    @Test
    fun theLineIsV1TimestampQlogUnavailablePath() {
        assertEquals("v1 3000000 QLOG_UNAVAILABLE /data/user/0/app/files/qlog/conn-0003.sqlog", event.toString())
    }

    @Test
    fun itRoundTripsAndIsAnObservationDistinctFromRefused() {
        assertEquals(event, TraceEvent.parse(event.toString()))
        assertTrue(!event.isInput, "a fact about the build is never replayed as a network input")
        assertTrue(TraceEvent.parse("v1 3000000 QLOG_REFUSED /x") is TraceEvent.QlogRefused)
    }

    /** A version that took any String could write a line with no name in it. */
    @Test
    fun aLineOfAnOlderRecordingWhoseNameNoFileHasIsKeptAndNotRefused() {
        for (kind in listOf("QLOG_REFUSED", "QLOG_UNAVAILABLE", "TRAFFIC_SECRETS_REFUSED")) {
            val read = TraceEvent.parse("v1 3000000 $kind ")
            assertEquals(TraceEvent.Unrecognized(3_000_000L.nanoseconds, kind, ""), read)
            assertEquals("v1 3000000 $kind", read.toString())
        }
    }
}
