@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.transport.network

import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import kotlin.test.Test
import kotlin.test.assertEquals

/** The pauses between a process's needless claims of a radio, on a clock the test sets, in seconds. */
class StandbyPaceTests {
    private val pace = StandbyPace()

    @Test
    fun eachNeedlessClaimDoublesThePauseFromAMinuteToThirty() {
        var at = 0L
        for (pause in listOf(60L, 120L, 240L, 480L, 960L, 1_800L, 1_800L)) {
            assertEquals(LateClaim.Allowed, lateClaim(at))
            needless(claimed = at, at = at + 1)
            at += 1 + pause
            assertEquals(LateClaim.Paused, lateClaim(at - 1), "allowed before $pause s")
        }
    }

    @Test
    fun aClaimThatCarriedStartsItOver() {
        needless(0, 1)
        needless(61, 62)
        pace.carried()
        assertEquals(LateClaim.Allowed, lateClaim(63))
        needless(63, 64)
        assertEquals(LateClaim.Allowed, lateClaim(124))
    }

    /** Ten connections late together claimed together: one needless time for the radio, not ten. */
    @Test
    fun claimsGivenBackTogetherCountOnce() {
        repeat(10) { needless(claimed = 0, at = 1) }
        assertEquals(LateClaim.Allowed, lateClaim(61))
    }

    private fun lateClaim(at: Long) = pace.lateClaim(seconds(at))

    private fun needless(
        claimed: Long,
        at: Long,
    ) = pace.needless(seconds(claimed), seconds(at))

    private fun seconds(count: Long) = Nanos(count * 1_000_000_000L)
}
