package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkUse
import com.ditchoom.network.StandbyLink
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.StandbyLinkChange
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.testkit.search.SearchBreadth
import com.ditchoom.transport.network.RadioTerms
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * A client on a platform that keeps no radio ready but says at once whether one could be used, and nothing of roaming, as an iPhone
 * does: what it claims, when it moves, and what it leaves alone. Real core and feed, virtual time.
 */
class ClaimedRadioTests {
    /** Mobile there all along: when a dead Wi-Fi is noticed, and when data flows again. */
    @Test
    fun aDeadWifiIsLeftForMobileWithinASecond() =
        claimed(StandbyLink.OnDemand) { run ->
            run.pair.runFor(3.seconds)
            run.pair.defaultDark = true
            val from = run.pair.now()
            run.pair.runUntil(within = 10.seconds) { run.standby.holds == 1 }
            val noticed = run.since(from)
            run.pair.runFor(SYSTEM_ANSWERS)
            run.standby.attach(STANDBY_CELLULAR, RadioTerms.RoamingUnsaid)
            run.pair.runUntil(within = 10.seconds) { run.carried.pin is SocketPin.Network }
            val moved = run.since(from)
            println("[claimed radio] Wi-Fi dead: noticed after $noticed, mobile carries after $moved")
            assertTrue(noticed <= 850.milliseconds, "$noticed")
            assertTrue(moved <= 1.seconds, "$moved")
            run.returned()
            run.pair.runFor(1.seconds)
            assertEquals(1, run.standby.releases)
        }

    /** Without a word on roaming, "not while roaming" means: never mobile. Wi-Fi beside mobile roams nowhere. */
    @Test
    fun notRoamingClaimsNoMobileThatMayBeRoamingButClaimsWifi() {
        claimed(StandbyLink.OnDemandNotRoaming) { run ->
            run.pair.runFor(3.seconds)
            run.pair.defaultDark = true
            run.pair.runFor(20.seconds)
            assertEquals(0, run.standby.holds)
        }
        claimed(StandbyLink.OnDemandNotRoaming) { run ->
            run.monitor.names(STANDBY_CELLULAR)
            run.standby.ahead = RadioTerms.Said(NetworkUse.Home)
            run.standby.attach(STANDBY_WIFI)
            run.pair.runFor(3.seconds)
            run.pair.defaultDark = true
            run.pair.runUntil(within = 10.seconds) { run.pinned == 1 }
            assertEquals(listOf<NetworkKind.Radio>(NetworkKind.Wifi), run.standby.asked)
        }
    }

    @Test
    fun aNetworkInLowDataModeIsGivenBackAndNotMovedOnto() =
        claimed(StandbyLink.OnDemand) { run ->
            run.pair.runFor(3.seconds)
            run.pair.defaultDark = true
            run.pair.runUntil(within = 10.seconds) { run.standby.holds == 1 }
            run.standby.attach(use = NetworkUse.Forbidden)
            run.pair.runFor(100.milliseconds)
            assertEquals(1, run.standby.releases)
            run.pair.runFor(10.seconds)
            assertEquals(0, run.pinned)
            assertEquals(1, run.standby.holds, "claimed again for the same silence")
        }

    @Test
    fun cellularCannotBeKeptReady() =
        claimed(StandbyLink.OnDemand) { run ->
            val change =
                run.pair.client.connection
                    .changeStandbyLink(StandbyLink.KeepCellularReady)
            assertEquals(QuicRefusal.Platform.StandbyLinkNotHeld, assertIs<StandbyLinkChange.Refused>(change).refusal)
            run.pair.runFor(3.seconds)
            assertEquals(0, run.standby.holds)
        }

    /** The device slept for an hour with a claim open, no clock of the connection running: the first news after gives the claim back. */
    @Test
    fun aClaimDoesNotOutliveASleep() =
        claimed(StandbyLink.OnDemand) { run ->
            run.pair.runFor(3.seconds)
            run.pair.defaultDark = true
            run.pair.runUntil(within = 10.seconds) { run.standby.holds == 1 }
            run.pair.runFor(3.seconds)
            assertEquals(0, run.standby.releases)
            run.pair.feedTimer.slept += 1.hours.inWholeNanoseconds
            run.monitor.saysTheSame()
            run.pair.runFor(10.milliseconds)
            assertEquals(1, run.standby.releases)
            assertEquals(0, run.pinned)
        }

    /**
     * A chatty app for an hour on a Wi-Fi that stops for a while every so often, mobile there each time it is claimed: at most one claim
     * for a stop, and the hour is spent on Wi-Fi.
     */
    @Test
    fun claimsInAnHourOnABadWifi() {
        for ((stall, every, most) in HOURS.of(
            listOf(
                Triple(1.seconds, 30.seconds, 6),
                Triple(3.seconds, 120.seconds, 30),
                Triple(5.seconds, 60.seconds, 60),
            ),
        )) {
            claimed(StandbyLink.OnDemand, answersAtOnce = true) { run ->
                run.pair.runFor(3.seconds)
                var onMobile = Duration.ZERO
                repeat((MINUTES.count.minutes / every).toInt()) {
                    run.pair.defaultDark = true
                    onMobile += run.mobileOver(stall)
                    run.pair.defaultDark = false
                    onMobile += run.mobileOver(every - stall)
                }
                println(
                    "[claimed radio] Wi-Fi stops for $stall every $every: ${run.standby.holds} claims, ${run.pinned} moves asked and " +
                        "$onMobile on mobile in ${MINUTES.count} minutes",
                )
                assertTrue(run.standby.holds <= most, "${run.standby.holds} claims for $stall every $every")
                assertTrue(onMobile <= 4.minutes, "$onMobile on mobile for $stall every $every")
                assertIs<EdgeEnd.Open>(
                    run.pair.client.connection
                        .end(),
                )
            }
        }
    }

    private suspend fun StandbyRun.mobileOver(length: Duration): Duration {
        var on = Duration.ZERO
        repeat((length / STEP).toInt()) {
            pair.runFor(STEP)
            if (carried.pin is SocketPin.Network) on += STEP
        }
        return on
    }

    private fun StandbyRun.since(at: Long): Duration = ((pair.now() - at) / 1_000_000L).milliseconds

    private fun claimed(
        link: StandbyLink,
        answersAtOnce: Boolean = false,
        body: suspend (StandbyRun) -> Unit,
    ) {
        val standby = ScriptedStandby()
        standby.ahead = RadioTerms.RoamingUnsaid
        if (answersAtOnce) standby.attach(STANDBY_CELLULAR, RadioTerms.RoamingUnsaid)
        standbyRun(
            STANDBY_OPTIONS
                .withStandbyLink(link)
                .withIdleTimeout((IdleTimeout.After.of(120.seconds) as IdleTimeout.After.Made.Ok).timeout),
            attached = false,
            standby = standby,
            source = standby.claimable,
        ) { run -> body(run) }
    }

    private companion object {
        /** The three bad Wi-Fis of the hour, each an hour of virtual time: the first on a slow host. */
        val HOURS = SearchBreadth.of(onDesktop = 3, onSlowHost = 1)

        /** The hour of each; a quarter of it on a slow host. */
        val MINUTES = SearchBreadth.of(onDesktop = 60, onSlowHost = 15)

        /** A path monitor's first word. */
        val SYSTEM_ANSWERS = 10.milliseconds
        val STEP = 500.milliseconds
    }
}
