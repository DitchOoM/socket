@file:OptIn(ExperimentalSansIoApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.io.testkit.wait

import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlin.time.Duration.Companion.nanoseconds

/**
 * The clock of this test's virtual time: what a protocol's read measures its deadline on, when it takes a [Clock] (a link's, a
 * connection's, a `TransportConfig`'s). Its readings are the scheduler's, in nanoseconds, so a wait that follows it ends exactly when the
 * scenario says. A sleep is on the test's time only in a coroutine the test's scheduler runs: on another dispatcher (`Dispatchers.Unconfined`)
 * it takes real time, and on Node a sleep nobody ends keeps the process from ending.
 */
@ExperimentalIoApi
public fun TestScope.handClock(): Clock =
    object : Clock {
        override fun now(): Nanos = Nanos(testScheduler.currentTime * NANOS_PER_MILLI)

        override suspend fun sleepUntil(time: Nanos) {
            val wait = time.raw - now().raw
            if (wait > 0) delay(wait.nanoseconds)
        }
    }

private const val NANOS_PER_MILLI = 1_000_000L
