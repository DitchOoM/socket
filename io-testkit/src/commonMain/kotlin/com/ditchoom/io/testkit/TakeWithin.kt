package com.ditchoom.io.testkit

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.Unclaimed
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration

/**
 * The oldest one here, waiting for it no longer than [deadline]; [late] when the time is up. For one reader at a time. The time limit is around
 * the wait alone: one around the taking would drop what was taken as the time ran out.
 */
@InternalIoApi
internal suspend inline fun <E : Any> Unclaimed<E>.takeWithin(
    deadline: Duration,
    late: () -> Nothing,
): E {
    withTimeoutOrNull(deadline) { awaitReady() } ?: late()
    return take()
}
