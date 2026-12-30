package com.ditchoom.quic.quiche

import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.Tracing
import com.ditchoom.quic.trace.RecordingWrites
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** The interop runner kills an endpoint once its test is over: a qlog asked for by the environment alone is on disk by then. */
class InteropQlogTests {
    private val before = System.getProperty(PROPERTY)

    @AfterTest
    fun restore() {
        if (before == null) System.clearProperty(PROPERTY) else System.setProperty(PROPERTY, before)
    }

    @Test
    fun anEndpointWithoutATraceWritesItsQlogThrough() {
        System.setProperty(PROPERTY, "/logs/qlog")
        val trace = assertIs<Tracing.Captured>(InteropConnectionCapture.None.options(QuicClientOptions.Default).trace)
        assertEquals<RecordingWrites>(RecordingWrites.Through, trace.capture.writes)
    }

    @Test
    fun anEndpointWithoutAQlogRecordsNothing() {
        System.setProperty(PROPERTY, "")
        assertIs<Tracing.Off>(InteropConnectionCapture.None.options(QuicClientOptions.Default).trace)
    }

    private companion object {
        const val PROPERTY = "quic.qlog.dir"
    }
}
