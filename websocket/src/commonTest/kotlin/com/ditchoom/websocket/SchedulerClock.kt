package com.ditchoom.websocket

import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Nanos
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlin.time.Duration.Companion.nanoseconds

/** The clock of a test's own scheduler: it reads the virtual time and sleeps in it, so a deadline passes when the test's time does. */
internal class SchedulerClock(
    private val scheduler: TestCoroutineScheduler,
) : Clock {
    override fun now(): Nanos = Nanos(scheduler.currentTime * 1_000_000L)

    override suspend fun sleepUntil(time: Nanos) {
        val wait = time.raw - now().raw
        if (wait > 0) delay(wait.nanoseconds)
    }
}

internal val TestScope.clock: Clock get() = SchedulerClock(testScheduler)
