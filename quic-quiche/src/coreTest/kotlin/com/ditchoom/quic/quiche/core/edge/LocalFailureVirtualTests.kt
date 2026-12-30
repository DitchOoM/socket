package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.quiche.core.conn.CallerPlace
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.conn.Inside
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A connection the core ends for a failure of its own tells its peer, on a real core client and server over a 60 ms
 * round trip, on virtual time: the peer ends by the close, with INTERNAL_ERROR, within a round trip, not at its idle
 * timeout.
 */
class LocalFailureVirtualTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)

    @Test
    fun workThatThrowsInsideAConnectionEndsItAndThePeerIsToldWithInternalError() =
        VirtualPair.with(options) { pair ->
            val serverSide = pair.accept()
            val asked = pair.now()
            pair.client.parts.conn
                .submit(Throws(), CallerPlace.HandToLoop)
            pair.runUntil { serverSide.end() is EdgeEnd.Ended }
            assertIs<ConnEnd.ProcessingFailed>(assertIs<EdgeEnd.Ended>(pair.client.connection.end()).end)
            val end = assertIs<ConnEnd.ByPeerTransport>(assertIs<EdgeEnd.Ended>(serverSide.end()).end)
            assertEquals(INTERNAL_ERROR, end.error.code, "INTERNAL_ERROR, nothing more")
            assertTrue(pair.now() - asked < 1.seconds.inWholeNanoseconds, "told within a round trip: ${(pair.now() - asked) / MS} ms")
        }

    /** Work that throws inside the connection. */
    private class Throws : ConnWork() {
        override fun run(inside: Inside): Unit = throw IllegalStateException()

        override fun gone(end: ConnEnd) = Unit
    }

    private companion object {
        const val MS = 1_000_000L
        const val INTERNAL_ERROR = 0x1L
    }
}
