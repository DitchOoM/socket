@file:OptIn(ExperimentalMultipathApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.network.StandbyLink
import com.ditchoom.quic.ExperimentalMultipathApi
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicMultipath
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.CarryOrder
import com.ditchoom.quic.quiche.MultipathId
import com.ditchoom.quic.quiche.PathIdLimit
import com.ditchoom.quic.quiche.PathOpening
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.StreamSendStep
import com.ditchoom.quic.quiche.core.path.PATHS_AHEAD
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.withPort
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A client that keeps mobile ready and holds two paths at once (RFC 10069), against a server that does: real quiche, core and feed on virtual
 * time. The default route is Wi-Fi, the standby link mobile.
 */
class CoreMultipathVirtualTests {
    /** The second path is opened before anything needs it, and nothing the application sends goes over it. */
    @Test
    fun aPathOnMobileIsReadyAndCarriesNothing() =
        standbyRun(BOTH, delivery = Delivery.ToAddress) { run ->
            run.pair.runFor(3.seconds)
            assertEquals(1, run.pinned, "sockets asked on mobile")
            assertIs<SocketPin.Default>(run.carried.pin)
            val opened = run.sentOnMobile()
            assertTrue(opened in 1..OPENING_BYTES, "$opened bytes went over mobile to open the path")
            run.pair.runFor(60.seconds)
            assertEquals(opened, run.sentOnMobile(), "the path that does not carry costs data")
            assertTrue(run.answers > 100, "${run.answers} answers")
        }

    /** Wi-Fi dies: mobile carries without a socket opened or a question asked for it, and the way back costs mobile nothing new. */
    @Test
    fun aDeadWifiIsLeftWithoutAQuestionAndMobileStaysReadyAfterTheReturn() =
        standbyRun(BOTH, delivery = Delivery.ToAddress) { run ->
            run.pair.runFor(3.seconds)
            val opens = run.pair.opensAsked
            run.longestWait = 0L
            run.onStandby()
            assertEquals(opens, run.pair.opensAsked, "a socket was opened to go to mobile")
            run.returned()
            run.pair.runFor(3.seconds)
            assertEquals(1, run.pinned, "mobile was opened again")
            println("[multipath] longest wait over the hop and back ${run.longestWait.nanoseconds}")
            run.onStandby()
            assertEquals(1, run.pinned, "mobile was opened again for the second stop")
        }

    /** The wait of the application over a dead Wi-Fi, with two paths and with one that moves: the same network, the same draws. */
    @Test
    fun theHopIsNoSlowerThanAMove() {
        val with = hop(BOTH)
        val without = hop(STANDBY_OPTIONS)
        println("[multipath] longest wait $with with two paths, $without with one")
        assertTrue(with <= without, "$with with two paths, $without with one")
    }

    private fun hop(options: QuicClientOptions): Duration {
        var wait = Duration.ZERO
        standbyRun(options, delivery = Delivery.ToAddress) { run ->
            run.pair.runFor(3.seconds)
            run.longestWait = 0L
            run.onStandby()
            run.pair.runFor(2.seconds)
            wait = run.longestWait.nanoseconds
        }
        return wait
    }

    /** One lost packet, and then a loss of every tenth, moves nothing to mobile. */
    @Test
    fun lossAloneMovesNothing() =
        standbyRun(BOTH, delivery = Delivery.ToAddress) { run ->
            run.pair.runFor(3.seconds)
            run.pair.defaultLoss = 0.1
            run.pair.runFor(30.seconds)
            assertIs<SocketPin.Default>(run.carried.pin)
            assertEquals(0, run.pair.promotions)
            assertTrue(run.answers > 60, "${run.answers} answers")
        }

    @Test
    fun bothDieAndWifiComesBack() = bothDie(10.seconds) { it.defaultDark = false }

    @Test
    fun bothDieAndMobileComesBack() = bothDie(10.seconds) { it.pinnedDark = false }

    /** The peer hears nothing meanwhile, so it allows no more paths than it did: the tries of a minute have to do with those. */
    @Test
    fun bothDieForAMinuteAndWifiComesBack() = bothDie(60.seconds) { it.defaultDark = false }

    @Test
    fun bothDieForAMinuteAndMobileComesBack() = bothDie(60.seconds) { it.pinnedDark = false }

    /** Both networks die, and one [comesBack] [after] a while: the connection goes on there. */
    private fun bothDie(
        after: Duration,
        comesBack: (VirtualPair) -> Unit,
    ) = standbyRun(LONG_IDLE, delivery = Delivery.ToAddress) { run ->
        run.pair.runFor(3.seconds)
        run.pair.defaultDark = true
        run.pair.pinnedDark = true
        run.pair.runFor(after)
        comesBack(run.pair)
        val before = run.answers
        run.pair.runUntil(within = 60.seconds) { run.answers > before }
        assertEquals(
            EdgeEnd.Open,
            run.pair.client.connection
                .end(),
        )
    }

    /**
     * Mobile carries nothing for as long as Wi-Fi works, so every path opened there ahead fails and uses up its id. The connection can still leave
     * Wi-Fi once mobile works: a peer that hears of the ended paths allows others in their place.
     */
    @Test
    fun aSecondNetworkThatNeverAnsweredUsesUpNoMoves() =
        standbyRun(LONG_IDLE, delivery = Delivery.ToAddress) { run ->
            run.pair.pinnedDark = true
            run.pair.runFor(10.minutes)
            assertIs<SocketPin.Default>(run.carried.pin)
            run.pair.pinnedDark = false
            run.onStandby()
        }

    /**
     * The peer never allows another path in the place of one that is over, as a server of another make may not. Once those there were are used
     * up, the client leaves a dead network as a connection of one path does, there and back.
     */
    @Test
    fun aPeerThatAllowsNoMorePathsIsMovedToAsWithOnePath() =
        standbyRun(LONG_IDLE, delivery = Delivery.ToAddress, clientApi = ::PeerAllowsNoMore) { run ->
            run.pair.pinnedDark = true
            run.pair.runFor(10.minutes)
            assertIs<SocketPin.Default>(run.carried.pin)
            val opened = run.pinned
            run.pair.runFor(10.minutes)
            assertEquals(opened, run.pinned, "a path was opened ahead without an id for it")
            run.pair.pinnedDark = false
            run.onStandby()
            run.pair.runFor(10.seconds)
            run.returned()
            run.pair.runFor(10.seconds)
            run.onStandby()
            val before = run.answers
            run.pair.runFor(10.seconds)
            assertTrue(run.answers > before, "nothing is answered after the moves")
        }

    /** There and back twenty times: every path's id is used once, and none runs out. */
    @Test
    fun idsLastForAsManyMovesAsThereAre() =
        standbyRun(BOTH, delivery = Delivery.ToAddress) { run ->
            run.pair.runFor(3.seconds)
            repeat(20) {
                run.onStandby()
                run.returned()
                run.pair.runFor(20.seconds)
            }
            assertEquals(
                EdgeEnd.Open,
                run.pair.client.connection
                    .end(),
            )
            val before = run.answers
            run.pair.runFor(3.seconds)
            assertTrue(run.answers > before)
        }

    /** A NAT gives the path that carries another port: the server follows on that path, and the other one stays as it is. */
    @Test
    fun aRebindingOnOnePathLeavesTheOther() =
        // The router that gave the client another port sends what comes there to its socket, which is what [Delivery.ToEnd] does.
        standbyRun(BOTH) { run ->
            run.pair.runFor(3.seconds)
            val mobile = run.sentOnMobile()
            run.pair.natSees = { if (it.port == run.carried.local.port) it.withPort(it.port + 5_000) else it }
            val before = run.answers
            run.pair.runFor(5.seconds)
            assertTrue(run.answers > before + 10, "${run.answers - before} answers after the rebinding")
            assertIs<SocketPin.Default>(run.carried.pin)
            // The server's new ids for the path go where it likes, and are acknowledged there.
            assertTrue(run.sentOnMobile() - mobile <= FEW_BYTES, "${run.sentOnMobile() - mobile} bytes went over mobile")
        }

    /** A request that came over mobile is answered there, though everything else goes over Wi-Fi: this server's rule. */
    @Test
    fun theServerAnswersWhereItWasAsked() =
        standbyRun(BOTH, clientApi = ::AsksOnTheSecondPath, delivery = Delivery.ToAddress) { run ->
            run.pair.runFor(3.seconds)
            val carrying = run.carried.local.port
            val replies = run.pair.repliedTo.size
            run.pair.runFor(5.seconds)
            assertEquals(carrying, run.carried.local.port)
            val (onWifi, onMobile) =
                run.pair.repliedTo
                    .drop(replies)
                    .filter { it.bytes.size > ANSWER_BYTES }
                    .partition { it.address.port == carrying }
            assertTrue(onWifi.size > 5 && onMobile.size > 5, "${onWifi.size} answers left on Wi-Fi, ${onMobile.size} on mobile")
        }

    /** What a client does whose path 1 carries for each second request, and path 0 for the others: there is no public call for it yet. */
    private class AsksOnTheSecondPath(
        private val inner: QuicheApi,
    ) : QuicheApi by inner {
        override fun connStreamSendStep(
            conn: QuicheConn,
            streamId: QuicStreamId,
            buf: Long,
            bufLen: Int,
            fin: Boolean,
        ): StreamSendStep =
            inner.connStreamSendStep(conn, streamId, buf, bufLen, fin).also {
                val path = if (streamId.id % EVERY_SECOND != 0L) MultipathId(1) else MultipathId.First
                inner.connCarryOnPath(conn, CarryOrder.on(path))
            }
    }

    /** Only one end offers it: the connection has one path, and moves it, as without. */
    @Test
    fun withOnePathAgreedMobileIsOpenedOnlyWhenItIsNeeded() =
        standbyRun(STANDBY_OPTIONS, delivery = Delivery.ToAddress) { run ->
            run.pair.runFor(3.seconds)
            assertEquals(0, run.pinned)
            run.onStandby()
            run.returned()
        }

    /** The caller lets mobile go: the path there is given up with its socket. */
    @Test
    fun mobileLetGoClosesItsPath() =
        standbyRun(BOTH, delivery = Delivery.ToAddress) { run ->
            run.pair.runFor(3.seconds)
            assertEquals(2, run.pair.clientSockets)
            run.pair.client.connection
                .changeStandbyLink(StandbyLink.DefaultLinkOnly)
            run.pair.runFor(2.seconds)
            assertEquals(1, run.pair.clientSockets)
            assertEquals(1, run.standby.releases)
            val before = run.answers
            run.pair.runFor(3.seconds)
            assertTrue(run.answers > before + 5)
        }

    /** The bytes the client sent from mobile's address. */
    private fun StandbyRun.sentOnMobile(): Int = pair.receivedAtServer.filter { it.address.lo == pair.pinnedHost.lo }.sumOf { it.size }

    private companion object {
        val BOTH = STANDBY_OPTIONS.withMultipath(QuicMultipath.OneSpare)

        /** One that outlives an outage of a minute. */
        val LONG_IDLE = BOTH.withIdleTimeout((IdleTimeout.After.of(300.seconds) as IdleTimeout.After.Made.Ok).timeout)

        /** A client's streams are four apart. */
        const val EVERY_SECOND = 8L

        /** Fewer than the application's 200 bytes, more than an acknowledgement. */
        const val ANSWER_BYTES = 190

        /** An acknowledgement or two. */
        const val FEW_BYTES = 200

        /** Opening a path: a question and an answer of 1200 bytes each, and the ids and acknowledgements around them. */
        const val OPENING_BYTES = 6_000
    }
}

/** [api] of a client whose peer leaves the largest path id where it was at first. */
private class PeerAllowsNoMore(
    private val api: QuicheApi,
) : QuicheApi by api {
    private var opened = 0

    override fun connMaxPathId(conn: QuicheConn): PathIdLimit =
        api.connMaxPathId(conn).fold({ PathIdLimit(minOf(it.value, PATHS_AHEAD).toLong()) }, { PathIdLimit.Without })

    override fun connOpenPath(
        conn: QuicheConn,
        localAddr: Long,
        localLen: Int,
        peerAddr: Long,
        peerLen: Int,
        initialRttNanos: Long,
    ): PathOpening {
        if (opened == PATHS_AHEAD) return PathOpening(QUICHE_ERR_ID_LIMIT)
        return api.connOpenPath(conn, localAddr, localLen, peerAddr, peerLen, initialRttNanos).also {
            it.fold({ opened++ }, { })
        }
    }

    private companion object {
        const val QUICHE_ERR_ID_LIMIT = -17L
    }
}
