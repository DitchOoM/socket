package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.network.StandbyLink
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.testkit.search.SearchBreadth
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Wi-Fi goes silent, a while later the system names mobile under the same address, and mobile carries a while after that, with no other word. By
 * then the silence has asked for sockets of its own, and the move onto mobile takes the place of one of those. When mobile does not answer in
 * time, quiche goes back to the Wi-Fi's path, where the peer was not heard since: that proves nothing, and the move stays. Real core and feed on
 * virtual time.
 */
class NewNetworkAfterSilenceTests {
    /** What happened once the new network carried. */
    private class Seen(
        val silent: Duration,
        val dark: Duration,
        val answeredAfter: Long,
        val marks: List<String>,
    ) {
        override fun toString() = "Wi-Fi silent for $silent, mobile for $dark more: $answeredAfter ms, $marks"
    }

    @Test
    fun aNetworkNamedAfterASilenceIsNotGivenUpForThePathThatWasSilent() {
        val seen = SILENCES.of(HALF_SECONDS).flatMap { silent -> DARK.map { seen(silent, it) } }
        for ((second, of) in seen.groupBy { it.silent.inWholeSeconds }) report("Wi-Fi silent for $second s", of)
        report("in all", seen)
        val gaveUp = seen.filter { "RebindGaveUp" in it.marks }
        assertTrue(gaveUp.isEmpty(), "given up for a path that did not answer, ${gaveUp.size} of ${seen.size}: $gaveUp")
        val late = seen.filter { it.answeredAfter > THREE_FIRST_WAITS }
        assertTrue(late.isEmpty(), "${late.size} of ${seen.size} late: $late")
    }

    private fun report(
        what: String,
        seen: List<Seen>,
    ) {
        val took = seen.map { it.answeredAfter }
        println("[new network] $what: mean ${took.average().toLong()} ms, most ${took.max()} ms")
    }

    /** Wi-Fi is [silent] when mobile is named, which carries nothing for [dark] more: how long after that the first datagram arrives. */
    private fun seen(
        silent: Duration,
        dark: Duration,
    ): Seen {
        lateinit var seen: Seen
        standbyRun(options, attached = false) { run ->
            val pair = run.pair
            pair.runFor(5.seconds)
            pair.defaultDark = true
            pair.deadClientPorts += pair.clientPort()
            var opensOn = Opens.OnWifi
            pair.boundAt = { _, port ->
                if (opensOn == Opens.OnWifi) pair.deadClientPorts += port
                pair.unpinnedHost
            }
            pair.runFor(silent)
            opensOn = Opens.OnMobile
            run.monitor.names(STANDBY_CELLULAR)
            pair.runFor(dark)
            pair.defaultDark = false
            val from = pair.now()
            val heard = pair.clientRecvs
            pair.runUntil(within = 1.minutes) { pair.clientRecvs > heard }
            seen = Seen(silent, dark, (pair.now() - from) / 1_000_000L, pair.marks(this))
        }
        return seen
    }

    private enum class Opens { OnWifi, OnMobile }

    private val options =
        STANDBY_OPTIONS
            .withStandbyLink(StandbyLink.DefaultLinkOnly)
            .withIdleTimeout((IdleTimeout.After.of(5.minutes) as IdleTimeout.After.Made.Ok).timeout)

    private companion object {
        val HALF_SECONDS = (0..21).map { 500.milliseconds * it }

        /** A slow host takes the silences around the first one that is given up. */
        val SILENCES = SearchBreadth.of(onDesktop = 22, onSlowHost = 8)
        val DARK = (0..8).map { 500.milliseconds * it }

        /** The questions about a path that carried nothing for 4 s are no further apart, the round trip counted. */
        const val THREE_FIRST_WAITS = 3_372L + 60L
    }
}
