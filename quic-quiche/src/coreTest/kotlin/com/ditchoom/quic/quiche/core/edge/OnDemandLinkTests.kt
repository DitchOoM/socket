package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.network.BlockReason
import com.ditchoom.network.InternetAccess
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkState
import com.ditchoom.network.NetworkUse
import com.ditchoom.network.StandbyLink
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.quiche.PeerTransportParams
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.core.path.PathNews
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Nanos
import com.ditchoom.testkit.search.SearchBreadth
import com.ditchoom.transport.network.DefaultRoute
import com.ditchoom.transport.network.HoldWatcherOn
import com.ditchoom.transport.network.PathAnswers
import com.ditchoom.transport.network.RadioTerms
import com.ditchoom.transport.network.RadioUse
import com.ditchoom.transport.network.StandbyClaims
import com.ditchoom.transport.network.StandbyFacts
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A client that keeps no second link asks for one once an answer is late, stays on whichever answers and lets the link go
 * again; where the user or the app forbids the other network, it is not moved onto. Real core and feed, virtual time.
 */
class OnDemandLinkTests {
    /** Mobile usable after each time measured on phones, 22 s the longest: the connection moves then, and goes back later. */
    @Test
    fun aDeadPathIsLeftForTheNetworkAskedForAndTheNetworkIsLetGoAfterTheReturn() {
        for (attach in listOf(1.seconds, 1_400.milliseconds, 2_300.milliseconds, 5.seconds, 22.seconds)) leftFor(attach)
    }

    private fun leftFor(attach: Duration) =
        onDemand(StandbyLink.OnDemand) { run ->
            run.pair.runFor(3.seconds)
            assertEquals(0, run.standby.holds, "a link was asked for though the path answers")
            run.pair.defaultDark = true
            val darkAt = run.pair.now()
            run.pair.runUntil(within = 10.seconds) { run.standby.holds == 1 }
            val asked = run.since(darkAt)
            run.pair.runFor(attach)
            run.standby.attach()
            run.pair.runUntil(within = 10.seconds) { run.carried.pin is SocketPin.Network }
            val moved = run.since(darkAt)
            println("[on demand] asked after $asked, carried after $moved with $attach to attach")
            assertTrue(asked <= ASKED_BY, "the other network was asked for only after $asked")
            assertTrue(moved <= ASKED_BY + attach + MOVE, "carried only after $moved with $attach to attach")
            run.returned()
            run.pair.runFor(1.seconds)
            assertEquals(1, run.standby.releases, "the link was not let go once the default route carried")
        }

    /** Mobile data is off: the claim is given back at its limit, and not made again for the same silence. */
    @Test
    fun aNetworkThatNeverAttachesIsGivenBack() =
        standbyRun(
            STANDBY_OPTIONS
                .withStandbyLink(StandbyLink.OnDemand)
                .withIdleTimeout((IdleTimeout.After.of(120.seconds) as IdleTimeout.After.Made.Ok).timeout),
            attached = false,
        ) { run ->
            run.pair.runFor(3.seconds)
            run.pair.defaultDark = true
            run.pair.runUntil(within = 10.seconds) { run.standby.holds == 1 }
            run.pair.runFor(29.seconds)
            assertEquals(0, run.standby.releases, "given back before its limit")
            run.pair.runFor(2.seconds)
            assertEquals(1, run.standby.releases, "kept looking for a network that never came")
            run.pair.runFor(30.seconds)
            assertEquals(1, run.standby.holds, "claimed again for the same silence")
        }

