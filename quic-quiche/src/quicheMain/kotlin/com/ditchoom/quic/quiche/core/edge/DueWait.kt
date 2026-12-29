@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.loop.CallerSide
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.SingleOwner
import com.ditchoom.transport.network.RouteChoice
import com.ditchoom.transport.network.RouteWake
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * The feed's wait for the time its [RouteChoice] wants to hear of: a coroutine only while there is one, so an idle connection holds none.
 * That the time came is left here and the feed is woken ([poke]) to take it. The feed's coroutine only, but for that hand-over.
 */
@CallerSide
internal class DueWait(
    private val scope: CoroutineScope,
    private val timer: FeedTimer,
    private val poke: () -> Unit,
) {
    @SingleOwner(owner = "edge/DueWait.kt")
    private sealed interface Following {
        data object Not : Following

        class For(
            val time: RouteWake.At,
            val wait: Job,
        ) : Following
    }

    private enum class Fallen { No, Yes }

    private var followed: Following = Following.Not
    private val fallen = AtomicReference(Fallen.No)

    /** Waits for [next], and no more for another time. */
    fun follow(next: RouteWake) {
        val now = followed
        if (now is Following.For) {
            if (next == now.time) return
            now.wait.cancel()
        }
        followed =
            when (next) {
                is RouteWake.Never -> Following.Not
                is RouteWake.At ->
                    Following.For(
                        next,
                        scope.launch {
                            timer.until(Nanos(next.time.raw))
                            fallen.store(Fallen.Yes)
                            poke()
                        },
                    )
            }
    }

    /** Runs [each] if the time came since this was last asked. */
    suspend fun taken(each: suspend () -> Unit) {
        if (fallen.exchange(Fallen.No) == Fallen.No) return
        // The same time may be wanted again, by a clock that woke early.
        followed = Following.Not
        each()
    }
}
