package com.ditchoom.io.loop.uring

import platform.posix.EBUSY
import platform.posix.EINTR
import platform.posix.ENOMEM
import platform.posix.EPERM
import platform.posix.ETIME
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** What the loop does with a kernel that refuses to wait. */
class RingRefusalsTests {
    @Test
    fun aRefusedWaitIsSleptOutLongerEachTimeUntilTheRingIsGivenUp() {
        val refusals = RingRefusals()
        val sleeps = ArrayList<Int>()
        var answer = refusals.after(-EPERM)
        while (answer is AfterWait.Sleep) {
            sleeps += answer.micros
            answer = refusals.after(-EPERM)
        }
        assertEquals(EPERM, assertIs<AfterWait.GiveUp>(answer).errno)
        assertEquals(SLEEPS_BEFORE_GIVING_UP, sleeps)
        assertEquals(2_047_000, sleeps.sum())
    }

    @Test
    fun aShortageIsWaitedOutHoweverLongItLasts() {
        for (errno in listOf(EBUSY, ENOMEM)) {
            val refusals = RingRefusals()
            repeat(10_000) { assertIs<AfterWait.Sleep>(refusals.after(-errno)) }
        }
    }

    @Test
    fun aWaitThatWasOneEndsTheCount() {
        for (good in listOf(0, -ETIME, -EINTR)) {
            val refusals = RingRefusals()
            repeat(30) { refusals.after(-EPERM) }
            assertIs<AfterWait.GoOn>(refusals.after(good))
            assertEquals(1_000, assertIs<AfterWait.Sleep>(refusals.after(-EPERM)).micros)
        }
    }
}
