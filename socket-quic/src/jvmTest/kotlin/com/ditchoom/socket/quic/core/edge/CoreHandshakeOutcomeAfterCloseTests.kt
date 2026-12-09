package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.ApplicationProtocol
import com.ditchoom.socket.quic.IdleTimeout
import com.ditchoom.socket.quic.PeerVerification
import com.ditchoom.socket.quic.PmtuDiscovery
import com.ditchoom.socket.quic.QuicError
import com.ditchoom.socket.quic.QuicFullHandshakeReason
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.QuicResumptionOutcome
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
        QuicOptions(
            applicationProtocols = listOf(ApplicationProtocol("test")),
            peerVerification = PeerVerification.Skipped,
            idleTimeout = IdleTimeout.After(30.seconds),
            pmtuDiscovery = PmtuDiscovery.Off,
        )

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
