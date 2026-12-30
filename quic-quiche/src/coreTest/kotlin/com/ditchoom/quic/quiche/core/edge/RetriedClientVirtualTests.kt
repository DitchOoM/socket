package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.HandshakePolicy
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.quiche.core.demux.AdmissionBounds
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.quic.tuning.HandshakePacing
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * A server that answered a client's first Initial with a Retry while busy is calm when it reads the copy the client's timer
 * sent, and starts a connection for it; the client then takes the Retry. That connection ends, and the client completes its
 * handshake with the one its token started. Real quiche both ends, one virtual clock.
 */
class RetriedClientVirtualTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(120.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withHandshakePolicy(HandshakePolicy.UntilClosed)
            .withHandshakePacing(HandshakePacing.Rfc9002)

    @Test
    fun theConnectionOfACopyEndsOnceTheClientTookTheRetryAndTheHandshakeCompletes() =
        VirtualPair.with(
            options,
            start = PairStart.Started,
            // Busy from one unfinished handshake on, calm with none.
            serverConfig = { ServerConfig(admission = AdmissionBounds(perPass = 4, inProgress = 4), clocks = it) },
            serverOptions = { it.withIdleTimeout((IdleTimeout.After.of(SERVER_IDLE) as IdleTimeout.After.Made.Ok).timeout) },
        ) { pair ->
            val counts = pair.server.counts
            pair.runUntil { counts.accepted == 1L }
            // That client is gone without a word, and the next one meets a busy server. It hears nothing of it for now.
            pair.reconnect(options)
            pair.hold(End.Server)
            pair.runUntil { counts.retriesSent == 1L }
            assertEquals(1L, counts.accepted, "the first client's")

            // The first one's handshake times out, the server is calm, and the second client's timer sends its Initial again.
            pair.runUntil(within = 60.seconds) { counts.accepted == 2L }
            assertEquals(0L, counts.leftForRetry)
            pair.releaseFirst(End.Server)
            pair.runUntil(within = 60.seconds) { counts.accepted == 3L }
            assertEquals(1L, counts.leftForRetry, "the client came with the Retry's token")
            pair.release(End.Server)
            pair.runUntil(within = 60.seconds) { pair.client.connection.state.value is ConnectionPhase.Established }

            assertEquals(1, pair.server.parts.connections, "one client, one connection")
            assertEquals(3L, counts.accepted)
            pair.runFor(SERVER_IDLE / 2)
            assertEquals(1, pair.server.parts.connections)
        }

    private companion object {
        val SERVER_IDLE = 5.seconds
    }
}
