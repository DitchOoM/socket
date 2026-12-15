package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.HalfCloseable
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.read
import com.ditchoom.transport.ApplicationProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The address a server sees its client at changes during the handshake, as a NAT rebinding or a phone's new network does,
 * and what the server before the handshake is confirmed receives, answers and sends.
 *
 * RFC 9000 §9: "The design of QUIC relies on endpoints retaining a stable address for the duration of the handshake." A
 * server follows a changed address only on its highest-numbered non-probing packet once connected (§9.3). Before that, a
 * long-header packet belongs to the connection's first path, as in quiche, and, as in quic-go's server, the connection's
 * replies stay on the address its handshake began on (ngtcp2's server drops such a packet). Answering a new address from a
 * handshake packet would let one off-path copy of a client's Initial point the server's flight at any address (§8.1: "servers
 * MUST NOT send more than three times as many bytes as the number of bytes they have received" before validating it), so a
 * handshake interrupted by the change at the server's side does not complete; a change once the server's flight is home is
 * followed after the handshake like any other (§9.3).
 */
class HandshakeRebindVirtualTests {
    private val options =
        QuicOptions(
            applicationProtocols = listOf(ApplicationProtocol("test")),
            peerVerification = PeerVerification.Skipped,
            idleTimeout = IdleTimeout.After(30.seconds),
            pmtuDiscovery = PmtuDiscovery.Off,
        )

    private enum class At { AfterFirstInitial, AfterServerFlightSent, AfterClientHandshakeFlight, AfterClientHandshakeFlightLost }

    private enum class Change { Host, Port }

    /** What the server's side of the link saw, and what quiche made of it. */
    private class Observed(
        val old: PathKey,
        val moved: PathKey,
        val established: Boolean,
        val received: List<VirtualPair.Hop>,
        val replied: List<VirtualPair.Hop>,
        val serverPaths: Int,
        val echoed: Int,
        /** Passes both loops made, over [stalledFor] of virtual time once the handshake could no longer complete. */
        val stalledPasses: Long,
        val stalledFor: Duration,
        /** How many times the server's quiche connection was freed by the end of the stalled window. */
        val serverFreed: Int,
    ) {
        fun rx(at: PathKey) = received.filter { it.address == at }.sumOf { it.size }

        fun tx(at: PathKey) = replied.filter { it.address == at }.sumOf { it.size }

        fun datagramsFrom(at: PathKey) = received.count { it.address == at }

        override fun toString() =
            "established=$established rxOld=${rx(old)} rxNew=${rx(moved)}/${datagramsFrom(moved)} " +
                "txOld=${tx(old)} txNew=${tx(moved)} serverPaths=$serverPaths echoed=$echoed " +
                "stalledPasses=$stalledPasses/$stalledFor serverFreed=$serverFreed"
    }

    private fun run(
        at: At,
        change: Change,
        echo: Boolean = false,
    ): Observed {
        val server = ServerConn()
        lateinit var seen: Observed
        VirtualPair.with(options, start = PairStart.Started, serverApi = { server.over(it) }) { pair ->
            val old = pair.clientAddress()
            when (at) {
                At.AfterFirstInitial -> pair.runUntil { pair.sentBy(End.Client).isNotEmpty() }
                At.AfterServerFlightSent -> pair.runUntil { pair.sentBy(End.Server).isNotEmpty() }
                At.AfterClientHandshakeFlight, At.AfterClientHandshakeFlightLost -> pair.runUntil { pair.clientRecvs > 0 }
            }
            val moved =
                when (change) {
                    Change.Host -> old.copy(lo = old.lo + 9)
                    Change.Port -> old.copy(port = old.port + 7)
                }
            pair.unbound += old
            pair.natSees = { moved }
            if (at == At.AfterServerFlightSent) pair.loseInFlight(End.Server)
            if (at == At.AfterClientHandshakeFlightLost) pair.loseInFlight(End.Client)
            val accepted = async { runCatching { pair.accept() }.getOrNull() }
            val established =
                runCatching {
                    pair.runUntil(within = 5.seconds) { pair.client.connection.state.value is ConnectionPhase.Established }
                }.isSuccess
            var echoed = 0
            if (echo && established) {
                pair.runFor(1.seconds)
                val serverSide = accepted.await()!!
                launch { runCatching { while (true) echoOne(serverSide) } }
                launch { echoed = echoOnce(pair) }
                pair.runUntil(within = 5.seconds) { echoed > 0 }
            }
            pair.runFor(1.seconds)
            val passesBefore = pair.passes
            val timeBefore = pair.now()
            if (!established) pair.runFor(STALLED_LIFE, passBudget = MAX_PASSES_PER_STALLED_SECOND * STALLED_LIFE.inWholeSeconds)
            val stalledFor = (pair.now() - timeBefore).nanoseconds
            val stalledPasses = pair.passes - passesBefore
            seen =
                Observed(
                    old,
                    moved,
                    established,
                    pair.receivedAtServer.toList(),
                    pair.repliedTo.toList(),
                    (0L until 4L).count { server.pathStats(it) != null },
                    echoed,
                    stalledPasses,
                    stalledFor,
                    server.freed,
                )
            accepted.cancel()
        }
        return seen
    }

    /** Before the handshake is confirmed the server's replies stay on the address it began on and never exceed 3x what it got there. */
    private fun assertUnconfirmedServerStaysPut(
        seen: Observed,
        what: String,
    ) {
        assertTrue(seen.datagramsFrom(seen.moved) > 0, "$what: the client's retransmissions from the new address reached the server: $seen")
        assertEquals(0, seen.tx(seen.moved), "$what: the server answered an address its handshake did not begin on: $seen")
        assertEquals(1, seen.serverPaths, "$what: quiche made a path for a handshake packet from the new address: $seen")
        assertTrue(seen.tx(seen.old) <= 3 * seen.rx(seen.old), "$what: more than 3x what the old address sent went to it: $seen")
        assertFalse(seen.established, "$what: the client's handshake completed with no answer from the server: $seen")
        assertTrue(
            seen.stalledPasses <= MAX_PASSES_PER_STALLED_SECOND * seen.stalledFor.inWholeSeconds,
            "$what: the loops kept passing while nothing could happen: $seen",
        )
        assertEquals(1, seen.serverFreed, "$what: the server's connection was not freed once its handshake ended: $seen")
    }

    @Test fun addressChangedAfterTheFirstInitialIsNotAnsweredAndDoesNotCompleteTheHandshake() =
        assertUnconfirmedServerStaysPut(run(At.AfterFirstInitial, Change.Host), "host after the first Initial")

    @Test fun portChangedAfterTheFirstInitialIsNotAnsweredAndDoesNotCompleteTheHandshake() =
        assertUnconfirmedServerStaysPut(run(At.AfterFirstInitial, Change.Port), "port after the first Initial")

    @Test fun addressChangedAfterTheServersFirstFlightLeftIsNotAnswered() =
        assertUnconfirmedServerStaysPut(run(At.AfterServerFlightSent, Change.Host), "host after the server's first flight")

    @Test fun portChangedAfterTheServersFirstFlightLeftIsNotAnswered() =
        assertUnconfirmedServerStaysPut(run(At.AfterServerFlightSent, Change.Port), "port after the server's first flight")

    /** The client's Handshake flight left from the old address and reached the server: the handshake is over before the change. */
    @Test fun addressChangedAfterTheClientsHandshakeFlightIsFollowedOnceTheServerHearsItAgain() {
        for (change in Change.entries) {
            val seen = run(At.AfterClientHandshakeFlight, change, echo = true)
            assertTrue(seen.established, "$change: $seen")
            assertTrue(seen.echoed > 0, "$change: a stream opened from the new address was echoed back: $seen")
            assertTrue(seen.tx(seen.moved) > 0, "$change: the server followed the client's new address once connected: $seen")
        }
    }

    /**
     * The client's Handshake flight is lost, and its retransmission leaves from the new address: the handshake packets are
     * read, their answers stay on the old address, and the connection follows the new one from the client's first 1-RTT packet.
     */
    @Test fun addressChangedWhileTheClientsHandshakeFlightIsLostIsFollowedFromItsFirstOneRttPacket() {
        for (change in Change.entries) {
            val seen = run(At.AfterClientHandshakeFlightLost, change, echo = true)
            assertTrue(seen.established, "$change: $seen")
            assertTrue(seen.echoed > 0, "$change: a stream opened from the new address was echoed back: $seen")
            assertTrue(seen.tx(seen.moved) > 0, "$change: the server followed the client's new address once connected: $seen")
        }
    }

    private suspend fun CoroutineScope.echoOne(server: CoreConnection) {
        val stream = server.acceptStream()
        launch {
            while (true) {
                when (val read = stream.read(1.seconds).bufferOrNull()) {
                    is ReadBuffer -> stream.writeAvailable(read, 1.seconds)
                    else -> break
                }
            }
            (stream as HalfCloseable).finishWriting()
        }
    }

    private suspend fun echoOnce(pair: VirtualPair): Int {
        val stream = pair.client.connection.openStream()
        val out = BufferFactory.Default.allocate(PAYLOAD.bytes)
        repeat(PAYLOAD) { out.writeByte(it.toByte()) }
        out.resetForRead()
        stream.writeAvailable(out, 1.seconds)
        (stream as HalfCloseable).finishWriting()
        var got = 0
        while (true) {
            when (val read = stream.read(1.seconds).bufferOrNull()) {
                is ReadBuffer -> {
                    got += read.remaining()
                    read.freeIfNeeded()
                }
                else -> return got
            }
        }
    }

    private companion object {
        const val PAYLOAD = 600

        /** The whole life of a handshake that never completes: its 10 s bound, then the server holds the connection to its 30 s idle timeout. */
        val STALLED_LIFE = 45.seconds

        /** A handshake in its last seconds probes a few times a second: a loop spinning on a due wake makes thousands. */
        const val MAX_PASSES_PER_STALLED_SECOND = 2_000L
    }
}
