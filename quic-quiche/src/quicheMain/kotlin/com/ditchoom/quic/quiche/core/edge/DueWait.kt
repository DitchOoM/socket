@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.loop.CallerSide
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.SingleOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** What a schedule of the feed wants to be woken for. */
internal sealed interface DueAt<out S : Any> {
    data object Never : DueAt<Nothing>

    /** At [at], for the state [armed] it stands in now. */
    class Time<out S : Any>(
        val armed: S,
        val at: Nanos,
    ) : DueAt<S>
}

/**
 * The wait of one schedule of the feed: a coroutine only while the schedule wants to be woken, so an idle connection holds none. What fell
 * due is left here and the feed is woken ([poke]) to take it. The feed's coroutine only, but for that hand-over.
 */
@CallerSide
internal class DueWait<S : Any>(
    private val scope: CoroutineScope,
    private val timer: FeedTimer,
    private val poke: () -> Unit,
) {
    @SingleOwner(owner = "edge/DueWait.kt")
    private sealed interface Following<out S : Any> {
        data object Not : Following<Nothing>

        class For<S : Any>(
            val armed: S,
            val wait: Job,
        ) : Following<S>
    }

    private sealed interface Fallen<out S : Any> {
        data object Nothing : Fallen<kotlin.Nothing>

        class Due<S : Any>(
            val armed: S,
        ) : Fallen<S>
    }

    private var followed: Following<S> = Following.Not
    private val fallen = AtomicReference<Fallen<S>>(Fallen.Nothing)

    /** Waits for [next], and no more for a state that no longer stands. */
    fun follow(next: DueAt<S>) {
        val now = followed
        if (now is Following.For) {
            if (next is DueAt.Time && next.armed === now.armed) return
            now.wait.cancel()
        }
        followed =
            when (next) {
                is DueAt.Never -> Following.Not
                is DueAt.Time ->
                    Following.For(
                        next.armed,
                        scope.launch {
                            timer.until(next.at)
                            fallen.store(Fallen.Due(next.armed))
                            poke()
                        },
                    )
            }
    }

    /** Tells [each] the state whose time came since this was last asked, if one did. */
    suspend fun taken(each: suspend (S) -> Unit) {
        val fell = fallen.exchange(Fallen.Nothing)
        if (fell is Fallen.Due) each(fell.armed)
    }
}
