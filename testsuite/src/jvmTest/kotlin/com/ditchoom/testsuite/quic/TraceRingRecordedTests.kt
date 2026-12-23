package com.ditchoom.testsuite.quic

import com.ditchoom.testkit.flight.RecordedFailure
import com.ditchoom.trace.TraceEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/** What [TraceRingTests] asks of the timeline, through the whole of [runQuicTest]: the recording wraps the failure that carries it. */
class TraceRingRecordedTests {
    @Test
    fun aFailingTestCarriesTheTimelineAsASuppressedExceptionAndKeepsItsOwnType() {
        val recorded =
            assertFailsWith<RecordedFailure> {
                runQuicTest {
                    val ring = TraceRings.ringFor("client")
                    ring.sink.emit(TraceEvent.State(7.milliseconds, "S7", null))
                    error("deliberate failure")
                }
            }
        val thrown = assertIs<IllegalStateException>(recorded.cause, "the recording wraps the test's own failure")
        assertEquals("deliberate failure", thrown.message)
        val timeline = thrown.suppressedExceptions.filterIsInstance<QuicProtocolTimeline>().single()
        assertTrue(timeline.message!!.contains("client#0") && timeline.message!!.contains("S7"), timeline.message)
    }

    @Test
    fun aPassingTestAndATestWithNoConnectionsCarryNothing() {
        runQuicTest { TraceRings.ringFor("client").sink.emit(TraceEvent.State(1.milliseconds, "S1", null)) }
        TraceRings.beginTest()
        assertNull(TraceRings.report())
        val recorded = assertFailsWith<RecordedFailure> { runQuicTest { error("no connection opened") } }
        val thrown = assertIs<IllegalStateException>(recorded.cause)
        assertTrue(thrown.suppressedExceptions.none { it is QuicProtocolTimeline })
    }
}
