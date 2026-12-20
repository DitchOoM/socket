package com.ditchoom.quic.trace

import com.ditchoom.trace.TraceSink
import kotlin.test.Test
import kotlin.test.assertEquals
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
}
