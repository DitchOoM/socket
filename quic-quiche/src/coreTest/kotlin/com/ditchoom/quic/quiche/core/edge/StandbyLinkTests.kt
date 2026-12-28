package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.network.InternetAccess
import com.ditchoom.network.LinkAddresses
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkState
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.RouteSource
import com.ditchoom.quic.quiche.core.path.PathNews
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.testkit.search.SearchBreadth
import kotlin.concurrent.Volatile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * [com.ditchoom.network.StandbyLink.KeepCellularReady] on a real core pair on virtual time, its network feed real:
 * a silent path moves onto the standby link through the one move mechanism (a second socket, pinned), and the
 * connection asks its way back to the default route on a schedule. Where the socket is comes only from what the loop
 * writes ([com.ditchoom.quic.quiche.core.conn.CarriedCell]).
 */
class StandbyLinkTests {
    /**
     * Wi-Fi stops answering while the platform still names it: the path's silence moves the connection onto the attached
     * standby link, pinned to it, not down the default route, which leads back onto the dead link.
     */
    @Test
    fun aSilentPathMovesOntoTheAttachedStandbyLink() =
        standbyRun { run ->
            run.onStandby()
            val carried = run.carried
            assertIs<SocketPin.Network>(carried.pin)
            assertEquals(STANDBY_CELLULAR, carried.network, "the standby socket is on the standby link")
            assertEquals(1, run.pinned, "one move onto the standby link")
            assertEquals(0, run.unpinned, "the default route leads back onto the dead link")
        }

    /** After the move, the platform naming the standby link is no handoff, whatever address its route leaves from. */
    @Test
    fun thePlatformNamingTheStandbyLinkIsNoHandoff() =
        standbyRun { run ->
            run.onStandby()
            val opens = run.pair.pins.size
            run.monitor.names(STANDBY_CELLULAR)
            run.pair.runFor(2.seconds)
            run.route = RouteSource.Resolved("127.0.0.9")
            run.monitor.names(STANDBY_CELLULAR)
            run.pair.runFor(2.seconds)
            assertEquals(opens, run.pair.pins.size, "the connection was moved again onto the link it was pinned to")
            assertEquals(STANDBY_CELLULAR, run.carried.network)
        }

    /** A control-plane handoff goes where the platform points, never onto the standby link. */
    @Test
    fun aLinkChangeUsesTheDefaultRouteEvenWithAStandbyLinkAttached() =
        standbyRun { run ->
            run.route = RouteSource.Resolved("127.0.0.2")
            run.monitor.names(STANDBY_ETHERNET)
            run.pair.runFor(3.seconds)
            assertEquals(1, run.unpinned, "the handoff did not follow the default route")
            assertEquals(0, run.pinned, "a handoff went onto the standby link")
        }

    /**
     * The Samsung walk: a short Wi-Fi blip moved the connection onto the standby link, Wi-Fi answered again and the
     * platform reported nothing. The connection asks the default route on its own and moves back, then stays.
     */
    @Test
    fun aMoveOntoTheStandbyLinkIsUndoneOnceTheDefaultLinkAnswersWithNoPlatformEvent() =
        standbyRun { run ->
            run.onStandby()
            run.pair.defaultDark = false
            run.pair.runUntil(within = RETURN_BOUND) { run.carried.pin is SocketPin.Default }
            val opens = run.pair.pins.size
            run.pair.runFor(120.seconds)
            assertEquals(opens, run.pair.pins.size, "the default link was asked again after the return, or flapped")
            assertIs<SocketPin.Default>(run.carried.pin)
        }

    /**
     * The way back off the standby link is asked and its socket lands, the route's source reading another address by then (one renewed, with
     * no report): the socket that lands is the move under way, and no other is asked for the new address; the next reading names it.
     */
    @Test
    fun aReturnWhoseSocketLandsWhileTheRouteReadsAnotherAddressIsNotFollowedByAnotherMove() =
        standbyRun { run ->
            run.onStandby()
            val asked = run.unpinned
            run.pair.defaultDark = false
            run.pair.runUntil(within = RETURN_BOUND) { run.unpinned > asked }
            run.route = RouteSource.Resolved("127.0.0.9")
            run.pair.runUntil(within = RETURN_BOUND) { run.carried.pin is SocketPin.Default }
            run.pair.runFor(5.seconds)
            assertEquals(asked + 1, run.unpinned, "another socket was asked for the address the route reads now")
            assertIs<SocketPin.Default>(run.carried.pin)
        }

