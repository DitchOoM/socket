package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.IpFamily
import com.ditchoom.socket.ResolvedAddress
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.quic.QuicConnect
import com.ditchoom.socket.quic.QuicConnectionEnd
import com.ditchoom.socket.quic.QuicEndpoint
import com.ditchoom.socket.quic.QuicListener
import com.ditchoom.socket.quic.QuicPeer
import com.ditchoom.socket.quic.QuicServe
import com.ditchoom.socket.quic.QuicSessionCache
import com.ditchoom.socket.quic.QuicSessionKey
import com.ditchoom.socket.quic.QuicSessionStore
import com.ditchoom.socket.quic.QuicSessionTicket
import com.ditchoom.socket.quic.QuicSessionTicketState
import com.ditchoom.socket.quic.ServerCertVerdict
import com.ditchoom.socket.quic.ServerCertVerifier
import com.ditchoom.socket.quic.ServerCertificateRefusal
import com.ditchoom.socket.quic.connectQuicOnCore
import com.ditchoom.socket.quic.core.testing.coreTest
import com.ditchoom.socket.quic.core.testing.platformTlsConfig
import com.ditchoom.socket.quic.serveQuicOnCore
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
        coreTest("CoreRefusedServerTicketTests.aTicketFromAServerTheCheckRefusedIsNeverKept") {
            val cache = RecordingCache()
            val connect = connectWith(cache, ServerCertVerdict.Rejected("not our server"))
            val failed = assertIs<QuicConnect.Failed>(connect, "a refused server does not connect")
            assertIs<ServerCertificateRefusal.Chain>(assertIs<QuicConnectionEnd.ServerCertificateRefused>(failed.end).refusal)
            assertNull(withTimeoutOrNull(SETTLE) { cache.kept.receive() }, "a refused server's ticket was kept")
        }

    @Test
    fun aTicketThatArrivedWhileTheCheckRanIsKeptOnceTheServerPassed() =
        coreTest("CoreRefusedServerTicketTests.aTicketThatArrivedWhileTheCheckRanIsKeptOnceTheServerPassed") {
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
        val listener = assertIs<QuicServe.Serving<QuicListener>>(serveQuicOnCore(0, LOOPBACK, platformTlsConfig(), coreTestOptions)).value
        val serving = launch { listener.handleConnections { it.awaitEnd() } }
        try {
            val options =
                coreTestOptions.copy(
                    sessionStore = QuicSessionStore.Supplied(cache),
                    serverCertVerifiers =
                        listOf(
                            ServerCertVerifier {
                                delay(TICKET_TIME)
                                verdict
                            },
                        ),
                )
            val peer = QuicPeer.Candidates(listOf(QuicEndpoint(ResolvedAddress(LOOPBACK, IpFamily.V4), listener.port)), "localhost")
            return connectQuicOnCore(peer, options, TransportConfig(), WAIT) { }
        } finally {
            serving.cancel()
            listener.close()
        }
    }

    /** An app's store that keeps nothing and reports every ticket it is asked to keep. */
    private class RecordingCache : QuicSessionCache {
        val kept = Channel<QuicSessionTicket>(Channel.UNLIMITED)

        override fun take(server: QuicSessionKey): QuicSessionTicketState = QuicSessionTicketState.NotIssued

        override fun keep(
            server: QuicSessionKey,
            ticket: QuicSessionTicket,
        ) {
            kept.trySend(ticket)
        }

        override fun restore(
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
