package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.network.InternetAccess
import com.ditchoom.network.NetworkState
import com.ditchoom.quic.quiche.RouteSource
import com.ditchoom.quic.quiche.core.path.sameAddress
import com.ditchoom.quic.quiche.core.testing.pathKeyOf
import com.ditchoom.quic.quiche.core.udp.SocketPin
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * What a Wi-Fi that is up and carries nothing costs a phone while mobile carries the connection. The old rule asked it once a second, about 960
 * packets in 16 minutes; here the packets the new rule sends are counted against a bound of 80, and so is how long the way back takes once the
 * link carries.
 */
class DeadWifiCostVirtualTests {
    /** What went into the dead link in the [window] after the first ten minutes, and what the connection asked of it. */
    private class Cost(
        val packets: Int,
        val bytes: Int,
        val asks: Int,
    ) {
        override fun toString(): String = "$packets packets, $bytes bytes, $asks sockets"
    }

    private suspend fun StandbyRun.costOf(length: Duration): Cost {
        pair.lostOnDefault.clear()
        val asked = unpinned
        pair.runFor(length)
        return Cost(pair.lostOnDefault.size, pair.lostOnDefault.sum(), unpinned - asked)
    }

    @Test
    fun aWifiLeftForMobileIsAskedAFewPacketsAMinute() =
        standbyRun { run ->
            run.onStandby()
            val first = run.costOf(16.minutes)
            val steady = run.costOf(10.minutes)
            assertIs<SocketPin.Network>(run.carried.pin, "the connection left the link that works")
            assertTrue(first.packets <= PACKETS_IN_16_MIN, "the first 16 minutes cost $first")
            assertTrue(steady.packets <= PACKETS_IN_10_MIN, "ten minutes cost $steady")
            run.pair.defaultDark = false
            val carriesAt = run.pair.now()
            run.pair.runUntil(within = 2.minutes) { run.carried.pin is SocketPin.Default }
            val took = run.pair.now() - carriesAt
            assertTrue(
                took <= BACK_WITH_NO_WORD.inWholeNanoseconds,
                "with no word of the platform the way back took ${took / 1_000_000} ms",
            )
        }

    @Test
    fun aWordOfThePlatformBringsTheConnectionBackAtOnce() =
        standbyRun { run ->
            run.onStandby()
            run.pair.runFor(16.minutes)
            run.pair.defaultDark = false
            val carriesAt = run.pair.now()
            run.monitor.names(STANDBY_ETHERNET)
            run.pair.runUntil(within = 2.minutes) { run.carried.pin is SocketPin.Default }
            val took = run.pair.now() - carriesAt
            assertTrue(took <= BACK_AFTER_A_WORD.inWholeNanoseconds, "the way back took ${took / 1_000_000} ms")
        }

    /** The system prefers a Wi-Fi as the phone joins it, and its route leaves from there: the connection asks, and stays where it is answered. */
    @Test
    fun aNewDefaultRouteThatCarriesNothingIsAskedAFewPacketsAMinute() =
        standbyRun { run ->
            run.pair.runFor(5.seconds)
            val dead = pathKeyOf(DEAD_WIFI, 0)
            run.pair.darkHosts += dead
            run.pair.unpinnedHost = dead
            run.route = RouteSource.Resolved(DEAD_WIFI)
            run.monitor.names(STANDBY_ETHERNET)
            val first = run.costOf(16.minutes)
            // What a phone says of an unchanged network now and then: its signal, its speed.
            repeat(60) {
                run.monitor.saysTheSame()
                run.pair.runFor(10.seconds)
            }
            val steady = run.costOf(10.minutes)
            assertTrue(first.packets <= PACKETS_IN_16_MIN, "the first 16 minutes cost $first")
            assertTrue(steady.packets <= PACKETS_IN_10_MIN, "ten minutes cost $steady")
            assertTrue(run.longestWait <= 1.seconds.inWholeNanoseconds, "the app waited ${run.longestWait / 1_000_000} ms meanwhile")
            run.pair.darkHosts.clear()
            // The platform finds that it carries, and says so.
            val before = run.unpinned
            run.monitor.state.value = NetworkState.Routable(STANDBY_ETHERNET, InternetAccess.Unobserved)
            run.pair.runUntil(within = BACK_AFTER_A_WORD) { run.unpinned > before && run.carried.local.sameAddress(dead) }
        }

    private companion object {
        const val DEAD_WIFI = "127.0.0.9"
        const val PACKETS_IN_16_MIN = 80
        const val PACKETS_IN_10_MIN = 35
        val BACK_AFTER_A_WORD = 3.seconds

        /** The longest wait between two questions, and the answer. */
        val BACK_WITH_NO_WORD = 62.seconds
    }
}