    /** Once on the standby link, the standby path going silent too falls back to the default route. */
    @Test
    fun aSilentStandbyPathFallsBackToTheDefaultRoute() =
        standbyRun { run ->
            run.onStandby()
            run.pair.deadClientPorts += run.pair.clientPort()
            val unpinned = run.unpinned
            run.pair.runUntil(within = 30.seconds) { run.unpinned > unpinned }
            assertEquals(1, run.pinned, "a dead standby path was moved onto the standby link again")
        }

    /**
     * A move back onto the default route leaves the standby link somewhere to go again: Wi-Fi dying after the return
     * moves the connection onto the standby link a second time.
     */
    @Test
    fun aMoveBackOntoTheDefaultRouteLeavesTheStandbyLinkToGoToAgain() =
        standbyRun { run ->
            run.onStandby()
            run.pair.defaultDark = false
            run.pair.runUntil(within = RETURN_BOUND) { run.carried.pin is SocketPin.Default }
            run.pair.runFor(70.seconds)
            run.onStandby()
            assertEquals(2, run.pinned, "Wi-Fi dying after the return did not move onto the standby link again")
        }

    /** A standby link that attaches while the default route's rebinds back off is taken at once, not at the next rung. */
    @Test
    fun aStandbyLinkThatAttachesDuringABackoffIsTakenAtOnce() =
        standbyRun(attached = false) { run ->
            run.pair.defaultDark = true
            run.pair.runUntil(within = 30.seconds) { run.unpinned >= 1 }
            run.pair.runFor(1.seconds)
            run.standby.attach()
            val attachedAt = run.pair.now()
            run.pair.runUntil(within = 30.seconds) { run.pinned == 1 }
            assertTrue(run.pair.now() - attachedAt < TAKEN_AT_ONCE, "the standby link waited out the ladder's backoff")
            run.pair.runUntil(within = 30.seconds) { run.carried.pin is SocketPin.Network }
        }

    /**
     * A standby link the io cannot pin is refused typed, and the silence's next rung goes down the default route: a
     * fresh port there may still work. Nothing is asked in a loop, and the connection stays up.
     */
    @Test
    fun aRefusedStandbyLinkLeavesTheSilenceToTheDefaultRouteAtTheNextRung() =
        standbyRun { run ->
            run.pair.refusePins = true
            run.pair.defaultDark = true
            // Asked, and refused, once an answer is late. The default route's fresh port waits for the path's silence.
            run.pair.runUntil(within = 30.seconds) { run.pinned >= 1 }
            run.pair.runUntil(within = 30.seconds) {
                run.unpinned >= 1 ||
                    run.pair.client.parts.news
                        .read() is PathNews.Silent
            }
            assertIs<PathNews.Silent>(
                run.pair.client.parts.news
                    .read(),
                "a late answer asked for a fresh port on the same network",
            )
            val refusedAt = run.pair.now()
            run.pair.runUntil(within = 5.seconds) { run.pair.opensAsked >= 1 }
            assertTrue(run.pair.now() - refusedAt <= ONE_RUNG, "the default route waited past the ladder's next rung")
            assertIs<SocketPin.Default>(run.pair.pins.last(), "the rung after a refused standby link was not the default route")
            val passes = run.pair.passes
            val wakes = run.pair.feedTimer.wakes
            // Short of the idle timeout, which ends a connection no path carries.
            run.pair.runFor(15.seconds)
            assertTrue(run.pinned <= LADDER_RUNGS_IN_20S, "the standby link was asked ${run.pinned} times in 20 s")
            assertTrue(run.pair.passes - passes < PASSES_IN_15S, "${run.pair.passes - passes} loop passes in 15 s")
            assertTrue(run.pair.feedTimer.wakes - wakes < WAKES_IN_15S, "${run.pair.feedTimer.wakes - wakes} wakes in 15 s")
            assertIs<EdgeEnd.Open>(
                run.pair.client.connection
                    .end(),
                "a pin the io refuses ended the connection",
            )
        }

    /**
     * A standby link that attaches again as another network while the silence it served lasts is asked for again, at
     * once: every later rung toward the first one would pin to a network that is gone.
     */
    @Test
    fun aStandbyLinkThatAttachesAgainAsAnotherNetworkMidSilenceIsAskedAgain() =
        standbyRun { run ->
            run.pair.pinnedDark = true
            run.pair.defaultDark = true
            run.pair.runUntil(within = 30.seconds) { run.pinned >= 1 }
            run.pair.pinnedDark = false
            run.standby.attach(STANDBY_CELLULAR_AGAIN)
            val attachedAt = run.pair.now()
            run.pair.runUntil(within = 30.seconds) { run.carried.network == STANDBY_CELLULAR_AGAIN }
            val askedAt = run.pair.now()
            assertTrue(askedAt - attachedAt <= RETURN_BOUND.inWholeNanoseconds, "the new standby network waited ${askedAt - attachedAt} ns")
            assertIs<SocketPin.Network>(run.carried.pin)
        }