    /** The server is down: mobile is there and carries nothing either, so it is given back at the same limit, once. */
    @Test
    fun aNetworkThatAttachesAndCarriesNothingIsGivenBack() =
        standbyRun(
            STANDBY_OPTIONS
                .withStandbyLink(StandbyLink.OnDemand)
                .withIdleTimeout((IdleTimeout.After.of(120.seconds) as IdleTimeout.After.Made.Ok).timeout),
        ) { run ->
            run.pair.runFor(3.seconds)
            run.pair.defaultDark = true
            run.pair.pinnedDark = true
            run.pair.runUntil(within = 10.seconds) { run.standby.holds == 1 }
            run.pair.runFor(29.seconds)
            assertEquals(0, run.standby.releases, "given back before its limit")
            run.pair.runFor(2.seconds)
            assertEquals(1, run.standby.releases, "mobile kept attached though it carries nothing")
            run.pair.runFor(60.seconds)
            assertEquals(1, run.standby.holds, "claimed again for the same silence")
        }

    /** The connection ends with its claim unused: that was a needless claim too, for the next connection's late answer. */
    @Test
    fun aClaimUnusedAtTheEndOfItsConnectionIsNeedless() {
        val standby = ScriptedStandby()
        standbyRun(STANDBY_OPTIONS.withStandbyLink(StandbyLink.OnDemand), attached = false, standby = standby) { run ->
            run.pair.runFor(3.seconds)
            run.pair.defaultDark = true
            run.pair.runUntil(within = 10.seconds) { run.standby.holds == 1 }
            run.stop()
            run.pair.runFor(100.milliseconds)
            assertEquals(1, standby.releases)
            val clock =
                object : Clock {
                    override fun now() =
                        Nanos(
                            run.pair.feedTimer
                                .sleepless()
                                .value,
                        )

                    override suspend fun sleepUntil(time: Nanos) =
                        run.pair.feedTimer.until(
                            run.pair.feedTimer.now() + (time.raw - now().raw),
                        )
                }
            val next =
                StandbyClaims(
                    standby.source,
                    HoldWatcherOn(this, clock) {},
                    QUIC_AROUND_VPN,
                    clock,
                ) { 1L }
            next.wants(StandbyLink.OnDemand)
            next.ask(LATE_ON_WIFI)
            assertEquals(1, standby.holds, "the next connection claimed within the pause")
            run.pair.runFor(60.seconds)
            next.ask(LATE_ON_WIFI)
            assertEquals(2, standby.holds, "the pause is longer than its minute")
            next.release()
        }
    }

    @Test
    fun aPeerThatForbidsMigrationHasNoRadioClaimed() =
        assertEquals(
            0,
            claimsWith { api ->
                peerSays(api) { it.copy(disableActiveMigration = true) }
            },
        )

    /** No spare id: nothing could move. One: it is the silence's, so a late answer claims nothing. */
    @Test
    fun aRadioIsClaimedOnlyWithASpareIdToMoveWith() {
        assertEquals(0, claimsWith { spareIds(it, 0L) })
        assertEquals(1, claimsWith { spareIds(it, 1L) })
        assertEquals(0, claimsWith(whileLate = true) { spareIds(it, 1L) })
        assertEquals(1, claimsWith(whileLate = true) { spareIds(it, 2L) })
    }

    /** The claims a dead path makes in 10 s, or before it is called silent, on a client that reads quiche through [api]. */
    private fun claimsWith(
        whileLate: Boolean = false,
        api: (QuicheApi) -> QuicheApi,
    ): Int {
        var claims = 0
        standbyRun(STANDBY_OPTIONS.withStandbyLink(StandbyLink.OnDemand), attached = false, clientApi = api) { run ->
            run.pair.runFor(3.seconds)
            run.pair.defaultDark = true
            if (whileLate) run.pair.runUntil(within = 10.seconds) { run.silent() || run.standby.holds > 0 } else run.pair.runFor(10.seconds)
            claims = if (whileLate && run.silent()) 0 else run.standby.holds
        }
        return claims
    }

    private fun spareIds(
        api: QuicheApi,
        count: Long,
    ): QuicheApi =
        object : QuicheApi by api {
            override fun connAvailableDcids(conn: QuicheConn): Long = minOf(count, api.connAvailableDcids(conn))
        }

