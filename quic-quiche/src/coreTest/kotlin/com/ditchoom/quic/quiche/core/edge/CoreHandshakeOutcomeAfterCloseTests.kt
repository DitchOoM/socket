package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicFullHandshakeReason
import com.ditchoom.quic.QuicResumptionOutcome
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * A core connection still says how its handshake went once the peer has closed it: a block that reads
 * `resumption` or `applicationProtocol` after a server that replied and returned must not find the state `Closed`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CoreHandshakeOutcomeAfterCloseTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)

    @Test
    fun theHandshakeOutcomeIsReadableAfterThePeerClosed() =
        VirtualPair.with(options) { pair ->
            val serverSide = pair.accept()
            launch { serverSide.close(QuicError.NoError) }
            pair.runUntil { pair.client.connection.state.value is ConnectionPhase.Closed }
            val connection = pair.client.connection
            assertIs<ConnectionPhase.Closed>(connection.state.value)
            assertEquals(
                QuicResumptionOutcome.FullHandshake(QuicFullHandshakeReason.NoTicketOffered),
                connection.resumption,
                "the outcome the handshake settled, read after the peer closed",
            )
            assertEquals(ApplicationProtocol("test"), connection.applicationProtocol)
        }
}
