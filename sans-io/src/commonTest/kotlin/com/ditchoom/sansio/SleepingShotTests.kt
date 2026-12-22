package com.ditchoom.sansio

import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals

/** [Clock.wakeAt] of a clock that can only sleep: it wakes when the sleep is over, and a cancel silences it. */
class SleepingShotTests {
    private class Asleep : Clock {
        val sleepers = ArrayList<Pair<Nanos, Continuation<Unit>>>()

        override fun now(): Nanos = Nanos(0)

        override suspend fun sleepUntil(time: Nanos) = suspendCoroutine { sleepers += time to it }

        fun wakeUp() {
            val (_, sleeper) = sleepers.single()
            sleeper.resume(Unit)
        }
    }

    private val clock = Asleep()
    private var wakes = 0

    @Test
    fun itWakesOnceWhenTheClockGotThere() {
        val shot = clock.wakeAt(Nanos(7), EmptyCoroutineContext) { wakes++ }
        assertEquals(listOf(Nanos(7)), clock.sleepers.map { it.first })
        assertEquals(0, wakes)
        clock.wakeUp()
        assertEquals(1, wakes)
        shot.cancel()
        assertEquals(1, wakes)
    }

    @Test
    fun aCancelledOneSleepsOnAndWakesNobody() {
        clock.wakeAt(Nanos(7), EmptyCoroutineContext) { wakes++ }.cancel()
        clock.wakeUp()
        assertEquals(0, wakes)
    }
}