    private fun peerSays(
        api: QuicheApi,
        change: (PeerTransportParams.Negotiated) -> PeerTransportParams,
    ): QuicheApi =
        object : QuicheApi by api {
            override fun connPeerTransportParams(conn: QuicheConn): PeerTransportParams =
                when (val params = api.connPeerTransportParams(conn)) {
                    is PeerTransportParams.NotYetNegotiated -> params
                    is PeerTransportParams.Negotiated -> change(params)
                }
        }

    /** A peer that may hold its acknowledgements for 400 ms is not late while it does: three PTOs of the path count them. */
    @Test
    fun aPeerThatAnswersSlowlyByItsOwnWordIsNotLateEarly() =
        standbyRun(
            STANDBY_OPTIONS.withStandbyLink(StandbyLink.OnDemand),
            attached = false,
            clientApi = { api -> peerSays(api) { it.copy(maxAckDelayMillis = 400) } },
        ) { run ->
            run.pair.runFor(3.seconds)
            run.pair.defaultDark = true
            run.pair.runFor(1_500.milliseconds)
            assertEquals(0, run.standby.holds, "a radio claimed while the peer may still hold its answer")
            run.pair.runUntil(within = 1.seconds) { run.standby.holds == 1 }
            assertEquals(1, run.standby.holds)
        }

    /** Airplane mode: the platform names no network, so none is asked for. */
    @Test
    fun noNetworkIsAskedForWhileThePlatformIsOffline() =
        onDemand(StandbyLink.OnDemand) { run ->
            run.pair.runFor(3.seconds)
            run.monitor.state.value = NetworkState.Offline
            run.pair.defaultDark = true
            run.pair.runFor(20.seconds)
            assertEquals(0, run.standby.holds)
        }

    /** Doze, a background restriction or Data Saver on the default network: the app's traffic is held back, and no radio changes that. */
    @Test
    fun noNetworkIsAskedForWhileThePlatformHoldsTheAppBack() =
        onDemand(StandbyLink.OnDemand) { run ->
            run.monitor.state.value =
                NetworkState.Routable(STANDBY_WIFI, InternetAccess.Observed.Blocked(BlockReason.Suspended))
            run.pair.runFor(3.seconds)
            run.pair.defaultDark = true
            run.pair.runFor(10.seconds)
            assertEquals(0, run.standby.holds)
        }

    /** Data Saver forbids mobile before any is there: it is not turned on to find out. */
    @Test
    fun aRadioTheUserForbidsIsNotAskedFor() =
        onDemand(StandbyLink.OnDemand) { run ->
            run.standby.ahead = RadioTerms.Said(NetworkUse.Forbidden)
            run.pair.runFor(3.seconds)
            run.pair.defaultDark = true
            run.pair.runFor(10.seconds)
            assertEquals(0, run.standby.holds)
        }

    /** Held back while a claim is open: it is given back at once. */
    @Test
    fun aClaimIsGivenBackOnceThePlatformHoldsTheAppBack() =
        onDemand(StandbyLink.OnDemand) { run ->
            run.pair.runFor(3.seconds)
            run.pair.defaultDark = true
            run.pair.runUntil(within = 10.seconds) { run.standby.holds == 1 }
            run.monitor.state.value =
                NetworkState.Routable(STANDBY_WIFI, InternetAccess.Observed.Blocked(BlockReason.Suspended))
            run.pair.runFor(500.milliseconds)
            assertEquals(1, run.standby.releases)
            assertEquals(1, run.standby.holds)
        }

    /** The path answers again before the other network attached: it is let go, and nothing moved. */
    @Test
    fun aPathThatAnswersAgainLetsTheNetworkGo() =
        onDemand(StandbyLink.OnDemand) { run ->
            run.pair.runFor(3.seconds)
            run.pair.defaultDark = true
            run.pair.runUntil(within = 10.seconds) { run.standby.holds == 1 }
            run.pair.defaultDark = false
            run.pair.runFor(2.seconds)
            assertEquals(1, run.standby.releases)
            assertEquals(0, run.pinned)
        }

