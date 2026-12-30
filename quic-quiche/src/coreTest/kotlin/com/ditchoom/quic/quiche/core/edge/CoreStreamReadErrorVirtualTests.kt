package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.QuicStreamReadError
import com.ditchoom.quic.QuicStreamReadException
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.StreamRecvStep
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * A quiche stream error that is not a peer reset fails the read as a typed failure carrying the stream and quiche's code,
 * on a real core client whose quiche answers one stream's reads with an error: never an end, never a reset.
 */
class CoreStreamReadErrorVirtualTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)

    /** The client's quiche, answering reads of [failing] with [code] while [code] is not zero. */
    private class FailingReads {
        var failing = QuicStreamId(0L)
        var code = 0

        fun around(real: QuicheApi): QuicheApi =
            object : QuicheApi by real {
                override fun connStreamRecvStep(
                    conn: QuicheConn,
                    streamId: QuicStreamId,
                    buf: Long,
                    bufLen: Int,
                ): StreamRecvStep =
                    if (code != 0 && streamId == failing) {
                        StreamRecvStep.error(code)
                    } else {
                        real.connStreamRecvStep(conn, streamId, buf, bufLen)
                    }
            }
    }

    @Test
    fun aQuicheStreamErrorFailsTheReadTypedNotAsAnEnd() =
        VirtualPair.with(options, clientApi = FailingReads().also { faults = it }::around) { pair ->
            val stream = pair.client.connection.openStream()
            faults.failing = stream.streamId
            faults.code = QUICHE_ERR_INVALID_STREAM_STATE
            var failure: Throwable? = null
            launch { failure = runCatching { stream.read(1.hours) }.exceptionOrNull() }
            pair.runUntil { failure != null }
            val read = assertIs<QuicStreamReadException>(failure, "a quiche stream error must not read as a clean end: $failure")
            assertEquals(QuicStreamReadError.InvalidStreamState, read.error)
            assertEquals(stream.streamId, read.streamId)
        }

    @Test
    fun anUnknownQuicheCodeKeepsItsRawValue() =
        VirtualPair.with(options, clientApi = FailingReads().also { faults = it }::around) { pair ->
            val stream = pair.client.connection.openStream()
            faults.failing = stream.streamId
            faults.code = FLOW_CONTROL
            var failure: Throwable? = null
            launch { failure = runCatching { stream.read(1.hours) }.exceptionOrNull() }
            pair.runUntil { failure != null }
            assertEquals(QuicStreamReadError.Quiche(FLOW_CONTROL), assertIs<QuicStreamReadException>(failure).error)
        }

    private lateinit var faults: FailingReads

    private companion object {
        /** quiche's INVALID_STREAM_STATE. */
        const val QUICHE_ERR_INVALID_STREAM_STATE = -7

        /** FLOW_CONTROL: not a documented stream_recv code. */
        const val FLOW_CONTROL = -11
    }
}
