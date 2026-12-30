@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.testsuite.quic

import com.ditchoom.buffer.bytes
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.Tracing
import com.ditchoom.quic.trace.QlogDeclaration
import com.ditchoom.quic.trace.QlogTarget
import com.ditchoom.quic.trace.QuicConnectionCapture
import com.ditchoom.quic.trace.QuicTraceCapture
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.testshared.pathOf
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/** The trace ring that rides the shared QUIC suites: what it keeps, how it chains, what a failure carries. */
class TraceRingTests {
    private fun state(n: Int) = TraceEvent.State(n.milliseconds, "S$n", null)

    private fun options() = QuicClientOptions.Default

    @Test
    fun aRingKeepsTheNewestEventsInOrder() {
        val ring = TraceRing("t", capacity = 4)
        repeat(10) { ring.sink.emit(state(it)) }
        assertEquals(10L, ring.seen())
        val kept = ring.snapshot()
        assertEquals(4, kept.size)
        assertTrue(kept.first().contains("S6") && kept.last().contains("S9"), "kept $kept")
    }

    @Test
    fun aDatagramIsRecordedByItsHeaderNotItsPayload() {
        val ring = TraceRing("t")
        ring.sink.emit(TraceEvent.DgramOut(5.milliseconds, 1200.bytes, null, "ab".repeat(1200)))
        val line = ring.snapshot().single()
        assertTrue(line.contains("DGRAM_OUT 1200"), line)
        assertTrue(line.length < 100, "payload hex must not bury the report: ${line.length}")
    }

    @Test
    fun aLaneThatDidNotAskGetsTheOptionsBackUntouched() {
        val o = options()
        assertSame(o, o.withTraceRing("x", enabled = false))
        assertEquals<Tracing>(Tracing.Off, o.withTraceRing("x", enabled = false).trace)
    }

    @Test
    fun anEnabledRingMintsOneRingPerConnectionAndKeepsTheTestsOwnCapture() {
        TraceRings.beginTest()
        val seen = mutableListOf<TraceEvent>()
        val own =
            QuicTraceCapture.minting({
                QuicConnectionCapture(TraceSink { seen += it }, qlog = QlogTarget.File(pathOf("/tmp/x.sqlog")))
            }, QlogDeclaration.NotBudgeted)
        val traced = options().withTrace(Tracing.Captured(own)).withTraceRing("peer", enabled = true)
        val capture = assertIs<Tracing.Captured>(traced.trace).capture
        val first = capture.captureFor()
        val second = capture.captureFor()
        first.sink.emit(state(1))
        second.sink.emit(state(2))
        assertEquals(2, seen.size, "the test's own sink still receives every event")
        assertEquals(QlogTarget.File(pathOf("/tmp/x.sqlog")), first.qlog, "its qlog target is left as it was")
        val report = assertNotNull(TraceRings.report())
        assertTrue(report.contains("peer#0") && report.contains("peer#1"), report)
        assertTrue(report.contains("S1") && report.contains("S2"), report)
    }

    @Test
    fun onlyTheLastFewConnectionsAreKept() {
        TraceRings.beginTest()
        repeat(30) { TraceRings.ringFor("c").add("e$it") }
        val report = assertNotNull(TraceRings.report())
        assertTrue(report.contains("c#29") && !report.contains("c#0:"), report)
    }

    // The next two ask what a failure carries, not what a failed test writes to disk: they fail inside carryingItsTimeline, which is
    // the part of runQuicTest that adds the timeline. A test that fails in runQuicTest itself also records its evidence, and on a
    // device that is a heap dump of about 90 MB each time, although nothing is wrong; the emulator's adb link broke during it.
    // TraceRingRecordedTests has the whole runner, on the JVM, where no heap is dumped.
    @Test
    fun aFailingTestCarriesTheTimelineAsASuppressedExceptionAndKeepsItsOwnType() =
        runQuicTest {
            val thrown =
                assertFailsWith<IllegalStateException> {
                    carryingItsTimeline {
                        val ring = TraceRings.ringFor("client")
                        ring.sink.emit(state(7))
                        error("deliberate failure")
                    }
                }
            assertEquals("deliberate failure", thrown.message)
            val timeline = thrown.suppressedExceptions.filterIsInstance<QuicProtocolTimeline>().single()
            assertTrue(timeline.message!!.contains("client#0") && timeline.message!!.contains("S7"), timeline.message)
        }

    @Test
    fun aPassingTestAndATestWithNoConnectionsCarryNothing() =
        runQuicTest {
            carryingItsTimeline { TraceRings.ringFor("client").sink.emit(state(1)) }
            TraceRings.beginTest()
            assertNull(TraceRings.report())
            val thrown = assertFailsWith<IllegalStateException> { carryingItsTimeline { error("no connection opened") } }
            assertTrue(thrown.suppressedExceptions.none { it is QuicProtocolTimeline })
        }
}