    @Test
    fun aRoamingNetworkIsTakenOnDemandAndNotUnderNotRoaming() {
        assertEquals(1, movesUnder(StandbyLink.OnDemand, NetworkUse.Roaming))
        assertEquals(0, movesUnder(StandbyLink.OnDemandNotRoaming, NetworkUse.Roaming))
        assertEquals(1, movesUnder(StandbyLink.OnDemandNotRoaming, NetworkUse.Home))
    }

    @Test
    fun aNetworkTheUserForbidsIsNeverMovedOnto() {
        for (link in listOf(StandbyLink.OnDemand, StandbyLink.OnDemandNotRoaming, StandbyLink.KeepReady)) {
            assertEquals(0, movesUnder(link, NetworkUse.Forbidden), "$link moved onto a forbidden network")
        }
    }

    @Test
    fun theDefaultLinkOnlyAsksForNoOther() =
        onDemand(StandbyLink.DefaultLinkOnly) { run ->
            run.standby.attach()
            run.pair.runFor(3.seconds)
            run.pair.defaultDark = true
            run.pair.runUntil(within = 10.seconds) { run.silent() }
            run.pair.runFor(1.seconds)
            assertEquals(0, run.standby.holds)
            assertEquals(0, run.pinned)
        }

    /** The other network the platform names is the one the connection is on already: a pinned socket there is no other path. */
    @Test
    fun theNetworkTheConnectionIsOnIsNoOtherNetwork() =
        onDemand(StandbyLink.OnDemand) { run ->
            run.standby.attach(STANDBY_WIFI)
            run.pair.runFor(3.seconds)
            run.pair.defaultDark = true
            run.pair.runUntil(within = 10.seconds) { run.unpinned > 0 }
            assertIs<PathNews.Silent>(
                run.pair.client.parts.news
                    .read(),
                "a fresh port on the same network before the path was silent",
            )
            assertEquals(0, run.pinned)
        }

    /** On cellular the other network is Wi-Fi. */
    @Test
    fun aConnectionOnCellularAsksForWifi() =
        onDemand(StandbyLink.OnDemand) { run ->
            run.monitor.names(STANDBY_CELLULAR)
            run.standby.attach(STANDBY_WIFI)
            run.pair.runFor(3.seconds)
            run.pair.defaultDark = true
            run.pair.runUntil(within = 10.seconds) { run.pinned == 1 }
            assertEquals(listOf<NetworkKind.Radio>(NetworkKind.Wifi), run.standby.asked)
        }

    /** Mobile kept while it is claimed for a late answer: it is asked for without the claim's limit, or the platform would end it. */
    @Test
    fun keepingCellularDuringItsClaimHoldsItWithoutALimit() =
        onDemand(StandbyLink.OnDemand) { run ->
            run.pair.runFor(3.seconds)
            run.pair.defaultDark = true
            run.pair.runUntil(within = 10.seconds) { run.standby.holds == 1 }
            assertEquals(listOf(ClaimWait.Limited), run.standby.waiting)
            run.pair.client.connection
                .changeStandbyLink(StandbyLink.KeepReady)
            run.pair.runFor(200.milliseconds)
            assertEquals(listOf(ClaimWait.WhileKept), run.standby.waiting)
        }

    /** Mobile asked for while Wi-Fi is held for a late answer: mobile is held, and Wi-Fi let go once the path answers. */
    @Test
    fun keepingCellularDuringAWifiHoldHoldsCellular() =
        onDemand(StandbyLink.OnDemand) { run ->
            run.monitor.names(STANDBY_CELLULAR)
            run.pair.runFor(3.seconds)
            run.pair.defaultDark = true
            run.pair.runUntil(within = 10.seconds) { run.standby.holds == 1 }
            run.pair.client.connection
                .changeStandbyLink(StandbyLink.KeepReady)
            run.pair.runFor(200.milliseconds)
            assertEquals(listOf<NetworkKind.Radio>(NetworkKind.Wifi, NetworkKind.Cellular), run.standby.asked)
            run.pair.defaultDark = false
            run.pair.runFor(10.seconds)
            assertEquals(listOf<NetworkKind.Radio>(NetworkKind.Wifi), run.standby.released)
        }

