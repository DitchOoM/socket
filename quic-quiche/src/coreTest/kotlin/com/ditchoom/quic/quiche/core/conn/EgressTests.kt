package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.Clocks
import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.QuicheSendInfo
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.observe.ConnCounts
import com.ditchoom.quic.quiche.core.testing.StillClock
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.quic.quiche.core.testing.stubClientPaths
import com.ditchoom.quic.quiche.core.udp.BatchLimits
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.trace.LateTraceSink
import com.ditchoom.quic.quiche.trace.QuicTraceRecorder
import com.ditchoom.quic.quiche.trace.TraceCapture
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.nanoseconds

/** Datagrams out: everything quiche has, up to a full batch, each committed to the path's target and recorded. */
class EgressTests {
    private val api = StubQuicheApi()
    private val q = QuicheConnRef(api, QuicheConn(1L))
    private val path = stubClientPaths(q)
    private val flight =
        ConnFlight(FlightSize(16), FlightArena(nativeBytes(8192)), PathKey(4, 1, 0L, 1L), TraceCapture.Off, 0L, StillClock)

    @Test
    fun aWriteTakesWhatQuicheHasAndRecordsEachDatagramThenThePass() {
        val out = SendBatch(nativeBytes(4 * 1500), BatchLimits(4, 1500))
        api.connSendQueue.addAll(listOf(100, 200))

        assertEquals(Wrote.All, Egress(q, ConnCounts(), { Nanos(0) }).write(out, path, flight, Datagrams.Off))

        assertEquals(2, out.pending)
        assertEquals(listOf(100, 200), List(2) { out.lengthOf(it) })
        val recorded = ArrayList<TraceEvent>()
        flight.dump(TraceSink { recorded += it })
        assertEquals(listOf(100, 200), recorded.filterIsInstance<TraceEvent.DgramOut>().map { it.len.toIntOrThrow() })
        assertEquals(TraceEvent.Pass(recorded[1].at, 2, "All"), recorded.last(), "the pass follows its datagrams")
    }

    @Test
    fun aFullBatchStopsTheWriteWithMoreWaiting() {
        val out = SendBatch(nativeBytes(2 * 1500), BatchLimits(2, 1500))
        api.connSendQueue.addAll(listOf(100, 100, 100))

        assertEquals(Wrote.BatchFull, Egress(q, ConnCounts(), { Nanos(0) }).write(out, path, flight, Datagrams.Off))
        assertEquals(2, out.pending)
        val recorded = ArrayList<TraceEvent>()
        flight.dump(TraceSink { recorded += it })
        assertEquals("v1 0 PASS 2 BatchFull", recorded.last().toString())
    }

    @Test
    fun aPassThatWroteNothingIsNotRecorded() {
        val out = SendBatch(nativeBytes(2 * 1500), BatchLimits(2, 1500))

        assertEquals(Wrote.All, Egress(q, ConnCounts(), { Nanos(0) }).write(out, path, flight, Datagrams.Off))
        val recorded = ArrayList<TraceEvent>()
        flight.dump(TraceSink { recorded += it })
        assertEquals(emptyList(), recorded, "every turn writes out; a pass with nothing in it would crowd the ring")
    }

    /**
     * The pacer wants a datagram 176 us after quiche wrote it. The recording has the write's time, which a replay runs quiche at: with the
     * departure there, its round trips came out that much shorter, and one recording of a moved connection in twenty left its replay.
     */
    @Test
    fun aTracedDatagramIsRecordedWhenItWasWrittenAndNotWhenItDeparts() {
        val api =
            object : QuicheApi by this.api {
                override fun sendInfoAtNanos(info: QuicheSendInfo): Long = 1_000 + HOLD
            }
        val capture = TraceCapture.On(QuicTraceRecorder(LateTraceSink(), Clocks.System.marks.markNow()))
        val traced = ConnFlight(FlightSize(16), FlightArena(nativeBytes(8192)), PathKey(4, 1, 0L, 1L), capture, 0L, StillClock)
        val out = SendBatch(nativeBytes(2 * 1500), BatchLimits(2, 1500))
        this.api.connSendQueue.addAll(listOf(100))
        val q = QuicheConnRef(api, QuicheConn(1L))

        Egress(q, ConnCounts(), { Nanos(1_000) }).write(out, stubClientPaths(q), traced, Datagrams.Off)

        val recorded = ArrayList<TraceEvent>()
        traced.dump(TraceSink { recorded += it })
        assertEquals(1_000.nanoseconds, recorded.filterIsInstance<TraceEvent.DgramOut>().single().at)
    }

    private companion object {
        const val HOLD = 176_000L
    }
}
