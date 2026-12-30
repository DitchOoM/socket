package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.network.StandbyLink
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.QuicheRecvInfo
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Each end keeps its peer holding the ids it may (RFC 9000 §5.1.1): an id the peer retires is replaced, and the ids the
 * peer retired are looked for only once datagrams arrived, a RETIRE_CONNECTION_ID coming in one.
 */
class RetiredIdsReplacedVirtualTests {
    /** A probe that never reached the server is given up: the server's id the client retired for it is replaced. */
    @Test
    fun theServerReplacesTheIdAClientRetiresForAProbeThatNeverArrived() =
        VirtualPair.with(OPTIONS) { pair ->
            val run = StandbyRun(pair, ScriptedStandby())
            val echo = run.echoing(this)
            try {
                pair.runFor(2.seconds)
                val spare = pair.clientSpareIds()
                pair.deadClientPorts += pair.clientPort() + 1
                pair.client.parts.migrate(ANY_V4, RttPrior.CONFIGURED, pair.freshNetwork())
                pair.runFor(MOVE_GIVEN_UP)
                assertIs<EdgeEnd.Open>(pair.client.connection.end())
                assertEquals(1, pair.secondsClosed, "the move onto the dark path was given up")
                assertEquals(spare, pair.clientSpareIds(), "the server left the id the client retired unreplaced")
            } finally {
                echo.cancel()
            }
        }

    /** A steady connection issues nothing, and each end looks for retired ids only once a datagram arrived since its last look. */
    @Test
    fun aSteadyConnectionLooksForRetiredIdsOnlyWhenDatagramsArrived() {
        val client = CountedIds()
        val server = CountedIds()
        VirtualPair.with(OPTIONS, clientApi = { client.over(it) }, serverApi = { server.over(it) }) { pair ->
            val run = StandbyRun(pair, ScriptedStandby())
            val echo = run.echoing(this)
            try {
                pair.runFor(2.seconds)
                val issued = client.issued
                val looks = client.looks to server.looks
                pair.runFor(20.seconds)
                assertEquals(issued, client.issued, "a steady connection issued an id")
                assertTrue(client.looks > looks.first && server.looks > looks.second, "an end never looked: $client $server")
                assertEquals(0, client.blind, "the client looked with nothing arrived: $client")
                assertEquals(0, server.blind, "the server looked with nothing arrived: $server")
            } finally {
                echo.cancel()
            }
        }
    }

    /** Counts an end's looks for retired ids, those made with no datagram arrived since the last ([blind]), and the ids it issued. */
    private class CountedIds {
        var looks = 0
            private set
        var blind = 0
            private set
        var issued = 0
            private set
        private var heard = false

        override fun toString() = "looks=$looks blind=$blind issued=$issued"

        fun over(inner: QuicheApi): QuicheApi =
            object : QuicheApi by inner {
                override fun connRecv(
                    conn: QuicheConn,
                    buf: Long,
                    bufLen: Int,
                    recvInfo: QuicheRecvInfo,
                ): Int {
                    heard = true
                    return inner.connRecv(conn, buf, bufLen, recvInfo)
                }

                override fun connRetiredScids(conn: QuicheConn): Int {
                    looks++
                    if (!heard) blind++
                    heard = false
                    return inner.connRetiredScids(conn)
                }

                override fun connNewScid(
                    conn: QuicheConn,
                    scid: Long,
                    scidLen: Int,
                    resetToken: Long,
                    retireIfNeeded: Boolean,
                    seqOut: Long,
                ): Int {
                    issued++
                    return inner.connNewScid(conn, scid, scidLen, resetToken, retireIfNeeded, seqOut)
                }
            }
    }

    private companion object {
        val MOVE_GIVEN_UP = 30.seconds
        val OPTIONS =
            QuicClientOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("test")))
                .withCertificateCheck(QuicCertificateCheck.Skipped)
                .withIdleTimeout((IdleTimeout.After.of(60.seconds) as IdleTimeout.After.Made.Ok).timeout)
                .withPmtuDiscovery(PmtuDiscovery.Off)
                .withStandbyLink(StandbyLink.OnDemand)
    }
}
