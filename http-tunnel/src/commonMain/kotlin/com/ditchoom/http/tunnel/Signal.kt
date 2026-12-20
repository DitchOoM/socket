@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package com.ditchoom.http.tunnel

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.concurrent.atomics.AtomicReference
import kotlin.coroutines.resume

/**
 * A wake-up between two sides of a tunnel: [raise] from any thread, [await] by one waiter at a time. Raising twice before a wait is
 * one raise. A channel would do, but a channel allocates a segment every 32 sends (328 B a tunnel piece in the pipe's gate); this
 * allocates only for a wait that really suspends, and nothing for a raise.
 *
 * A raise is a hint: a waiter re-looks at what it waits for, so a spurious wake-up costs a look, and no raise is ever lost to a waiter
 * that was cancelled (it is raised again).
 */
internal class Signal {
    private sealed interface State {
        data object Idle : State

        data object Raised : State

        class Waiting(
            val waiter: CancellableContinuation<Unit>,
        ) : State
    }

    private val state = AtomicReference<State>(State.Idle)

    // Made once: a raise that met a cancelled waiter raises again.
    private val again: (Throwable) -> Unit = { raise() }

    fun raise() {
        while (true) {
            when (val now = state.load()) {
                State.Idle -> if (state.compareAndSet(now, State.Raised)) return
                State.Raised -> return
                is State.Waiting ->
                    if (state.compareAndSet(now, State.Idle)) {
                        now.waiter.resume(Unit, again)
                        return
                    }
            }
        }
    }

    /** Takes a raise that is there, without waiting: whether there was one. */
    fun take(): Boolean {
        while (true) {
            when (val now = state.load()) {
                State.Raised -> if (state.compareAndSet(now, State.Idle)) return true
                else -> return false
            }
        }
    }

    /** Waits for a raise, and takes it. */
    suspend fun await() {
        if (take()) return
        suspendCancellableCoroutine { waiter ->
            val waiting = State.Waiting(waiter)
            while (true) {
                when (val now = state.load()) {
                    State.Raised ->
                        if (state.compareAndSet(now, State.Idle)) {
                            waiter.resume(Unit)
                            return@suspendCancellableCoroutine
                        }
                    State.Idle ->
                        if (state.compareAndSet(now, waiting)) {
                            waiter.invokeOnCancellation { state.compareAndSet(waiting, State.Idle) }
                            return@suspendCancellableCoroutine
                        }
                    // Another waiter (not by the tunnel's one-at-a-time turns): it is woken to look again, and this one waits.
                    is State.Waiting ->
                        if (state.compareAndSet(now, waiting)) {
                            now.waiter.resume(Unit)
                            waiter.invokeOnCancellation { state.compareAndSet(waiting, State.Idle) }
                            return@suspendCancellableCoroutine
                        }
                }
            }
        }
    }
}
