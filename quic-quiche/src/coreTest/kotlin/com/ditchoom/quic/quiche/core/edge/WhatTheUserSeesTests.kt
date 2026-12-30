@file:OptIn(ExperimentalMultipathApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.quic.ExperimentalMultipathApi
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.KeepAlivePolicy
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicMultipath
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * How long an application that asks something every 250 ms waits for its next answer when its networks change, with a second path of the
 * connection and with one path that moves: the same network of 60 ms there and back, the same draws, virtual time. Every number is printed.
 */
class WhatTheUserSeesTests {
    /** Wi-Fi carries nothing from one moment to the next. */
    @Test
    fun wifiDiesSuddenly() =
        compared("Wi-Fi dies suddenly") { run ->
            run.longestWait = 0L
            run.onStandby()
            run.pair.runFor(3.seconds)
            run.longestWait.nanoseconds
        }

    /** Wi-Fi loses a little more every 100 ms until it carries nothing after ten seconds, and answers ever later. */
    @Test
    fun wifiFades() =
        compared("Wi-Fi fades over 10 s") { run ->
            run.longestWait = 0L
            repeat(STEPS) { step ->
                run.pair.defaultLoss = (step + 1).toDouble() / STEPS
                run.pair.defaultSlower = (step * 2).milliseconds
                run.pair.runFor(100.milliseconds)
            }
            run.pair.runFor(10.seconds)
            run.longestWait.nanoseconds
        }

    /** Wi-Fi works again after ten seconds: the longest wait while the connection goes back. */
    @Test
    fun wifiComesBack() =
        compared("Wi-Fi comes back") { run ->
            run.onStandby()
            run.pair.runFor(10.seconds)
            run.longestWait = 0L
            val from = run.pair.now()
            run.returned()
            println("[multipath] back on Wi-Fi after ${(run.pair.now() - from).nanoseconds}")
            run.pair.runFor(3.seconds)
            run.longestWait.nanoseconds
        }

    /**
     * Neither network carries anything for about a minute, then Wi-Fi does: the waits from there. How long one is depends on where in the
     * pauses between two questions the network came back, so it is taken at many moments, and the middle and the longest are compared.
     */
    @Test
    fun bothGoneForAMinute() {
        val (two, one) =
            listOf(TWO, ONE).map { options ->
                List(MOMENTS) { moment ->
                    var wait = Duration.INFINITE
                    standbyRun(options.idleFor(300.seconds), delivery = Delivery.ToAddress) { run ->
                        run.pair.runFor(3.seconds)
                        run.pair.defaultDark = true
                        run.pair.pinnedDark = true
                        run.pair.runFor(60.seconds + 300.milliseconds * moment)
                        val before = run.answers
                        val from = run.pair.now()
                        run.pair.defaultDark = false
                        run.pair.runUntil(within = 120.seconds) { run.answers > before }
                        wait = (run.pair.now() - from).nanoseconds
                    }
                    wait
                }.sorted()
            }
        println("[multipath] both gone for a minute, waits once Wi-Fi is back: $two with two paths")
        println("[multipath] both gone for a minute, waits once Wi-Fi is back: $one with one")
        assertTrue(
            two[MOMENTS / 2] <= one[MOMENTS / 2] + 1.seconds && two.last() <= one.last() + 1.seconds,
            "$two with two paths, $one with one",
        )
    }

    /** The server is at another address from now on: nothing sent to the old one arrives, and QUIC has no word for it. */
    @Test
    fun theServersAddressChanges() =
        compared("the server's address changes: the end of the connection", idle = 30.seconds, slack = 30.seconds) { run ->
            val from = run.pair.now()
            run.pair.defaultDark = true
            run.pair.pinnedDark = true
            run.pair.runUntil(within = 300.seconds) {
                run.pair.client.connection
                    .end() is EdgeEnd.Ended
            }
            (run.pair.now() - from).nanoseconds
        }

    /** An hour in which the application says nothing, and only the keep-alive of the connection runs: what the second network carries. */
    @Test
    fun aQuietHour() {
        for ((name, options) in listOf("two paths" to TWO, "one path" to ONE)) {
            standbyRun(options.withKeepAlive(EVERY_15_S), delivery = Delivery.ToAddress) { run ->
                run.pair.runFor(3.seconds)
                run.stopEcho()
                run.pair.runFor(3.seconds)
                val opened = run.onMobile()
                run.pair.runFor(1.hours)
                assertEquals(
                    EdgeEnd.Open,
                    run.pair.client.connection
                        .end(),
                )
                val quiet = run.onMobile() - opened
                println("[multipath] a quiet hour with $name: $opened bytes over mobile to open, $quiet in the hour")
                assertEquals(0, quiet, "bytes over mobile in an hour in which nobody needs it")
            }
        }
    }

    /** [measure] with two paths and with one; two are not to be slower by more than [slack]. */
    private fun compared(
        what: String,
        idle: Duration = 300.seconds,
        slack: Duration = Duration.ZERO,
        measure: suspend (StandbyRun) -> Duration,
    ) {
        val (two, one) =
            listOf(TWO, ONE).map { options ->
                var measured = Duration.INFINITE
                standbyRun(options.idleFor(idle), delivery = Delivery.ToAddress) { run ->
                    run.pair.runFor(3.seconds)
                    measured = measure(run)
                }
                measured
            }
        println("[multipath] $what: $two with two paths, $one with one")
        assertTrue(two <= one + slack, "$what: $two with two paths, $one with one")
    }

    /** What went over mobile, both ways. */
    private fun StandbyRun.onMobile(): Int =
        pair.receivedAtServer.filter { it.address.lo == pair.pinnedHost.lo }.sumOf { it.size } +
            pair.repliedTo.filter { it.address.lo == pair.pinnedHost.lo }.sumOf { it.bytes.size }

    private companion object {
        val ONE = STANDBY_OPTIONS
        val TWO = STANDBY_OPTIONS.withMultipath(QuicMultipath.OneSpare)
        const val STEPS = 100
        const val MOMENTS = 21
        val EVERY_15_S = assertIs<KeepAlivePolicy.Every.Made.Ok>(KeepAlivePolicy.Every.of(15.seconds)).policy

        fun QuicClientOptions.idleFor(idle: Duration) =
            withIdleTimeout(assertIs<IdleTimeout.After.Made.Ok>(IdleTimeout.After.of(idle)).timeout)
    }
}
