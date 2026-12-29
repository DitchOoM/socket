@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.transport.network

import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class SpreadTests {
    private fun at(time: Duration) = Nanos(time.inWholeNanoseconds)

    @Test
    fun aPauseIsAFifthLongerOrShorterAtMostAndUsesAllOfThat() {
        for (pause in listOf(1.seconds, 60.seconds, 5.minutes)) {
            val shares = (0 until 1_000).map { Spread.ofConnection("c$it").of(pause, at(7.seconds)) / pause }
            assertTrue(shares.all { it in 0.8..1.2 }, "$pause: ${shares.min()} to ${shares.max()}")
            for (tenth in 0 until 10) {
                val from = 0.8 + tenth * 0.04
                assertTrue(shares.count { it >= from && it < from + 0.04 } in 60..140, "$pause: uneven from $from")
            }
        }
    }

    @Test
    fun theFirstShortPausesAreAsMeant() {
        assertEquals(500.milliseconds, Spread.ofConnection("c").of(500.milliseconds, at(1.seconds)))
    }

    /** The name and the time are all of it: a recording has both. */
    @Test
    fun theSameConnectionMakesTheSamePauseAgain() {
        fun pause(
            name: String,
            time: Duration,
        ) = Spread.ofConnection(name).of(10.seconds, at(time))
        assertEquals(pause("5f3a", 3.seconds), pause("5f3a", 3.seconds))
        assertTrue(pause("5f3a", 3.seconds) != pause("5f3a", 4.seconds))
        assertTrue(pause("5f3a", 3.seconds) != pause("5f3b", 3.seconds))
    }

    /** A server that was away for two minutes: a thousand clients that asked in one instant ask over a fifth of a minute by then. */
    @Test
    fun aThousandClientsThatBeganTogetherAreApartAfterAFewPauses() {
        val asks =
            (0 until 1_000).map {
                val spread = Spread.ofConnection("c$it")
                var now = 0L
                for (step in 0 until 7) now += spread.of((1 shl step).seconds, Nanos(now)).inWholeNanoseconds
                now
            }
        val most =
            asks
                .groupingBy { it / 100_000_000L }
                .eachCount()
                .values
                .max()
        assertTrue(most <= 30, "$most of a thousand in one tenth of a second")
    }
}