    /** A standby link that detaches mid-silence is let go: the silence goes down the default route, and nothing is pinned. */
    @Test
    fun aStandbyLinkThatDetachesMidSilenceLeavesTheSilenceToTheDefaultRoute() =
        standbyRun { run ->
            run.pair.pinnedDark = true
            run.pair.defaultDark = true
            run.pair.runUntil(within = 30.seconds) { run.pinned >= 1 }
            val pinned = run.pinned
            run.standby.detach()
            run.pair.runUntil(within = 5.seconds) { run.pair.pins.last() is SocketPin.Default }
            run.pair.runFor(10.seconds)
            assertEquals(pinned, run.pinned, "a detached standby link was asked for again")
        }

    /**
     * Parked on the standby link, idle, with no spare connection id: the way back is optional, so a return that cannot
     * be made is let pass, and the connection stays on the standby link that carries it.
     */
    @Test
    fun aReturnWithNoSpareIdLeavesAnIdleConnectionUp() {
        val spares = SpareIds()
        standbyRun(
            options =
                STANDBY_OPTIONS.withIdleTimeout(
                    (IdleTimeout.After.of(10.minutes) as IdleTimeout.After.Made.Ok).timeout,
                ),
            clientApi = {
                spares.over(it)
            },
        ) { run ->
            run.onStandby()
            run.stopEcho()
            spares.none = true
            run.pair.runFor(3.minutes)
            assertIs<EdgeEnd.Open>(
                run.pair.client.connection
                    .end(),
                "a way back that could not be made ended the connection",
            )
            assertIs<SocketPin.Network>(run.carried.pin)
        }
    }

    /**
     * A default link that stays dark leaves the connection on the standby link, which works, and is asked again on a
     * decaying schedule: 1 s, doubling, never past a minute, never given up. Each failed probe closes its second
     * socket: no more than two sockets are ever held.
     */
    @Test
    fun aDefaultLinkThatStaysDarkIsAskedOnADecayingScheduleWithoutLeavingTheStandbyLink() =
        standbyRun { run ->
            run.onStandby()
            val times = ArrayList<Long>()
            var asked = run.unpinned
            val passes = run.pair.passes
            val wakes = run.pair.feedTimer.wakes
            val until = run.pair.now() + TEN_MINUTES
            while (run.pair.now() < until) {
                run.pair.runFor(500.milliseconds)
                if (run.unpinned > asked) {
                    asked = run.unpinned
                    times += run.pair.now()
                }
            }
            val gaps = times.zipWithNext { a, b -> b - a }
            assertTrue(times.size >= 6, "the default link was asked only ${times.size} times in 10 minutes")
            assertTrue(gaps.zipWithNext().all { (a, b) -> b >= a - SLACK }, "the waits shrank: $gaps")
            assertTrue(gaps.last() <= MINUTE + 2 * SLACK, "the schedule stretched past a minute: $gaps")
            assertTrue(gaps.last() >= MINUTE / 2, "the schedule never decayed: $gaps")
            assertIs<SocketPin.Network>(run.carried.pin, "the connection left the working standby link")
            assertTrue(run.pair.mostClientSockets <= 2, "a third socket was held")
            assertTrue(run.pair.secondsClosed >= times.size - 1, "failed probes left their sockets open")
            assertTrue(run.pair.passes - passes < PASSES_IN_10_MIN, "${run.pair.passes - passes} loop passes in 10 minutes")
            assertTrue(run.pair.feedTimer.wakes - wakes < WAKES_IN_10_MIN, "${run.pair.feedTimer.wakes - wakes} wakes in 10 minutes")
        }

    /** A change of the platform's state restarts the return schedule from its first wait. */
    @Test
    fun aPlatformChangeWhileOnTheStandbyLinkRestartsTheReturnSchedule() =
        standbyRun { run ->
            run.onStandby()
            run.pair.runFor(120.seconds)
            val asked = run.unpinned
            run.monitor.state.value = NetworkState.Routable(STANDBY_WIFI, InternetAccess.Unobserved)
            val changedAt = run.pair.now()
            run.pair.runUntil(within = 30.seconds) { run.unpinned > asked }
            assertTrue(run.pair.now() - changedAt <= RETURN_BOUND.inWholeNanoseconds, "the change did not restart the schedule")
        }

