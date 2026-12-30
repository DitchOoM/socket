@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.transport.network

import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The two protocols' numbers over one rule: what each counts, and where they do not agree. */
class RouteSilenceTests {
    private val expiries = SilenceLimit(4L, Duration.ZERO, Patience.WithAnAsk(4.seconds))
    private val sends = SilenceLimit(5L, Duration.ZERO, Patience.Alone(4.seconds))
    private val checks = SilenceLimit(4L, 500.milliseconds, Patience.None)

    private fun at(time: Duration) = Nanos(time.inWholeNanoseconds)

    /** When a route asked at [asks] is silent, or -1. */
    private fun SilenceLimit.silentMillis(
        floor: Duration,
        vararg asks: Int,
    ): Long {
        val route = RouteSilence(this)
        for (a in asks) route.asked(at(a.milliseconds))
        return route.silentAt(floor).fold(notYet = { -1L }, at = { it.raw / 1_000_000 })
    }

    @Test
    fun nothingAskedIsNoSilence() {
        for (limit in listOf(expiries, sends, checks)) assertEquals(-1L, limit.silentMillis(2.seconds))
    }

    /** A silence began with the first thing that was asked, not with the last thing that was heard. */
    @Test
    fun itIsSilentSinceTheFirstAskWithoutAnAnswer() {
        val route = RouteSilence(sends)

        fun since() = route.since.fold(nothingOpen = { -1L }, at = { it.raw / 1_000_000 })
        assertEquals(-1L, since())
        for (a in listOf(300, 550)) route.asked(at(a.milliseconds))
        assertEquals(300L, since())
        route.forget()
        assertEquals(-1L, since())
        route.asked(at(7.seconds))
        assertEquals(7_000L, since())
    }

    /** A WebRTC pair that nobody hears: asked after 0.5, 1 and 2 seconds more, and the fourth has half a second. */
    @Test
    fun theChecksOfAPairAreSilentAfterFourSeconds() {
        assertEquals(-1L, checks.silentMillis(4.seconds, 0, 500, 1_500))
        assertEquals(4_000L, checks.silentMillis(4.seconds, 0, 500, 1_500, 3_500))
        assertEquals(4_000L, checks.silentMillis(4.seconds, 0, 500, 1_000, 1_500), "signs brought them closer")
        assertEquals(6_500L, checks.silentMillis(4.seconds, 0, 2_000, 4_000, 6_000))
    }

    /** A QUIC client that goes on sending: the oldest send and four tries after it. */
    @Test
    fun theSendsOfAPathAreSilentAtItsFloor() {
        assertEquals(2_000L, sends.silentMillis(2.seconds, 0, 250, 500, 750, 1_000))
        assertEquals(4_000L, sends.silentMillis(2.seconds, 0, 250, 500, 750), "one try short waits for the patience")
    }

    @Test
    fun expiriesPastThePatienceNeedOneMore() {
        assertEquals(-1L, expiries.silentMillis(2.seconds, 0, 3_999))
        assertEquals(4_100L, expiries.silentMillis(2.seconds, 0, 4_100))
    }

    /**
     * Where they cannot agree: one ask, then the process is stopped for ten seconds. A pair has asked too little and is asked again; a path with
     * data without an answer is silent, and nobody has asked it since.
     */
    @Test
    fun aStoppedProcessIsASilenceForOneAndNotForTheOther() {
        val path = RouteSilence(sends).apply { asked(at(0.seconds)) }
        val pair = RouteSilence(checks).apply { asked(at(0.seconds)) }
        assertTrue(path.silentAt(2.seconds).isBy(at(10.seconds)))
        assertTrue(!pair.silentAt(4.seconds).isBy(at(10.seconds)))
    }

    /** Beside the rule WebRTC had until now, which kept the last sixteen checks and looked for the first after the last thing heard: 20,000 random orders. */
    @Test
    fun itSaysWhatTheListOfChecksSaid() {
        val random = Random(1228)
        repeat(20_000) {
            val route = RouteSilence(checks)
            val list = ArrayDeque<Long>()
            var heard = 0L
            var now = 0L
            repeat(random.nextInt(1, 40)) {
                now += random.nextLong(1, 2_400)
                if (random.nextInt(8) == 0) {
                    heard = now
                    route.forget()
                } else {
                    if (list.size == 16) list.removeFirst()
                    list.addLast(now)
                    route.asked(at(now.milliseconds))
                }
                val first = list.indexOfFirst { it >= heard }
                val before = if (first < 0 || list.size - first < 4) -1L else maxOf(list[first + 3] + 500, list[first] + 4_000)
                val after = route.silentAt(4.seconds).fold(notYet = { -1L }, at = { it.raw / 1_000_000 })
                // The list forgets its oldest check after sixteen, long after the silence was told.
                if (before != after) assertTrue(list.size == 16 && after <= before && before <= now, "$list heard $heard: $before, $after")
            }
        }
    }
}
