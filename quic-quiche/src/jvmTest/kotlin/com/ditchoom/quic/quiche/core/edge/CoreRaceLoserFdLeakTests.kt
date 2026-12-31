package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.leakkit.leaked
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicCandidateLoss
import com.ditchoom.quic.QuicCandidateRace
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.quiche.OpenHandleMeter
import com.ditchoom.quic.quiche.candidatesDial
import com.ditchoom.quic.quiche.connectQuicOnCore
import com.ditchoom.quic.quiche.core.conn.Ledgers
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.trust.LeafPins
import com.ditchoom.quic.trust.PeerCertificate
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.ConnectPacing
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.Cost)

/**
 * A candidate that loses a connect race returns everything it took.
 *
 * Every connect but one in a race ends in a way no single connect does: cancelled while handshaking, or established and
 * then closed because another candidate answered first. Each has opened its UDP socket, and nothing but the core's teardown
 * of that stage gives it back. Two live peers, so both candidates really establish and the loser is a whole live
 * connection; [ConnectPacing.Simultaneous] so they establish together.
 *
 * [FirstFlightGate] makes "both candidates are live" a fact rather than a likelihood: a relay in front of each server holds
 * every candidate's datagrams until both have sent one, so neither handshake can finish before the other candidate has opened
 * its socket, however the attempts are scheduled. A race whose loser never opened a socket exercises nothing here, and is
 * reported as such.
 *
 * What is counted is what the process and the peers can see, not `close()` calls: a counter reports what it is given, and
 * the defect class is a path that never reaches the call. The servers' accepted connections must all end (the client's
 * close reached them; its idle timeout is far longer than the measurement), and the process's sockets must not grow.
 */
class CoreRaceLoserFdLeakTests {
    @Test
    fun theLosingCandidateOfEveryRaceGivesItsSocketBack() =
        recordedBlocking {
            twoServersOneCertificate { _, ports ->
                measuringRaces(ports, quiet) { outcome ->
                    assertNothingLeft(outcome, "a losing candidate")
                }
            }
        }

    /**
     * The same measurement with the peer authenticated by certificate hash, the peer-to-peer mode. Verification reads the
     * peer's certificate after the handshake completes and before the connection is handed back: the one moment a losing
     * candidate can be cancelled while owning a fully established connection.
     */
    @Test
    fun aPinnedPeerLosingARaceAlsoGivesItsSocketBack() =
        recordedBlocking {
            twoServersOneCertificate { certificate, ports ->
                val pinned = quiet.withCertificateCheck(QuicCertificateCheck.PinnedOnly.of(LeafPins.AnyOf.of(certificate.hash)))
                measuringRaces(ports, pinned) { outcome ->
                    assertNothingLeft(outcome, "a losing candidate cancelled while verifying the peer's certificate")
                }
            }
        }

    /** Every connection a server accepted, in the order they arrived. */
    private val accepted = ConcurrentLinkedQueue<CoreConnection>()

    private fun assertNothingLeft(
        outcome: Measured,
        who: String,
    ) {
        assertEquals(0, outcome.openAtThePeer, "$who left connections open at the peer after $RACES races")
        assertTrue(outcome.leaked <= MAX_TOLERATED, "$who leaks sockets: $RACES races left ${outcome.leaked} behind (${outcome.counts})")
    }

    private suspend fun twoServersOneCertificate(body: suspend (PeerCertificate, List<Int>) -> Unit) {
        mint().use { certificate ->
            withMintedCoreServer(realClock, certificate, onConnection = { connection ->
                accepted += connection
                awaitCancellation()
            }) { first ->
                withMintedCoreServer(realClock, certificate, onConnection = { connection ->
                    accepted += connection
                    awaitCancellation()
                }) { second ->
                    body(certificate, listOf(first, second))
                }
            }
        }
    }

    private class Measured(
        val before: OpenHandleMeter.Handles,
        val after: OpenHandleMeter.Handles,
        val openAtThePeer: Int,
    ) {
        val leaked: Long get() = after.leakedSince(before)
        val counts: String get() = "before=$before after=$after"
    }

