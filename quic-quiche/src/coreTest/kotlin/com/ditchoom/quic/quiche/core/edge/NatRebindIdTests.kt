package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.StandbyLink
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.QuicheRecvInfo
import com.ditchoom.quic.quiche.core.time.RttPrior
import kotlin.concurrent.Volatile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.time.Duration.Companion.seconds

/**
 * A NAT that rebinds the client's address, the client unaware: the server follows the new address before it has
 * validated it (RFC 9000 §9.3), and once it validates, the path it left gives the client's connection id back.
 */
class NatRebindIdTests {
    @Test
    fun aPeerRebindingAgainAndAgainLeavesNoConnectionIdOnThePathsItLeft() {
        val server = ServerConn()
        VirtualPair.with(STANDBY_OPTIONS.copy(standbyLink = StandbyLink.OnDemand), serverApi = { server.over(it) }) { pair ->
            val run = StandbyRun(pair, ScriptedStandby())
            val echo = run.echoing(this)
            try {
                pair.runFor(5.seconds)

                // The client's ids the server holds spare, and those the client may still issue: none stuck on a path.
                fun free(): Long = server.spareIds() + pair.clientScidsLeft()
                val before = free()
                repeat(REBINDS) { n ->
                    pair.natSees = { key -> key.copy(lo = REBOUND_HOST + n) }
                    pair.runFor(5.seconds)
                    assertIs<EdgeEnd.Open>(pair.client.connection.end(), "rebind $n ended the connection")
                }
                assertEquals(before, free(), "the paths the server left still hold the client's ids")
            } finally {
                echo.cancel()
            }
        }
    }

    /** Each id the server retires is replaced: a peer that rebinds again and again keeps the client's ids spare. */
    @Test
    fun theClientReplacesEachIdTheServerRetires() {
        val server = ServerConn()
        VirtualPair.with(STANDBY_OPTIONS.copy(standbyLink = StandbyLink.OnDemand), serverApi = { server.over(it) }) { pair ->
            val run = StandbyRun(pair, ScriptedStandby())
            val echo = run.echoing(this)
            try {
                pair.runFor(5.seconds)
                assertEquals(0L, pair.clientScidsLeft(), "the client holds ids it may issue and has not, before any rebind")
                val spare = server.spareIds()
                repeat(REBINDS) { n ->
                    pair.natSees = { key -> key.copy(lo = REBOUND_HOST + n) }
                    pair.runFor(5.seconds)
                }
                assertEquals(spare, server.spareIds(), "the client left the ids the server retired unreplaced")
                assertEquals(0L, pair.clientScidsLeft(), "the client holds ids it may issue and has not")
            } finally {
                echo.cancel()
            }
        }
    }

    /** After the NAT rebound the client past its id limit, a move of the client's own still finds an id and lands. */
    @Test
    fun aMoveAfterManyRebindsStillMigrates() {
        VirtualPair.with(STANDBY_OPTIONS.copy(standbyLink = StandbyLink.OnDemand)) { pair ->
            val run = StandbyRun(pair, ScriptedStandby())
            val echo = run.echoing(this)
            try {
                pair.runFor(5.seconds)
                repeat(REBINDS) { n ->
                    pair.natSees = { key -> key.copy(lo = REBOUND_HOST + n) }
                    pair.runFor(5.seconds)
                }
                val before = run.carried.ticket
                pair.client.parts.migrate(ANY_V4, RttPrior.CONFIGURED, pair.freshNetwork())
                pair.runFor(10.seconds)
                assertIs<EdgeEnd.Open>(pair.client.connection.end(), "the move ended the connection")
                assertNotEquals(before, run.carried.ticket, "the move found no id to probe its path on")
            } finally {
                echo.cancel()
            }
        }
    }

    private companion object {
        /** Past the client's connection id limit: every one held by a path left behind would be gone well before. */
        const val REBINDS = 8

        /** 127.0.0.10, and the hosts after it. */
        const val REBOUND_HOST = 0x7F00000AL
    }
}

/** The server's quiche connection, read for its count of the client's spare ids. */
internal class ServerConn {
    @Volatile private var conn: QuicheConn? = null
    private lateinit var api: QuicheApi

    fun spareIds(): Long = conn?.let { api.connAvailableDcids(it) } ?: -1L

    /** quiche's counts for the server's path [index], or none when it holds no such path. */
    fun pathStats(index: Long): com.ditchoom.quic.quiche.QuicPathStats? = conn?.let { api.connPathStats(it, index) }

    /** quiche's own error, once it closed the connection itself; null while it has not. */
    fun localError() = conn?.let { api.connLocalError(it) }

    /** How many times the core freed the server's quiche connection. */
    @Volatile var freed = 0
        private set

    fun over(inner: QuicheApi): QuicheApi {
        api = inner
        return object : QuicheApi by inner {
            override fun connFree(conn: QuicheConn) {
                freed++
                inner.connFree(conn)
            }

            override fun connRecv(
                conn: QuicheConn,
                buf: Long,
                bufLen: Int,
                info: QuicheRecvInfo,
            ): Int {
                this@ServerConn.conn = conn
                return inner.connRecv(conn, buf, bufLen, info)
            }
        }
    }
}