    /** Wi-Fi stops for a second every 30 s, for an hour, and mobile never comes in time: each claim was needless, so they get rare. */
    @Test
    fun needlessClaimsGetRareOverAnHourOfStalls() =
        onDemand(StandbyLink.OnDemand) { run ->
            run.pair.runFor(3.seconds)
            var radio = Duration.ZERO
            repeat(STALLS_IN_AN_HOUR.count) {
                run.pair.defaultDark = true
                repeat(STALL_STEPS) { radio += run.radioOver(STEP) }
                run.pair.defaultDark = false
                repeat(BETWEEN_STEPS) { radio += run.radioOver(STEP) }
            }
            println(
                "[on demand] ${run.standby.holds} claims and $radio of radio in ${STALLS_IN_AN_HOUR.count} stalls of 1 s, one every 30 s",
            )
            assertTrue(run.standby.holds <= CLAIMS_IN_AN_HOUR, "${run.standby.holds} claims in an hour")
            assertEquals(run.standby.holds, run.standby.releases)
            // A path that really is dead asks whatever was claimed before.
            run.pair.defaultDark = true
            val before = run.standby.holds
            run.pair.runUntil(within = 5.seconds) { run.standby.holds > before }
            assertTrue(run.silent(), "asked before the path was silent, while the claims are paused")
        }

    /** How much of the next [length] a radio is held. */
    private suspend fun StandbyRun.radioOver(length: Duration): Duration {
        pair.runFor(length)
        return if (standby.holds > standby.releases) length else Duration.ZERO
    }

    /** Whether a dead path is left for an attached network of [use]: the pinned sockets asked for by the silence's floor, at most one. */
    private fun movesUnder(
        link: StandbyLink,
        use: NetworkUse,
    ): Int {
        var moves = 0
        onDemand(link) { run ->
            run.standby.attach(use = use)
            run.pair.runFor(3.seconds)
            run.pair.defaultDark = true
            run.pair.runUntil(within = 10.seconds) { run.pinned > 0 || run.silent() }
            run.pair.runFor(100.milliseconds)
            moves = minOf(run.pinned, 1)
        }
        return moves
    }

    private fun onDemand(
        link: StandbyLink,
        body: suspend (StandbyRun) -> Unit,
    ) = standbyRun(STANDBY_OPTIONS.withStandbyLink(link), attached = false) { run -> body(run) }

    private fun StandbyRun.silent(): Boolean =
        pair.client.parts.news
            .read() is PathNews.Silent

    private fun StandbyRun.since(at: Long): Duration = ((pair.now() - at) / NANOS_PER_MILLI).milliseconds

    private companion object {
        const val NANOS_PER_MILLI = 1_000_000L

        /** An hour of them; a quarter of one on a slow host. */
        val STALLS_IN_AN_HOUR = SearchBreadth.of(onDesktop = 120, onSlowHost = 30)
        val STEP = 100.milliseconds
        const val STALL_STEPS = 10
        const val BETWEEN_STEPS = 290

        /** At 0, 1, 3, 7, 15 and 31 minutes, each at the next stall. */
        const val CLAIMS_IN_AN_HOUR = 6

        /** Late after 500 ms, and up to one pause of the echo before it writes into the dark. */
        val ASKED_BY = 850.milliseconds

        /** The new path's own round trip, and the passes around it. */
        val MOVE = 150.milliseconds

        val LATE_ON_WIFI = StandbyFacts(PathAnswers.Late(1), DefaultRoute.Link, STANDBY_WIFI, RadioUse.None, RadioUse.None, gaveUp = 0)
    }
}
