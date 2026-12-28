package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.network.StandbyLink
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.testkit.search.SearchBreadth
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * A Wi-Fi that stops for a while now and then under a chatty app, mobile there each time it is claimed: how long the connection is
 * on mobile, how often it asks for it, and how long the app waits. Real core and feed, virtual time, a round trip of 60 ms.
 */
class WifiThatStopsTests {
    /** One Wi-Fi: it stops for [stop] every [every], and mobile takes [attach] to come. */
    private class Case(
        val stop: Duration,
        val every: Duration,
        val attach: Duration,
    ) {
        override fun toString() = "$stop every $every, mobile after $attach"
    }

    private class Hour(
        val mobile: Duration,
        val claims: Int,
        val longest: Duration,
        /** How long the app waits when the Wi-Fi dies for good: right after that hour, and once it held for long. */
        val deadAfter: Duration,
        val deadLater: Duration,
    )

    @Test
    fun aWifiThatStopsNowAndThenCostsLittleMobileData() {
        for (case in CASES.of(
            listOf(
                Case(1.seconds, 30.seconds, 10.milliseconds),
                Case(3.seconds, 2.minutes, 300.milliseconds),
                Case(5.seconds, 1.minutes, 300.milliseconds),
            ),
        )) {
            val hour = hourOf(case)
            println(
                "[wifi stops] $case: ${hour.mobile} on mobile, ${hour.claims} claims, longest wait ${hour.longest}, " +
                    "dead for good ${hour.deadAfter}, after it held ${hour.deadLater}",
            )
            assertTrue(hour.mobile <= 4.minutes, "$case: ${hour.mobile} on mobile")
            assertTrue(hour.longest <= 3.seconds, "$case: the app waited ${hour.longest}")
            assertTrue(hour.deadAfter <= 3.seconds, "$case: a dead Wi-Fi was left after ${hour.deadAfter}")
            assertTrue(hour.deadLater <= 1.seconds + case.attach, "$case: a Wi-Fi that held was left after ${hour.deadLater}")
        }
    }

    /** One that dies a few seconds after each return does not work: the way back gets longer, and the app stops waiting. */
    @Test
    fun aWifiThatDiesSoonAfterEachReturnIsLeftAloneEverLonger() =
        wifi(300.milliseconds) { run ->
            var stops = 0
            val until = run.pair.now() + MINUTES.count.minutes.inWholeNanoseconds
            while (run.pair.now() < until) {
                run.pair.defaultDark = true
                run.pair.runUntil(within = 30.seconds) { run.carried.pin is SocketPin.Network }
                stops++
                run.pair.defaultDark = false
                run.pair.runUntil(within = 700.seconds) { run.carried.pin is SocketPin.Default }
                run.pair.runFor(3.seconds)
            }
            println(
                "[wifi stops] dies 3 s after each return: $stops times in ${MINUTES.count} minutes, longest wait ${run.longestWait / 1_000_000} ms",
            )
            assertTrue(stops <= 20, "$stops stops")
        }

    private fun hourOf(case: Case): Hour {
        lateinit var hour: Hour
        wifi(case.attach) { run ->
            var mobile = Duration.ZERO

            suspend fun over(length: Duration) =
                repeat((length / STEP).toInt()) {
                    run.pair.runFor(STEP)
                    if (run.carried.pin is SocketPin.Network) mobile += STEP
                }
            repeat((MINUTES.count.minutes / case.every).toInt()) {
                run.pair.defaultDark = true
                over(case.stop)
                run.pair.defaultDark = false
                over(case.every - case.stop)
            }
            val longest = run.longestWait
            val claims = run.standby.holds
            val deadAfter = dies(run)
            run.pair.runFor(LONG)
            hour = Hour(mobile, claims, longest.asMillis(), deadAfter, dies(run))
        }
        return hour
    }

    /** The Wi-Fi carries, dies, and stays dead for 40 s: how long the app waits for an answer. */
    private suspend fun dies(run: StandbyRun): Duration {
        run.pair.runUntil(within = 700.seconds) { run.carried.pin is SocketPin.Default }
        run.pair.runFor(5.seconds)
        run.longestWait = 0L
        run.pair.defaultDark = true
        run.pair.runUntil(within = 40.seconds) { run.carried.pin is SocketPin.Network }
        run.pair.runFor(1.seconds)
        val waited = run.longestWait
        run.pair.defaultDark = false
        return waited.asMillis()
    }

    private fun Long.asMillis() = (this / 1_000_000L).milliseconds

    private fun wifi(
        attach: Duration,
        body: suspend CoroutineScope.(StandbyRun) -> Unit,
    ) {
        val standby = ScriptedStandby()
        standbyRun(
            STANDBY_OPTIONS
                .withStandbyLink(StandbyLink.OnDemand)
                .withIdleTimeout((IdleTimeout.After.of(120.seconds) as IdleTimeout.After.Made.Ok).timeout),
            attached = false,
            standby = standby,
            source = standby.claimable,
        ) { run ->
            standby.onHold = {
                standby.detach()
                val mine = standby.holds
                launch {
                    run.pair.feedTimer.until(run.pair.feedTimer.now() + attach.inWholeNanoseconds)
                    if (standby.holds == mine && standby.releases < mine) standby.attach()
                }
            }
            run.pair.runFor(3.seconds)
            run.longestWait = 0L
            body(run)
            assertIs<EdgeEnd.Open>(
                run.pair.client.connection
                    .end(),
            )
        }
    }

    private companion object {
        /** The three Wi-Fis that stop, each an hour of virtual time: the first on a slow host. */
        val CASES = SearchBreadth.of(onDesktop = 3, onSlowHost = 1)

        /** The hour of each; a quarter of it on a slow host. */
        val MINUTES = SearchBreadth.of(onDesktop = 60, onSlowHost = 15)

        val STEP = 100.milliseconds

        /** Past the ten minutes a short stop is remembered, the longest way back before them included. */
        val LONG = 25.minutes
    }
}
