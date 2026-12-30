package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.outcome.End
import com.ditchoom.outcome.Retry
import com.ditchoom.outcome.retry
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.asEnd
import com.ditchoom.quic.quiche.core.life.PeerKnown
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.knownByCheck
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.quic.trust.ServerCertVerdict
import com.ditchoom.quic.trust.ServerCertVerifier
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.TlsAlert
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A TLS 1.3 server refuses a client's certificate only after the client's connect returned: over a real loopback socket, the open
 * connection ends as that refusal, and a stream of it for good, as an open TCP link does. Any other alert is the server's close.
 */
class CoreClientCertificateRefusedTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aServerThatRefusesOurCertificateAfterTheConnectEndsTheConnectionForGood() {
        val end = endAfter(alert = 116, checking)
        assertEquals(TlsAlert.CertificateRequired, assertIs<QuicConnectionEnd.Refused.Certificate.Ours>(end).alert)
        assertEquals<Retry>(Retry.NotAsIs, assertIs<End.Lost>(end.asEnd()).kind.retry)
    }

    @Test
    fun anyOtherAlertOfTheServerIsItsClose() {
        val end = endAfter(alert = 80, checking)
        assertIs<QuicConnectionEnd.Closed.ByPeer.Protocol>(end)
        assertIs<End.PeerClosed>(end.asEnd())
    }

    /** A client that asked for no check knows nobody: the same alert is the peer's close, which ends no session. */
    @Test
    fun withoutACheckTheSameAlertIsThePeersClose() {
        val end = endAfter(alert = 116, coreTestOptions)
        assertIs<QuicConnectionEnd.Closed.ByPeer.Protocol>(end)
        assertIs<End.PeerClosed>(end.asEnd())
    }

    /** Any check the options ask for makes the server known, and only that. */
    @Test
    fun aServerIsKnownOnlyByACheckTheOptionsAskFor() {
        assertEquals(PeerKnown.NotChecked, knownByCheck(coreTestOptions))
        assertEquals(PeerKnown.ServerChecked, knownByCheck(checking))
        assertEquals(PeerKnown.ServerChecked, knownByCheck(coreTestOptions.withCertificateCheck(QuicCertificateCheck.Required.Default)))
    }

    private val checking =
        coreTestOptions.withCertificateCheck(
            QuicCertificateCheck.VerifiersOnly.of(
                ServerCertVerifier {
                    ServerCertVerdict.Trusted
                },
            ),
        )

    /** How a client's open connection ends when its server closes it with [alert] once the connect returned. */
    private fun endAfter(
        alert: Int,
        options: QuicClientOptions,
    ): QuicConnectionEnd {
        lateinit var end: QuicConnectionEnd
        recordedBlocking {
            val connected = CompletableDeferred<Unit>()
            withCoreServer(
                realClock,
                onConnection = { connection ->
                    connected.await()
                    connection.abandon(QuicError.CryptoError(alert))
                    // A hang guard: the connection ends by its own close.
                    val closed = withTimeout(30.seconds) { connection.state.first { it is ConnectionPhase.Closed } }
                    check(closed is ConnectionPhase.Closed)
                },
            ) { server ->
                val connection = connectCore(realClock, server.port, loops = loops, options = options).connection
                connected.complete(Unit)
                val closed = withTimeout(30.seconds) { connection.state.first { it is ConnectionPhase.Closed } }
                end = assertIs<ConnectionPhase.Closed>(closed).end
            }
        }
        return end
    }
}
