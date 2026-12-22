package com.ditchoom.http.client

import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.OneShot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.runTest
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A clock may wake its timer inside the very call that arms it (a time already reached, or a dispatcher that runs the wake at once). The
 * watch must not be holding its own lock then, or the wake spins on it for ever.
 */
@OptIn(ExperimentalSansIoApi::class, ExperimentalAtomicApi::class)
class SilenceWatchReentryTest {
    private class InlineClock : Clock {
        val wakes = AtomicInt(0)

        override fun now(): Nanos = Nanos(100L)

        override suspend fun sleepUntil(time: Nanos) = Unit

        override fun wakeAt(
            time: Nanos,
            on: CoroutineContext,
            wake: LaneWake,
        ): OneShot {
            wakes.fetchAndAdd(1)
            wake.wake()
            return OneShot.None
        }
    }

    @Test
    fun aTimerWokenInsideTheCallThatArmsItDoesNotLockTheWatchAgainstItself() =
        runTest {
            val clock = InlineClock()
            val watch = SilenceWatch(clock, CoroutineScope(Job()))
            watch.arm(50L)
            assertEquals(1, clock.wakes.load())
            // armed again afterwards: the first wake left nothing armed
            watch.arm(60L)
            assertEquals(2, clock.wakes.load())
        }
}
