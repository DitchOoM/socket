@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.Clocks
import com.ditchoom.io.InternalIoApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlin.time.Duration

/** What a wait bounded on a clock came to. */
internal sealed interface OnClock<out T> {
    /** The block returned [value] within its bound. */
    class Done<T>(
        val value: T,
    ) : OnClock<T>

    /** The bound passed first; the block was cancelled. */
    data object Passed : OnClock<Nothing>
}

/**
 * [block]'s result, or [OnClock.Passed] once [bound] has passed on [clocks]: the clocks a connect's deadline reads, so a
 * wait and its deadline pass together on a clock of the config's own (a simulation's) as on the machine's. An infinite
 * [bound] waits for [block]. Both sides start before this first suspends, so the wait is armed when its caller is.
 */
internal suspend fun <T> boundedOn(
    clocks: Clocks,
    bound: Duration,
    block: suspend CoroutineScope.() -> T,
): OnClock<T> {
    if (bound.isInfinite()) return OnClock.Done(coroutineScope(block))
    return coroutineScope {
        val timer =
            launch(start = CoroutineStart.UNDISPATCHED) {
                clocks.monotonic.sleepUntil(Nanos(clocks.monotonic.now().raw + bound.inWholeNanoseconds))
            }
        val work = async(start = CoroutineStart.UNDISPATCHED, block = block)
        select<OnClock<T>> {
            work.onAwait { OnClock.Done(it) }
            timer.onJoin { OnClock.Passed }
        }.also {
            timer.cancel()
            work.cancel()
        }
    }
}
