package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.ConnectPacing
import com.ditchoom.socket.IpFamily
import com.ditchoom.socket.ResolvedAddress
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.quic.OpenHandleMeter
import com.ditchoom.socket.quic.PeerCertificate
import com.ditchoom.socket.quic.QuicCandidateLoss
import com.ditchoom.socket.quic.QuicCandidateRace
import com.ditchoom.socket.quic.QuicCloseChoice
import com.ditchoom.socket.quic.QuicConnect
import com.ditchoom.socket.quic.QuicConnection
import com.ditchoom.socket.quic.QuicEndpoint
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.QuicPeer
import com.ditchoom.socket.quic.SelectorDatagramRelay
import com.ditchoom.socket.quic.connectQuicOnCore
import com.ditchoom.socket.quic.core.testing.coreTest
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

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
        coreTest("CoreRaceLoserFdLeakTests.theLosingCandidateOfEveryRaceGivesItsSocketBack") {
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
        coreTest("CoreRaceLoserFdLeakTests.aPinnedPeerLosingARaceAlsoGivesItsSocketBack") {
            twoServersOneCertificate { certificate, ports ->
                val pinned = quiet.copy(serverCertificateHashes = listOf(certificate.hash))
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
            withMintedCoreServer(certificate, onConnection = { connection ->
                accepted += connection
                awaitCancellation()
            }) { first ->
                withMintedCoreServer(certificate, onConnection = { connection ->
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
        options: QuicOptions,
        check: (Measured) -> Unit,
    ) {
        FirstFlightGate(serverPorts).use { gate ->
            val peer =
                QuicPeer.Candidates(
                    gate.ports.map { QuicEndpoint(ResolvedAddress("127.0.0.1", IpFamily.V4), it) },
                    serverName = "localhost",
                )
            val transport = TransportConfig(connectPacing = ConnectPacing.Simultaneous)
            // Pays for the quiche dlopen, the pools and the loop threads before the baseline, so none is read as a leak.
            repeat(WARMUP_RACES) { race(gate, peer, options, transport) }
            delay(SETTLE)
            val before = openHandles()
            val notLive =
                (1..RACES).mapNotNull { n ->
                    race(gate, peer, options, transport).takeUnless { it.hadOpenedItsSocket() }?.let { "race $n: $it" }
                }
            assertEquals(emptyList<String>(), notLive, "every race must have had two live candidates for the measurement to mean anything")
            check(Measured(before, settledAfter(before), settledAtThePeer()))
        }
    }

    /** One race, gated so both candidates are live before either can win; how its loser lost. */
    private suspend fun race(
        gate: FirstFlightGate,
        peer: QuicPeer,
        options: QuicOptions,
        transport: TransportConfig,
    ): QuicCandidateLoss {
        gate.arm()
        val connected = assertIs<QuicConnect.Connected<QuicConnection>>(connectQuicOnCore(peer, options, transport, 20.seconds))
        val loss = assertIs<QuicCandidateRace.Raced>(connected.race).lost.single()
        connected.value.close(QuicCloseChoice.Immediate())
        assertTrue(gate.opened, "the race finished without both candidates' first flights reaching the gate: $loss")
        return loss
    }

    private fun QuicCandidateLoss.hadOpenedItsSocket(): Boolean =
        this is QuicCandidateLoss.ClosedAsLate || this is QuicCandidateLoss.Abandoned

    /**
     * How many accepted connections are still open once the peers have had [SETTLE_BOUND] to see their clients close. The
     * clients' idle timeout is far longer, so a connection nobody closed is still open here; the bound is a hang guard.
     */
    private suspend fun settledAtThePeer(): Int {
        val started = TimeSource.Monotonic.markNow()
        var open = accepted.count { it.end() is EdgeEnd.Open }
        while (open > 0 && started.elapsedNow() < SETTLE_BOUND) {
            delay(SETTLE)
            open = accepted.count { it.end() is EdgeEnd.Open }
        }
        return open
    }

    private fun openHandles(): OpenHandleMeter.Handles = OpenHandleMeter.forThisProcess().openHandles()

    /**
     * The handles after the races. A closed socket's descriptor is released by its loop's next selection, so the count is
     * read until the leak is within tolerance; [SETTLE_BOUND] is a hang guard, not a pace.
     */
    private suspend fun settledAfter(before: OpenHandleMeter.Handles): OpenHandleMeter.Handles {
        val started = TimeSource.Monotonic.markNow()
        var after = openHandles()
        while (after.leakedSince(before) > MAX_TOLERATED && started.elapsedNow() < SETTLE_BOUND) {
            delay(SETTLE)
            after = openHandles()
        }
        return after
    }

    private companion object {
        const val WARMUP_RACES = 4

        /** An idle timeout far past the measurement, so a connection nobody closed holds its socket the whole window. */
        val quiet = coreTestOptions.copy(idleTimeout = 60.seconds)

        /** Enough that a one-socket-per-race leak is clear of the tolerance. */
        const val RACES = 8

        /** The measured delta is 0; the tolerance absorbs an unrelated descriptor the JVM may open. */
        const val MAX_TOLERATED = 4L
        val SETTLE = 100.milliseconds
        val SETTLE_BOUND = 3.seconds
    }
}

/**
 * One relay in front of each server, holding every candidate's datagrams from [arm] until each candidate has sent at least
 * one, then releasing them all at once. Once open it is a plain pass-through, so the handshakes still race each other.
 */
private class FirstFlightGate(
    serverPorts: List<Int>,
) : AutoCloseable {
    private val lock = Any()
    private val relays = ArrayList<SelectorDatagramRelay>(serverPorts.size)
    private val held = List(serverPorts.size) { ArrayList<ByteArray>() }
    private val heard = BooleanArray(serverPorts.size)
    private var armed = false

    init {
        serverPorts.forEachIndexed { index, port ->
            relays +=
                SelectorDatagramRelay(
                    serverPort = port,
                    maxDatagram = MAX_DATAGRAM,
                    onClientToServer = { buf, _ -> fromCandidate(index, buf) },
                    onServerToClient = { buf, _ -> relays[index].writeToClient(buf) },
                )
        }
        relays.forEach { it.start() }
    }

    /** Where the candidates are dialled, in server order. */
    val ports: List<Int> = relays.map { it.proxyPort }

    /** Whether every candidate has been heard from since the last [arm]. */
    val opened: Boolean get() = synchronized(lock) { !armed }

    /** Close the gate for the next race. */
    fun arm() =
        synchronized(lock) {
            armed = true
            heard.fill(false)
            held.forEach { it.clear() }
        }

    // On each relay's own pump thread, under the lock throughout so a datagram passed straight through can never
    // overtake one being released from another thread.
    private fun fromCandidate(
        index: Int,
        buf: ByteBuffer,
    ) = synchronized(lock) {
        if (!armed) {
            relays[index].writeToServer(buf)
            return@synchronized
        }
        held[index] += ByteArray(buf.remaining()).also { buf.get(it) }
        heard[index] = true
        if (heard.all { it }) {
            armed = false
            held.forEachIndexed { i, datagrams ->
                datagrams.forEach { relays[i].writeToServerBytes(it) }
                datagrams.clear()
            }
        }
    }

    override fun close() = relays.forEach { it.close() }

    private companion object {
        const val MAX_DATAGRAM = 65_535
    }
}
