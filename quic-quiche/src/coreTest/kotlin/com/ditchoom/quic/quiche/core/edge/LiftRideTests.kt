package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.network.StandbyLink
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.quiche.core.udp.SocketPin
import kotlinx.coroutines.CoroutineScope
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What two phones saw in one lift, down and up again, on virtual time: when each route carried and what the platform said, with the
 * measured lengths. Where the only network there is carries nothing, nothing can help but being back at once when it does.
 */
class LiftRideTests {
    /** Up, one phone: Wi-Fi silent for 9.9 s and still named by the platform, mobile there. Unmeasured on the ride: that it would have carried. */
    @Test
    fun aSilentWifiThePlatformStillNamesIsLeftForMobile() =
        ride { run ->
            run.pair.defaultDark = true
            run.pair.runUntil(within = 5.seconds) { run.standby.holds == 1 }
            run.pair.runFor(300.milliseconds)
            run.standby.attach()
            run.pair.runFor(9.9.seconds)
            assertIs<SocketPin.Network>(run.carried.pin)
            run.waited("a Wi-Fi silent for 9.9 s, mobile there", 1.5.seconds)
        }

    /** Down, the same phone: Wi-Fi stops, mobile is the default a few seconds later and dead itself for 27 s. */
    @Test
    fun mobileThatIsDeadForHalfAMinuteAnswersSoonAfterItCarries() =
        ride { run ->
            run.pair.defaultDark = true
            run.pair.pinnedDark = true
            run.pair.runFor(5.seconds)
            run.monitor.names(STANDBY_CELLULAR)
            run.pair.runFor(26.9.seconds)
            run.monitor.saysTheSame()
            run.pair.runFor(200.milliseconds)
            run.carriesAgain("mobile, the default, dead for 27 s, news 0.2 s before it carries", 2.5.seconds)
        }

    /** Down, the other phone: Wi-Fi gone, moved to mobile within two seconds, and that path carries nothing for the 6 s after the move. */
    @Test
    fun aPathThatStopsRightAfterTheMoveOntoItAnswersSoonAfterItCarries() =
        ride { run ->
            run.pair.defaultDark = true
            run.pair.runFor(1.seconds)
            run.monitor.names(STANDBY_CELLULAR)
            run.pair.defaultDark = false
            run.pair.runFor(1.seconds)
            run.pair.defaultDark = true
            run.pair.runFor(6.seconds)
            run.carriesAgain("mobile silent for 6 s right after the move", 2.5.seconds)
        }

    /** Up, that phone: on mobile, with no other network, and silent for 9.9 s in the middle of the ride. */
    @Test
    fun mobileThatStopsWithNothingElseThereAnswersSoonAfterItCarries() =
        ride { run ->
            run.monitor.names(STANDBY_CELLULAR)
            run.pair.runFor(6.seconds)
            run.pair.defaultDark = true
            run.pair.runFor(9.9.seconds)
            run.carriesAgain("mobile alone, silent for 9.9 s", 2.5.seconds)
        }

    /** The default route carries from now on: the app has an answer within [bound]. */
    private suspend fun StandbyRun.carriesAgain(
        what: String,
        bound: Duration,
    ) {
        pair.defaultDark = false
        val from = pair.now()
        longestWait = 0L
        pair.runUntil(within = 60.seconds) { longestWait > 0L }
        val after = ((pair.now() - from) / 1_000_000L).milliseconds
        println("[lift] $what: answered $after after it carries")
        assertTrue(after <= bound, "$what: $after")
        pair.runFor(3.seconds)
        assertIs<EdgeEnd.Open>(pair.client.connection.end())
    }

    private fun StandbyRun.waited(
        what: String,
        bound: Duration,
    ) {
        val waited = (longestWait / 1_000_000L).milliseconds
        println("[lift] $what: the app waited $waited")
        assertTrue(waited <= bound, "$what: $waited")
    }

    private fun ride(body: suspend CoroutineScope.(StandbyRun) -> Unit) =
        standbyRun(
            STANDBY_OPTIONS
                .withStandbyLink(StandbyLink.OnDemand)
                .withIdleTimeout((IdleTimeout.After.of(60.seconds) as IdleTimeout.After.Made.Ok).timeout),
            attached = false,
        ) { run ->
            run.pair.runFor(3.seconds)
            run.longestWait = 0L
            body(run)
        }
}
