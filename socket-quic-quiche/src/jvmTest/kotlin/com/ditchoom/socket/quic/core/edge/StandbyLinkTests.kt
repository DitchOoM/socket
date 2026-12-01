package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.LinkAddresses
import com.ditchoom.socket.quic.RouteSource
import com.ditchoom.socket.quic.core.udp.SocketPin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * [com.ditchoom.socket.quic.StandbyLink.KeepCellularReady] on a real core pair on virtual time, its network feed real:
 * a silent path moves onto the standby link through the one move mechanism (a second socket, pinned), and the
 * connection asks its way back to the default route on a schedule. Where the socket is comes only from what the loop
 * writes ([com.ditchoom.socket.quic.core.conn.CarriedCell]).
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
     * A standby link the io cannot pin is refused typed, and asked again on the ladder's backoff, never in a loop; the
     * connection stays up.
     */
    @Test
    fun aFailingStandbyLinkIsRetriedOnTheBackoffNotInALoop() =
        standbyRun { run ->
            run.pair.refusePins = true
            run.pair.defaultDark = true
            // Short of the idle timeout, which ends a connection no path carries.
            run.pair.runFor(20.seconds)
            assertTrue(run.pinned in 1..LADDER_RUNGS_IN_20S, "the standby link was asked ${run.pinned} times in 20 s")
            assertEquals(0, run.pair.opensAsked, "a refused pin opened a socket")
            assertIs<EdgeEnd.Open>(
                run.pair.client.connection
                    .end(),
                "a pin the io refuses ended the connection",
            )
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
        }

    /** A change the platform reports restarts the return schedule from its first wait. */
    @Test
    fun aPlatformChangeWhileOnTheStandbyLinkRestartsTheReturnSchedule() =
        standbyRun { run ->
            run.onStandby()
            run.pair.runFor(120.seconds)
            val asked = run.unpinned
            run.monitor.linkAddresses.value = LinkAddresses.Reported(emptyMap())
            val changedAt = run.pair.now()
            run.pair.runUntil(within = 30.seconds) { run.unpinned > asked }
            assertTrue(run.pair.now() - changedAt <= RETURN_BOUND.inWholeNanoseconds, "the change did not restart the schedule")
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
            run.pair.runFor(70.seconds)
            val afterHeld = askedAfterPark()
            assertTrue(afterHeld < afterFlap, "a return that held did not start the schedule over ($afterHeld)")
            assertEquals(3, run.pinned)
        }

    private companion object {
        /** The first return probe is asked 1 s after the move; its path validates within a few round trips. */
        val RETURN_BOUND = 5.seconds

        /** Well short of the default route's ladder rung that would follow. */
        const val TAKEN_AT_ONCE = 300_000_000L

        /** The ladder's rungs in 20 s: 0, 0.25, 0.75, 1.75, 3.75, 7.75, 15.75 s, and one of slack. */
        const val LADDER_RUNGS_IN_20S = 8

        const val TEN_MINUTES = 600_000_000_000L
        const val MINUTE = 60_000_000_000L
        const val SLACK = 1_000_000_000L
    }
}
