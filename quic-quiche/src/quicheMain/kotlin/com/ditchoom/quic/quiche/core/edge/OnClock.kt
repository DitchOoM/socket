@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.Clocks
import com.ditchoom.io.InternalIoApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.after
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/**
 * The moment a wait ends: one point of [clocks], taken once by [after]. Every bounded wait of a connect takes this and no duration,
 * so what is left is never counted a second time from a later reading, which would move the end by whatever the clock did between.
 */
internal sealed interface Until {
    /** A wait with no end of its own. */
    class Never(
        val clocks: Clocks,
    ) : Until

    class At(
        val clocks: Clocks,
        val end: Nanos,
    ) : Until

    companion object {
        /** The moment [bound] after [from]: the reading the wait began with, now unless its caller took one already. */
        fun after(
            bound: Duration,
            clocks: Clocks,
            from: Nanos = clocks.monotonic.now(),
        ): Until = if (bound.isInfinite()) Never(clocks) else At(clocks, from.after(bound))
    }
}

/** The clocks this moment is a point of. */
internal val Until.clocks: Clocks
    get() =
        when (this) {
            is Until.Never -> clocks
            is Until.At -> clocks
        }

/** What is left now, zero once the moment came: to say or to decide with, never to wait. */
internal fun Until.left(): Duration =
    when (this) {
        is Until.Never -> Duration.INFINITE
        is Until.At -> (end.raw - clocks.monotonic.now().raw).nanoseconds.coerceAtLeast(Duration.ZERO)
    }

/** Returns once the moment came. */
internal suspend fun Until.At.comes() = clocks.monotonic.sleepUntil(end)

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
 * [block]'s result, or [OnClock.Passed] once [until] has come: the moment a connect's deadline is, so a
 * wait and its deadline pass together on a clock of the config's own (a simulation's) as on the machine's. A moment that
 * never comes waits for [block]. Both sides start before this first suspends, so the wait is armed when its caller is.
 */
internal suspend fun <T> boundedOn(
    until: Until,
    block: suspend CoroutineScope.() -> T,
): OnClock<T> {
    val end =
        when (until) {
            is Until.Never -> return OnClock.Done(coroutineScope(block))
            is Until.At -> until
        }
    return coroutineScope {
        val timer =
            launch(start = CoroutineStart.UNDISPATCHED) {
                end.comes()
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
