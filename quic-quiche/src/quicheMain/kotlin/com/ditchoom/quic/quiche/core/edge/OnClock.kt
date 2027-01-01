@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.Begins
import com.ditchoom.io.Clocks
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.WorkEnd
import com.ditchoom.io.startOwed
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.after
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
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

/**
 * [boundedOn] for a [block] that may block its thread and never return: it runs on [on], apart from the caller, which is not a parent that
 * waits for it. [OnClock.Passed] comes at [until] whatever the thread of [block] does; the block is then cancelled, which a blocked thread
 * ignores until the call returns, and nothing waits for it. Its throw is the caller's. The block starts even if it was cancelled before
 * it got a thread, so what it frees it always frees (`Begins.Always`).
 */
internal suspend fun <T> boundedApart(
    until: Until,
    on: CoroutineDispatcher,
    block: suspend () -> T,
): OnClock<T> {
    val answer = CompletableDeferred<T>()
    val work =
        CoroutineScope(SupervisorJob() + on).startOwed(
            begins = Begins.Always,
            // Whatever the block throws is the waiter's, not the scope's: nothing of it reaches an uncaught handler.
            work = { answer.settledBy(block) },
            onEnd = { how -> if (how is WorkEnd.NeverRan) answer.cancel() },
        )
    return try {
        when (until) {
            is Until.Never -> OnClock.Done(answer.await())
            is Until.At ->
                coroutineScope {
                    val timer = launch(start = CoroutineStart.UNDISPATCHED) { until.comes() }
                    select<OnClock<T>> {
                        answer.onAwait { OnClock.Done(it) }
                        timer.onJoin { OnClock.Passed }
                    }.also { timer.cancel() }
                }
        }
    } finally {
        work.cancel()
    }
}

/** [this] holds what [block] returned or threw, whichever it was; a throw is held, never raised, so nothing of it is left to an uncaught handler. */
private suspend fun <T> CompletableDeferred<T>.settledBy(block: suspend () -> T) {
    // cancellation-ok: a cancelled block is the held answer too, and the waiter raises it as its own
    val outcome = runCatching { block() }
    val failure = outcome.exceptionOrNull()
    val _ = if (failure == null) complete(outcome.getOrThrow()) else completeExceptionally(failure)
}
