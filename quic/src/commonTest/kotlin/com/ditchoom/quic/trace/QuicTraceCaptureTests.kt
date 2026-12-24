package com.ditchoom.quic.trace

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.trace.TraceSink
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertSame

class QuicTraceCaptureTests {
    private val sink = TraceSink { }

    @Test
    fun everyFactoryStartsWithoutNetworkObservations() {
        assertEquals(NetworkObservations.Omitted, QuicTraceCapture.sharing(sink).networkObservations)
        assertEquals(NetworkObservations.Omitted, QuicTraceCapture.perConnection { sink }.networkObservations)
        assertEquals(
            NetworkObservations.Omitted,
            QuicTraceCapture.minting({ QuicConnectionCapture(sink) }, QlogDeclaration.NotBudgeted).networkObservations,
        )
    }

    @Test
    fun withNetworkObservationsNamesTheCaseAndKeepsTheFactory() {
        val base = QuicTraceCapture.minting({ QuicConnectionCapture(sink) }, QlogDeclaration.Budgeted)
        val recorded = base.withNetworkObservations(NetworkObservations.Recorded)
        assertEquals(NetworkObservations.Recorded, recorded.networkObservations)
        assertEquals(QlogDeclaration.Budgeted, recorded.qlog)
        assertSame(base.captureFor, recorded.captureFor)
    }

    @Test
    fun withWritesNamesTheCaseAndKeepsTheRest() {
        val base =
            QuicTraceCapture
                .minting({ QuicConnectionCapture(sink) }, QlogDeclaration.Budgeted)
                .withNetworkObservations(NetworkObservations.Recorded)
        assertEquals(8.MiB, assertIs<RecordingWrites.Gathered>(base.writes).memory)
        val through = base.withWrites(RecordingWrites.Through)
        assertEquals(RecordingWrites.Through, through.writes)
        assertEquals(NetworkObservations.Recorded, through.networkObservations)
        assertEquals(QlogDeclaration.Budgeted, through.qlog)
        assertSame(base.captureFor, through.captureFor)
        assertEquals(RecordingWrites.Through, through.withNetworkObservations(NetworkObservations.Omitted).writes)
    }

    /** Connections gather in one memory by this value, so a capture built for each connect says the same one. */
    @Test
    fun equalSizesFromOneFactoryAreOneMemoryAndAnotherFactoryIsAnother() {
        fun of(factory: BufferFactory) = assertIs<RecordingWrites.Gathered.Made.Ok>(RecordingWrites.Gathered.of(8.MiB, factory)).writes
        assertEquals(QuicTraceCapture.sharing(sink).writes, QuicTraceCapture.perConnection { sink }.writes)
        assertEquals(RecordingWrites.Gathered.Default, of(BufferPool.io))
        assertNotEquals(RecordingWrites.Gathered.Default, of(object : BufferFactory by BufferPool.io {}))
    }

    @Test
    fun theMemoryIsBetween64KiBAnd1GiB() {
        assertEquals(64.KiB, assertIs<RecordingWrites.Gathered.Made.Ok>(RecordingWrites.Gathered.of(64.KiB)).writes.memory)
        for (given in listOf(0.bytes, 64.KiB - 1.bytes, 1024.MiB + 1.bytes)) {
            assertEquals(
                RecordingWrites.Gathered.Made.OutOfRange(given, 64.KiB, 1024.MiB),
                RecordingWrites.Gathered.of(given),
            )
        }
    }
}
