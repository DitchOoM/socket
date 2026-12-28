@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.transport.network

import com.ditchoom.io.MonotonicClock
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.after
import kotlin.time.Duration.Companion.nanoseconds

/**
 * The device's clock that counts its sleep too, where the platform has one (Android, Apple, Linux): a claim of a radio made before the device
 * slept, or the app was suspended, has not outlived its limit unseen. The process shares one [StandbyPace], so everybody who claims
 * reads this clock; a test gives its own.
 */
@EngineApi
@ExperimentalSansIoApi
object SleeplessClock : Clock {
    override fun now(): Nanos = Nanos(sleeplessNanos())

    /** Awake time is what is waited for: after a sleep this may return later than [time], never before. */
    override suspend fun sleepUntil(time: Nanos) {
        val wait = time.raw - now().raw
        if (wait > 0) MonotonicClock.sleepUntil(MonotonicClock.now().after(wait.nanoseconds))
    }
}

/** One reading of a monotonic clock that counts the time the device sleeps, where the platform has one. */
internal expect fun sleeplessNanos(): Long
