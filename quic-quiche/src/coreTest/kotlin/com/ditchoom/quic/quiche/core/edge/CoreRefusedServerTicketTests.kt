@file:OptIn(com.ditchoom.transport.tls.InsecureTlsApi::class) // a verifier alone decides

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.leakkit.leaked
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.candidatesDial
import com.ditchoom.quic.quiche.connectQuicOnCore
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.serveQuicOnCore
import com.ditchoom.quic.session.QuicSessionCache
import com.ditchoom.quic.session.QuicSessionKey
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.quic.session.QuicSessionTicket
import com.ditchoom.quic.session.QuicSessionTicketState
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TrustFailure
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.ServerCertVerdict
import com.ditchoom.transport.tls.ServerCertVerifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A client keeps no session ticket from a server its check refused: a ticket that arrives while the check runs is held,
 * and kept only once the server passed.
 */
class CoreRefusedServerTicketTests {
    @Test
    fun aTicketFromAServerTheCheckRefusedIsNeverKept() =
        recordedBlocking {
            val cache = RecordingCache()
            val connect = connectWith(cache, ServerCertVerdict.Rejected("not our server"))
            val failed = assertIs<QuicConnect.Failed>(connect, "a refused server does not connect")
            assertIs<TrustFailure.Chain>(assertIs<QuicConnectionEnd.Refused.Certificate.Theirs>(failed.end).refusal)
            assertNull(withTimeoutOrNull(SETTLE) { cache.kept.receive() }, "a refused server's ticket was kept")
        }

    @Test
    fun aTicketThatArrivedWhileTheCheckRanIsKeptOnceTheServerPassed() =
        recordedBlocking {
            val cache = RecordingCache()
            assertIs<QuicConnect.Connected<Unit>>(connectWith(cache, ServerCertVerdict.Trusted))
            withTimeout(WAIT) { cache.kept.receive() }
            Unit
        }

    /** Connects with a verifier that answers [verdict] once the server's ticket has had time to arrive. */
    private suspend fun CoroutineScope.connectWith(
        cache: RecordingCache,
        verdict: ServerCertVerdict,
    ): QuicConnect<Unit> {
        val listener =
            assertIs<QuicServe.Serving<QuicListener<QuicConnection>>>(
                serveQuicOnCore(
                    BindTo.at(IpAddress(LOOPBACK), LocalPort.Ephemeral),
                    platformTlsConfig(),
                    coreTestOptions.forServer(),
                    memory = leakedMemory(),
                ),
            ).value
        val serving = launch { listener.serve { awaitEnd() } }
        try {
            val options =
                coreTestOptions
                    .withSessionStore(QuicSessionStore.Supplied(cache))
                    .withCertificateCheck(
                        CertificateCheck.VerifiersOnly.of(
                            ServerCertVerifier {
                                delay(TICKET_TIME)
                                verdict
                            },
                        ),
                    )
            val peer = candidatesDial(listOf(SocketAddress(IpAddress(LOOPBACK), Port(listener.port.number))), "localhost")
            return connectQuicOnCore(peer, options, TransportConfig.Default.leaked(), WAIT) { }
        } finally {
            serving.cancel()
            listener.closeAll()
        }
    }

    /** An app's store that keeps nothing and reports every ticket it is asked to keep. */
    private class RecordingCache : QuicSessionCache {
        val kept = Channel<QuicSessionTicket>(Channel.UNLIMITED)

        override suspend fun take(server: QuicSessionKey): QuicSessionTicketState = QuicSessionTicketState.NotIssued

        override suspend fun keep(
            server: QuicSessionKey,
            ticket: QuicSessionTicket,
        ) {
            kept.trySend(ticket)
        }

        override suspend fun restore(
            server: QuicSessionKey,
            ticket: QuicSessionTicket,
        ) = Unit
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        val WAIT: Duration = 10.seconds

        /** Many loopback round trips: the server's ticket arrives while the check still runs. */
        val TICKET_TIME: Duration = 500.milliseconds

        /** How long a kept ticket is waited for after the refusal: the store keeps on a background dispatcher. */
        val SETTLE: Duration = 1.seconds
    }
}
