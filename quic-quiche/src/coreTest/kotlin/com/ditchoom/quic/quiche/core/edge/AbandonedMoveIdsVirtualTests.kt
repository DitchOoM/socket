package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.network.StandbyLink
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.testkit.search.SearchBreadth
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** A move given up as its path answers costs the client none of the ids its peer lets it move with. */
class AbandonedMoveIdsVirtualTests {
    /**
     * A Wi-Fi that stops for a second, again and again: each time mobile is asked for, answers just after Wi-Fi does, and is given up.
     * Every id comes back, and the Wi-Fi that then dies for good is left as fast as the first time.
     */
    private val moreThanTheIds = IDS.count + 1

    @Test
    fun movesGivenUpAsTheirPathAnswersLeaveEveryIdForTheNext() =
        standbyRun(
            STANDBY_OPTIONS
                .withActiveConnectionIdLimit(IDS.count.toLong())
                .withStandbyLink(StandbyLink.OnDemand)
                .withIdleTimeout((IdleTimeout.After.of(120.seconds) as IdleTimeout.After.Made.Ok).timeout),
            attached = false,
        ) { run ->
            run.pair.runFor(3.seconds)
            val spare = run.pair.clientSpareIds()
            repeat(moreThanTheIds) {
                run.pair.defaultDark = true
                run.pair.runFor(1.seconds)
                run.pair.defaultDark = false
                run.pair.runFor(AS_WIFI_ANSWERS)
                run.standby.attach()
                run.pair.runFor(5.seconds)
                run.standby.detach()
                run.pair.runFor(pastThePauseAfter(stop = it))
                assertEquals(spare, run.pair.clientSpareIds(), "ids left after stop $it")
            }
            assertTrue(run.pinned >= moreThanTheIds, "only ${run.pinned} moves were asked for")
            run.standby.attach()
            run.pair.defaultDark = true
            run.pair.runUntil(within = 3.seconds) { run.carried.pin is SocketPin.Network }
        }

    private companion object {
        /** The ids the client may hold of its peer: quiche's default 8 on the desktop, 3 (the fewest that leave one for a move) on a slow host, where each round costs the same and the claim is the same. */
        val IDS = SearchBreadth.of(onDesktop = 8, onSlowHost = 3)

        /** Mobile comes when Wi-Fi carries again and its first answer is still on its way. */
        val AS_WIFI_ANSWERS = 15.milliseconds

        /** No claim is held back for the needless ones before it: the pause after each is twice the last, 30 minutes at most (`StandbyPace`). */
        fun pastThePauseAfter(stop: Int): Duration = minOf(1.minutes * (1 shl stop), 30.minutes)
    }
}