    /**
     * Link addresses that change with the platform's state unchanged leave a decayed return schedule where it stood:
     * right after a scheduled ask has failed, an address change asks nothing for the waits that follow.
     */
    @Test
    fun linkAddressesChangingDoNotRestartTheReturnSchedule() =
        standbyRun { run ->
            run.onStandby()
            run.pair.runFor(120.seconds)
            val before = run.unpinned
            run.pair.runUntil(within = 70.seconds) { run.unpinned > before }
            val asked = run.unpinned
            // The probe it asked fails and its socket closes: a restart now would ask again within a second.
            val closed = run.pair.secondsClosed
            run.pair.runUntil(within = 30.seconds) { run.pair.secondsClosed > closed }
            run.monitor.linkAddresses.value = LinkAddresses.Reported(emptyMap())
            run.pair.runFor(5.seconds)
            assertEquals(asked, run.unpinned, "an address change restarted the decayed schedule")
        }

    /**
     * A return the default link cannot hold is a flap, and the next return is asked later; a return that holds past the
     * hold-down lets the next schedule start from its first wait.
     */
    @Test
    fun aReturnTheDefaultLinkCannotHoldWaitsLongerBeforeTheNext() =
        standbyRun { run ->
            // How long after a move onto the standby link its first return probe is asked.
            suspend fun askedAfterPark(): Long {
                run.onStandby()
                val parked = run.pair.now()
                val asked = run.unpinned
                run.pair.runUntil(within = 30.seconds) { run.unpinned > asked }
                return run.pair.now() - parked
            }
            val first = askedAfterPark()
            run.returned()
            val afterFlap = askedAfterPark()
            assertTrue(afterFlap > first, "a flap was returned from as soon as the first ($first, then $afterFlap)")
            run.returned()
            run.pair.runFor(HELD)
            val afterHeld = askedAfterPark()
            assertTrue(afterHeld < afterFlap, "a return that held did not start the schedule over ($afterHeld)")
            run.returned()
            assertEquals(3, run.pinned)
        }

    /**
     * Ten blips, each moving onto the standby link and back: every return validates, so a connection keeps its way back
     * for as long as it lives. Each move spends connection ids, which the peer must replace for it to go on.
     */
    @Test
    fun tenBlipsEachMoveOntoTheStandbyLinkAndEveryReturnValidates() =
        standbyRun { run ->
            repeat(BLIPS.count) { blip ->
                run.onStandby()
                run.returned()
                assertIs<EdgeEnd.Open>(
                    run.pair.client.connection
                        .end(),
                    "blip $blip ended the connection",
                )
                run.pair.runFor(HELD)
            }
            assertEquals(BLIPS.count, run.pinned)
        }

    private companion object {
        /** More than a connection has ids for (8), so the peer must replace them; a slow host goes the way itself. */
        val BLIPS = SearchBreadth.of(onDesktop = 10, onSlowHost = 3)

        /** The first return probe is asked 1 s after the move; its path validates within a few round trips. */
        val RETURN_BOUND = 5.seconds

        /** Past the hold-down of a return: the next move off the route does not count against it. */
        val HELD = 11.minutes

        /** Well short of the default route's ladder rung that would follow. */
        const val TAKEN_AT_ONCE = 300_000_000L

        /** The ladder's rungs in 20 s: 0, 0.25, 0.75, 1.75, 3.75, 7.75, 15.75 s, and one of slack. */
        const val LADDER_RUNGS_IN_20S = 8

        /** The ladder's first rung after an ask, and a round trip of slack. */
        const val ONE_RUNG = 400_000_000L

        val STANDBY_CELLULAR_AGAIN = NetworkId.Link(NetworkKind.Cellular, 9L)

        /** Far above what an echo every 250 ms costs, far below a loop spinning on a wake it never clears. */
        const val PASSES_IN_15S = 20_000L
        const val WAKES_IN_15S = 500L
        const val PASSES_IN_10_MIN = 400_000L
        const val WAKES_IN_10_MIN = 10_000L

        const val TEN_MINUTES = 600_000_000_000L
        const val MINUTE = 60_000_000_000L
        const val SLACK = 1_000_000_000L
    }
}

/** quiche's count of spare connection ids, read as none while [none] holds: a peer that replaced none of them. */
internal class SpareIds {
    @Volatile var none = false

    fun over(api: QuicheApi): QuicheApi =
        object : QuicheApi by api {
            override fun connAvailableDcids(conn: QuicheConn): Long = if (none) 0L else api.connAvailableDcids(conn)
        }
}
