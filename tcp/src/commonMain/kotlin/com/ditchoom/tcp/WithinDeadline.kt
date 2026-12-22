@file:OptIn(ExperimentalSansIoApi::class, InternalIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.within
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import kotlin.time.Duration

/** How a block run by [withinDeadline] ended: it returned, or its own deadline expired first. */
internal sealed interface WithinDeadline<out T> {
    class Completed<T>(
        val value: T,
    ) : WithinDeadline<T>

    data object Expired : WithinDeadline<Nothing>
}

/**
 * Runs [block] bounded by [deadline] on [clock]. Only this call's own deadline yields [WithinDeadline.Expired]: when
 * the caller's job was cancelled instead (an enclosing timeout among them), that cancellation is rethrown
 * as the caller's own. An answer that arrives with the deadline wins.
 */
internal suspend inline fun <T> withinDeadline(
    clock: Clock,
    deadline: Duration,
    noinline block: suspend () -> T,
): WithinDeadline<T> = clock.within(deadline, { WithinDeadline.Expired }) { WithinDeadline.Completed(block()) }
