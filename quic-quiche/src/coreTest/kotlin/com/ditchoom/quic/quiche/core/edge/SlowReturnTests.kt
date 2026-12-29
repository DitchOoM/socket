package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.network.StandbyLink
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.testkit.search.SearchBreadth
import com.ditchoom.transport.network.Spread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The way back from the standby link to a default route that answers, but badly: a connection returns only to a path that
 * answers in time for the one it leaves, and one it keeps leaving is returned to ever later. Real core and feed, virtual
 * time.
 */
class SlowReturnTests {
    /** Wi-Fi answers after 620 ms, where 615 ms is late for mobile's 60 ms: the connection stays on mobile, and goes back once Wi-Fi is quick again. */
    @Test
    fun aDefaultRouteThatAnswersLateIsNotReturnedTo() {
        for (link in LINKS.of(listOf(StandbyLink.OnDemand, StandbyLink.KeepReady))) {
            standbyRun(STANDBY_OPTIONS.withStandbyLink(link)) { run ->
                run.onStandby()
                run.pair.defaultSlower = 280.milliseconds
                run.pair.defaultDark = false
                var returned = 0
                repeat(SECONDS_IN_TEN_MINUTES) {
                    run.pair.runFor(1.seconds)
                    if (run.carried.pin is SocketPin.Default) returned++
                }
                assertTrue(
                    returned == 0 && run.pinned == 1,
                    "$link: on the slow route for $returned s of 10 min, ${run.pinned} moves off it",
                )
                run.pair.defaultSlower = 0.seconds
                run.pair.runUntil(within = 2.minutes) { run.carried.pin is SocketPin.Default }
                assertIs<SocketPin.Default>(run.carried.pin, "$link: not back on a quick route")
            }
        }
    }

    /** A Wi-Fi that is dead for 20 s a minute after each return: the connection stays longer on mobile each time. */
    @Test
    fun aDefaultRouteThatFailsAMinuteAfterEachReturnIsLeftForLonger() =
        standbyRun(STANDBY_OPTIONS.withStandbyLink(StandbyLink.OnDemand)) { run ->
            run.pair.runFor(3.seconds)
            val until = run.pair.now() + MINUTES.count.minutes.inWholeNanoseconds
            while (run.pair.now() < until) {
                run.pair.defaultDark = true
                run.pair.runUntil(within = 10.seconds) { run.carried.pin is SocketPin.Network }
                run.pair.runFor(DEAD)
                run.pair.defaultDark = false
                run.pair.runUntil(within = 60.minutes) { run.carried.pin is SocketPin.Default || run.pair.now() >= until }
                run.pair.runFor(MINUTE_AND_MORE)
            }
            println("[return] ${run.pinned} moves off a route that fails a minute after each return, in ${MINUTES.count} minutes")
            assertTrue(run.pinned <= SWINGS_IN_AN_HOUR, "moved off the route ${run.pinned} times in an hour")
        }

    /**
     * Clients that left one Wi-Fi in the same instant try it again each at a time of its own, a fifth of the pause apart at the most: when,
     * its connection's name says, and says it again in a replay.
     */
    @Test
    fun clientsThatLeftOneWifiDoNotTryItAgainTogether() {
        val tries = listOf("a", "b", "c", "a").map { triesOfTheWayBack(Spread.ofConnection(it)) }
        assertEquals(tries.first(), tries.last(), "the same name tried at other times")
        assertEquals(3, tries.map { it.last() }.distinct().size, "tried together: $tries")
    }

    /** When a client on mobile tried a dark Wi-Fi again, four times, in nanoseconds since the first. */
    private fun triesOfTheWayBack(spread: Spread): List<Long> {
        val tries = ArrayList<Long>()
        standbyRun(STANDBY_OPTIONS.withStandbyLink(StandbyLink.KeepReady), spread = spread) { run ->
            run.onStandby()
            repeat(4) {
                val asked = run.unpinned
                run.pair.runUntil(within = 30.seconds) { run.unpinned > asked }
                tries += run.pair.now()
            }
        }
        return tries.map { it - tries.first() }
    }

    private companion object {
        /** The two standby links of the slow route, ten virtual minutes each: the first on a slow host. */
        val LINKS = SearchBreadth.of(onDesktop = 2, onSlowHost = 1)

        /** The hour of failing returns; a quarter of it on a slow host. */
        val MINUTES = SearchBreadth.of(onDesktop = 60, onSlowHost = 15)

        const val SECONDS_IN_TEN_MINUTES = 600
        val MINUTE_AND_MORE = 65.seconds
        val DEAD = 20.seconds
        const val SWINGS_IN_AN_HOUR = 16
    }
}
