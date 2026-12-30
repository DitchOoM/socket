package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.quiche.OwnIdFacts
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A peer that allows two of the client's ids, keeps one for the path the client left until it is asked for it, and is late
 * to retire what it was asked for, as nginx is (interop run 52743318367, move 6): the client moves again while quiche can
 * take no further id of its own, so the new path has none to be asked with. Once the retirement came the client asks the
 * peer to give up the left path's id (RFC 9000 §5.1.2), and the move goes on.
 */
class CoreLateRetirementVirtualTests {
    @Test
    fun aMoveMadeBeforeThePeerRetiredGoesOnOnceItDid() {
        lateinit var ids: KeepingPeer
        VirtualPair.with(OPTIONS, clientApi = { KeepingPeer(it).also { peer -> ids = peer } }) { pair ->
            var marks = emptyList<String>()
            val reading =
                launch {
                    while (true) {
                        marks = marks(pair)
                        yield()
                    }
                }
            try {
                pair.runFor(1.seconds)
                ids.peer = Peer.KeepsAndOwes
                move(pair)
                pair.runUntil(within = 10.seconds) { marks.count { it == "Migrated" } == 1 }
                pair.runFor(1.seconds)
                move(pair)
                pair.runUntil(within = 10.seconds) { "Reprobed" in marks }
                pair.runFor(1.seconds)
                assertEquals(1, marks.count { it == "Migrated" }, "no id of the client's is left for the second move: $marks")
                assertTrue("PushAtCapacity" in marks, "the push was owed and held: $marks")
                ids.peer = Peer.Keeps
                pair.runUntil(within = 10.seconds) {
                    marks.count { it == "Migrated" } == 2 || pair.client.connection.end() is EdgeEnd.Ended
                }
                assertIs<EdgeEnd.Open>(pair.client.connection.end(), "$marks")
                assertEquals(2, marks.count { it == "Migrated" }, "the second move did not land: $marks")
            } finally {
                reading.cancel()
            }
        }
    }

    private fun move(pair: VirtualPair) = pair.client.parts.migrate(ANY, RttPrior.CONFIGURED, pair.freshNetwork())

    private suspend fun marks(pair: VirtualPair): List<String> {
        val recorded = ArrayList<TraceEvent>()
        pair.client.connection.dumpFlight(TraceSink { recorded += it })
        return recorded.filterIsInstance<TraceEvent.PathState>().map { it.phase }
    }

    /** What the peer holds of the client's ids. */
    private enum class Peer {
        /** As the server's quiche says. */
        LetsGo,

        /** The id of the path the client left too, and it has not retired the one it was asked for: quiche can take no other. */
        KeepsAndOwes,

        /** The id of the path the client left too, and it retired the one it was asked for. */
        Keeps,
    }

    /**
     * The client's quiche against a [peer] that keeps the left path's id. The server here is quiche, which retires that id
     * as soon as the client leaves the path; the client reads that the peer still holds it, and so that a spare has no room.
     */
    private class KeepingPeer(
        private val inner: QuicheApi,
    ) : QuicheApi by inner {
        var peer = Peer.LetsGo

        override fun connScidsLeft(conn: QuicheConn): Long =
            when (peer) {
                Peer.LetsGo -> inner.connScidsLeft(conn)
                Peer.KeepsAndOwes, Peer.Keeps -> 0L
            }

        override fun connOwnIds(conn: QuicheConn): OwnIdFacts {
            val facts = inner.connOwnIds(conn)
            return when (peer) {
                Peer.LetsGo -> facts
                Peer.KeepsAndOwes -> OwnIdFacts(leftPathHoldsTheLowest(facts) or FULL)
                Peer.Keeps -> OwnIdFacts(leftPathHoldsTheLowest(facts))
            }
        }

        /** [facts] with the id before the carrying path's as the lowest, which the path left before it holds. */
        private fun leftPathHoldsTheLowest(facts: OwnIdFacts): Long {
            val carrying = facts.bits and SEQ_MASK
            if (carrying == 0L) return facts.bits
            return (facts.bits and (SEQ_MASK shl LOWEST_SHIFT).inv()) or ((carrying - 1) shl LOWEST_SHIFT) or LOWEST_KNOWN
        }
    }

    private companion object {
        const val SEQ_MASK = (1L shl 20) - 1
        const val LOWEST_SHIFT = 20
        const val LOWEST_KNOWN = 1L shl 61
        const val FULL = 1L shl 62
        val ANY = PeerKey.v4(0, 0L)
        val OPTIONS =
            QuicClientOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("test")))
                .withCertificateCheck(QuicCertificateCheck.Skipped)
                .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
                .withPmtuDiscovery(PmtuDiscovery.Off)
                .withActiveConnectionIdLimit(2)
    }
}
