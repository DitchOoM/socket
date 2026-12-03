@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.core.observe.Published
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.intrinsics.intercepted
import kotlin.coroutines.resume

/** The waiter slot nobody waits on. */
private object NoWaiter : Continuation<Unit> {
    override val context: CoroutineContext = EmptyCoroutineContext

    override fun resumeWith(result: Result<Unit>) = Unit
}

/** The one atomic slot a suspended caller leaves its continuation in, for the thread that settles the operation. */
@Published
internal class WaiterCell {
    private val slot = AtomicReference<Continuation<Unit>>(NoWaiter)

    /** Leaves [waiting] for whoever settles next. */
    fun leave(waiting: Continuation<Unit>) = slot.store(waiting)

    /** Takes [waiting] back, resuming it at once, when nothing settled it first. */
    fun resumeSelf(waiting: Continuation<Unit>) {
        if (takeBack(waiting)) waiting.resume(Unit)
    }

    /**
     * The caller: leaves [caller], intercepted, for whoever settles next; returns at once, unsuspended, when [settled]
     * says the wait is over and nothing took the waiter first.
     */
    inline fun park(
        caller: Continuation<Unit>,
        settled: () -> Boolean,
    ): Any {
        val resumable = caller.intercepted()
        leave(resumable)
        return if (settled() && takeBack(resumable)) Unit else COROUTINE_SUSPENDED
    }

    /** Takes [waiting] back unresumed; false when whoever settled took it first and resumes it. */
    fun takeBack(waiting: Continuation<Unit>): Boolean = slot.compareAndSet(waiting, NoWaiter)

    /** Resumes whoever waits. */
    fun resumeWaiting() {
        val waiting = slot.exchange(NoWaiter)
        if (waiting !== NoWaiter) waiting.resume(Unit)
    }
}
