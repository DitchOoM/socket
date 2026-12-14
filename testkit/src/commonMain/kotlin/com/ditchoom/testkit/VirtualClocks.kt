@file:OptIn(ExperimentalSansIoApi::class, InternalIoApi::class)

package com.ditchoom.testkit

import com.ditchoom.io.Clocks
import com.ditchoom.io.InternalIoApi
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Instant

/** The clocks of a test's virtual time: both read the [TestCoroutineScheduler], so a deadline passes exactly when the test advances it. */
fun TestCoroutineScheduler.virtualClocks(): Clocks = Clocks(VirtualMonotonic(this), VirtualWall(this))

private class VirtualMonotonic(
    private val scheduler: TestCoroutineScheduler,
) : Clock {
    override fun now(): Nanos = Nanos(scheduler.currentTime.milliseconds.inWholeNanoseconds)

    override suspend fun sleepUntil(time: Nanos) {
        val wait = time.raw - now().raw
        if (wait > 0) delay(wait.nanoseconds)
    }
}

/** The wall clock at the epoch plus the test's virtual time. */
private class VirtualWall(
    private val scheduler: TestCoroutineScheduler,
) : kotlin.time.Clock {
    override fun now(): Instant = Instant.fromEpochMilliseconds(scheduler.currentTime)
}
