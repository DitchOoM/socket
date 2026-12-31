@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.io.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.OneByOneSends
import com.ditchoom.io.ScopedSends
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import kotlinx.coroutines.awaitCancellation

/** The sends of a sink in memory. It never waits, so no deadline of a write passes; a write that stops after a part of its message runs [cut]. */
internal fun memorySends(
    cut: () -> Unit,
    take: (ReadBuffer) -> Outcome<Unit, Failure>,
): OneByOneSends = ScopedSends({ BufferFactory.Default }, clock = StandingClock, cut = cut) { bytes, _ -> take(bytes) }

/** The time of a sink that takes everything at once: none passes. A test's result would depend on its machine's speed with any other. */
private object StandingClock : Clock {
    override fun now(): Nanos = Nanos(0L)

    override suspend fun sleepUntil(time: Nanos) {
        if (time.raw > 0L) awaitCancellation()
    }
}