    private suspend fun measuringRaces(
        serverPorts: List<Int>,
        options: QuicClientOptions,
        check: (Measured) -> Unit,
    ) {
        FirstFlightGate(serverPorts).use { gate ->
            val peer =
                candidatesDial(
                    gate.ports.map { SocketAddress(IpAddress("127.0.0.1"), Port(it)) },
                    identity = "localhost",
                )
            val transport = TransportConfig.Default.leaked().withConnectPacing(ConnectPacing.Simultaneous)
            // The endpoint's own tallies: every race below runs under them, so they hold nothing of another test's sockets.
            val ledgers = Ledgers()
            // Pays for the quiche dlopen, the pools and the loop threads before the baseline, so none is read as a leak.
            repeat(WARMUP_RACES) { withContext(ledgers) { race(gate, peer, options, transport) } }
            // The warm-up's sockets are closed by their loops after the races returned: the ledger says when each is.
            awaitLinksClosed(ledgers)
            val before = openHandles()
            val notLive =
                (1..RACES).mapNotNull { n ->
                    withContext(
                        ledgers,
                    ) { race(gate, peer, options, transport) }.takeUnless { it.hadOpenedItsSocket() }?.let { "race $n: $it" }
                }
            assertEquals(emptyList<String>(), notLive, "every race must have had two live candidates for the measurement to mean anything")
            check(Measured(before, settledAfter(ledgers), settledAtThePeer()))
        }
    }

    /** One race, gated so both candidates are live before either can win; how its loser lost. */
    private suspend fun race(
        gate: FirstFlightGate,
        peer: Dial,
        options: QuicClientOptions,
        transport: TransportConfig,
    ): QuicCandidateLoss {
        gate.arm()
        val connected = assertIs<QuicConnect.Connected<QuicConnection>>(connectQuicOnCore(peer, options, transport, 20.seconds))
        val loss = assertIs<QuicCandidateRace.Raced>(connected.race).lost.single()
        connected.value.abort(QuicAppErrorCode(0))
        assertTrue(gate.opened, "the race finished without both candidates' first flights reaching the gate: $loss")
        return loss
    }

    private fun QuicCandidateLoss.hadOpenedItsSocket(): Boolean =
        this is QuicCandidateLoss.ClosedAsLate || this is QuicCandidateLoss.Abandoned

    /**
     * How many accepted connections are still open once the peers saw their clients close: each is awaited by its own end, the
     * event the connection publishes. The clients' idle timeout is far longer, so a connection nobody closed is still open when
     * [HANG_GUARD] ends; the guard bounds a hang, it is not a pace.
     */
    private suspend fun settledAtThePeer(): Int {
        withTimeoutOrNull(HANG_GUARD) { accepted.forEach { it.edge.closed.await() } }
        return accepted.count { it.end() is EdgeEnd.Open }
    }

    private fun openHandles(): OpenHandleMeter.Handles = OpenHandleMeter.forThisProcess().openHandles()

    /** Suspends until every socket [ledgers] counted is closed; [HANG_GUARD] only bounds a socket nobody closes. */
    private suspend fun awaitLinksClosed(ledgers: Ledgers) {
        withTimeoutOrNull(HANG_GUARD) { ledgers.links.sockets.first { it == 0 } }
    }

    /**
     * The handles after the races. A closed socket's descriptor is released by its loop's next selection: the library counts each
     * close as it ends (the endpoint's ledger), so the handles are read once every close that began has ended, not until a clock says.
     */
    private suspend fun settledAfter(ledgers: Ledgers): OpenHandleMeter.Handles {
        awaitLinksClosed(ledgers)
        assertEquals(0, ledgers.links.sockets.value, "the races' own sockets are all closed")
        return openHandles()
    }

    private companion object {
        const val WARMUP_RACES = 4

        /** An idle timeout far past the measurement, so a connection nobody closed holds its socket the whole window. */
        val quiet = coreTestOptions.withIdleTimeout((IdleTimeout.After.of(60.seconds) as IdleTimeout.After.Made.Ok).timeout)

        /** Enough that a one-socket-per-race leak is clear of the tolerance. */
        const val RACES = 8

        /** The measured delta is 0; the tolerance absorbs an unrelated descriptor the JVM may open. */
        const val MAX_TOLERATED = 4L
        val HANG_GUARD = 60.seconds
    }
}
