package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.StandbyLink
import com.ditchoom.quic.quiche.core.udp.SocketPin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A move given up as its path answers costs the client none of the ids its peer lets it move with. */
class AbandonedMoveIdsVirtualTests {
    /**
     * A Wi-Fi that stops for a second, again and again: each time mobile is asked for, answers just after Wi-Fi does, and is given up.
     * Every id comes back, and the Wi-Fi that then dies for good is left as fast as the first time.
     */
    @Test
    fun movesGivenUpAsTheirPathAnswersLeaveEveryIdForTheNext() =
        standbyRun(
            STANDBY_OPTIONS
                .withStandbyLink(StandbyLink.OnDemand)
                .withIdleTimeout((IdleTimeout.After.of(120.seconds) as IdleTimeout.After.Made.Ok).timeout),
            attached = false,
        ) { run ->
            run.pair.runFor(3.seconds)
            val spare = run.pair.clientSpareIds()
            repeat(MORE_THAN_THE_IDS) {
                run.pair.defaultDark = true
                run.pair.runFor(1.seconds)
                run.pair.defaultDark = false
                run.pair.runFor(AS_WIFI_ANSWERS)
                run.standby.attach()
                run.pair.runFor(5.seconds)
                run.standby.detach()
                run.pair.runFor(PAST_THE_LONGEST_PAUSE)
                assertEquals(spare, run.pair.clientSpareIds(), "ids left after stop $it")
            }
            assertTrue(run.pinned >= MORE_THAN_THE_IDS, "only ${run.pinned} moves were asked for")
            run.standby.attach()
            run.pair.defaultDark = true
            run.pair.runUntil(within = 3.seconds) { run.carried.pin is SocketPin.Network }
        }

    private companion object {
        const val MORE_THAN_THE_IDS = 9

        /** Mobile comes when Wi-Fi carries again and its first answer is still on its way. */
        val AS_WIFI_ANSWERS = 15.milliseconds

        /** No claim is held back for the needless ones before it. */
        val PAST_THE_LONGEST_PAUSE = 1_800.seconds
    }
}
