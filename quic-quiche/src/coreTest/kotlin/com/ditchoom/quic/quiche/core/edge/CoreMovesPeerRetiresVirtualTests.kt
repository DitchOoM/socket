package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.QuicheRecvInfo
import com.ditchoom.quic.quiche.core.path.Need
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateCheck
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * A peer that retires the client's destination ids unasked, as msquic does (interop run 47571001464): each time the
 * client's datagrams come from a new address, it issues fresh ids whose Retire Prior To covers every id it issued
 * before, the ones the client's paths use included. quiche moves each such path onto a spare, so the id a path was made
 * with is gone by the time the client leaves it. Optional moves, a round trip of 60 ms.
 */
class CoreMovesPeerRetiresVirtualTests {
    /** The interop failure's shape: three moves landed, then every one was let pass with `NoSpareConnectionId`. */
    @Test
    fun sixMovesLandWhenThePeerRetiresEveryIdOnEachMove() = moves(limit = 3L) { _, _ -> }

    /** Each left path gives its id back: once a move landed, every id the peer issued but the carrying one is spare. */
    @Test
    fun noPathTheClientLeftKeepsAnIdWhenThePeerRetiresEveryIdOnEachMove() =
        moves(limit = 4L) { pair, move ->
            assertEquals(3L, pair.clientSpareIds(), "the client's spare ids after move $move")
        }

    private fun moves(
        limit: Long,
        landed: (VirtualPair, Int) -> Unit,
    ) = VirtualPair.with(
        OPTIONS.withActiveConnectionIdLimit(limit),
        serverApi = { RetiresOnNewAddress(it, limit.toInt()) },
    ) { pair ->
        var marks = emptyList<String>()
        val reading =
            launch {
                while (true) {
                    marks = marks(pair)
                    yield()
                }
            }
        try {
            // An optional move is let pass until the handshake is confirmed.
            pair.runFor(1.seconds)
            for (move in 1..MOVES) {
                val skipped = marks.count { it == "Skipped" }
                pair.client.parts.migrate(ANY, RttPrior.CONFIGURED, pair.freshNetwork(), need = Need.Optional)
                pair.runUntil(within = 10.seconds) {
                    marks.count { it == "Migrated" } >= move ||
                        marks.count { it == "Skipped" } > skipped ||
                        pair.client.connection.end() is EdgeEnd.Ended
                }
                assertIs<EdgeEnd.Open>(pair.client.connection.end(), "move $move ended the connection: $marks")
                assertEquals(
                    skipped,
                    marks.count { it == "Skipped" },
                    "move $move was let pass, NoSpareConnectionId (${pair.clientSpareIds()} spare ids): $marks",
                )
                assertEquals(move, marks.count { it == "Migrated" }, "move $move did not land: $marks")
                // The peer's fresh ids and the client's retirements cross within a round trip.
                pair.runFor(1.seconds)
                landed(pair, move)
            }
        } finally {
            reading.cancel()
        }
    }

    private suspend fun marks(pair: VirtualPair): List<String> {
        val recorded = ArrayList<TraceEvent>()
        pair.client.connection.dumpFlight(TraceSink { recorded += it })
        return recorded.filterIsInstance<TraceEvent.PathState>().map { it.phase }
    }

    /**
     * The server's quiche, issuing ids as msquic does: once a datagram comes from an address after the first, the server
     * is owed [pushed] ids past its room, and quiche raises Retire Prior To past the lowest id it holds with each. quiche
     * tracks one fewer than twice the limit, so the last waits for the client's retirements.
     */
    private class RetiresOnNewAddress(
        private val inner: QuicheApi,
        private val pushed: Int,
    ) : QuicheApi by inner {
        private var owed = 0
        private var addresses = 0

        override fun recvInfoNew(
            fromAddr: Long,
            fromAddrLen: Int,
            toAddr: Long,
            toAddrLen: Int,
        ): QuicheRecvInfo {
            if (addresses++ > 0) owed = pushed
            return inner.recvInfoNew(fromAddr, fromAddrLen, toAddr, toAddrLen)
        }

        override fun connScidsLeft(conn: QuicheConn): Long = inner.connScidsLeft(conn) + owed

        override fun connNewScid(
            conn: QuicheConn,
            scidAddr: Long,
            scidLen: Int,
            resetTokenAddr: Long,
            retireIfNeeded: Boolean,
            seqOut: Long,
        ): Int {
            val pushes = inner.connScidsLeft(conn) == 0L
            val rc = inner.connNewScid(conn, scidAddr, scidLen, resetTokenAddr, true, seqOut)
            if (rc >= 0 && pushes && owed > 0) owed--
            return rc
        }
    }

    private companion object {
        const val MOVES = 6
        val ANY = PathKey(family = 4, port = 0, hi = 0L, lo = 0L)
        val OPTIONS =
            QuicOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("test")))
                .withCertificateCheck(CertificateCheck.Skipped)
                .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
                .withPmtuDiscovery(PmtuDiscovery.Off)
    }
}
