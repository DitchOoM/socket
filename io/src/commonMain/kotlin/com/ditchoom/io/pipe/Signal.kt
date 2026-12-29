@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package com.ditchoom.io.pipe

import com.ditchoom.io.InternalIoApi
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletionHandler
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
@InternalIoApi
class Signal {
    // Idle, Raised, or the one waiting continuation itself: a wait that suspends allocates nothing of its own beyond the continuation.
    private val state = AtomicReference<Any>(Idle)

    // Made once: a raise that met a cancelled waiter raises again; a waiter that was cancelled leaves the state.
    private val again: (Throwable) -> Unit = { raise() }
    private val left: CompletionHandler = { dropCancelled() }

    private fun dropCancelled() {
        val now = state.load()
        if (now is CancellableContinuation<*> && now.isCancelled) state.compareAndSet(now, Idle).let { }
    }

    fun raise() {
        while (true) {
            val now = state.load()
            when {
                now === Idle -> if (state.compareAndSet(now, Raised)) return
                now === Raised -> return
                else ->
                    if (state.compareAndSet(now, Idle)) {
                        @Suppress("UNCHECKED_CAST")
                        (now as CancellableContinuation<Unit>).resume(Unit, again)
                        return
                    }
            }
        }
    }

    /** Takes a raise that is there, without waiting: whether there was one. */
    fun take(): Boolean {
        while (true) {
            val now = state.load()
            if (now !== Raised) return false
            if (state.compareAndSet(now, Idle)) return true
        }
    }

    /**
     * Waits for a raise, and takes it. Inline, so a caller that waits holds one continuation of its own and the wait's, not a third for
     * this function.
     */
    suspend inline fun await() {
        if (take()) return
        suspendCancellableCoroutine { waiter -> park(waiter) }
    }

    /** Makes [waiter] the one waiting, or resumes it at once when a raise is there. */
    @PublishedApi
    internal fun park(waiter: CancellableContinuation<Unit>) {
        while (true) {
            val now = state.load()
            when {
                now === Raised ->
                    if (state.compareAndSet(now, Idle)) {
                        waiter.resume(Unit, again)
                        return
                    }
                now === Idle ->
                    if (state.compareAndSet(now, waiter)) {
                        waiter.invokeOnCancellation(left)
                        return
                    }
                // Another waiter (not by the tunnel's one-at-a-time turns): it is woken to look again, and this one waits.
                else ->
                    if (state.compareAndSet(now, waiter)) {
                        @Suppress("UNCHECKED_CAST")
                        (now as CancellableContinuation<Unit>).resume(Unit)
                        waiter.invokeOnCancellation(left)
                        return
                    }
            }
        }
    }

    private companion object {
        val Idle = Any()
        val Raised = Any()
    }
}
