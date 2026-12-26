@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class, InternalCoroutinesApi::class)

package com.ditchoom.io.pipe

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.chunk.NotNow
import kotlinx.coroutines.CompletionHandler
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlin.concurrent.atomics.AtomicReference
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.intrinsics.intercepted
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * One reader's wait for "look again" that allocates nothing: what waits is the reader's own continuation, and its job is watched once, not
 * once a wait (a cancellable continuation is four objects, 168 B a piece). The watch holds on to the reader's job until [leave], so this is
 * for a reader that always leaves.
 */
@InternalIoApi
class LookWait {
    private val waiter = AtomicReference<Continuation<Any>>(Nobody)

    // Written by the reader before it can be cancelled in its wait.
    private var turns: ReadTurns = ReadTurns.Untold

    // The reader's own: whose cancellation ends its wait.
    private var job: Watched = Watched.None

    private sealed interface Watched {
        fun stop() = Unit

        data object None : Watched

        class Of(
            val job: Job,
            private val handle: DisposableHandle,
        ) : Watched {
            override fun stop() = handle.dispose()
        }
    }

    private val cancelled: CompletionHandler = { stop() }

    /** Something may have come: the reader looks. Any thread. */
    fun wake() {
        if (waiter.load() === Nobody) return
        val waiting = waiter.exchange(Nobody)
        if (waiting !== Nobody) waiting.resume(NotNow)
    }

    private fun stop() {
        if (waiter.load() === Nobody) return
        val waiting = waiter.exchange(Nobody)
        if (waiting === Nobody) return
        val by = waiting.context[Job]
        if (by == null || by.isActive) return waiting.resume(NotNow)
        // Before the reader goes on: it is still in its wait.
        turns.gaveUp()
        waiting.resumeWithException(by.getCancellationException())
    }

    /**
     * Waits until [wake], and answers [NotNow]: there may be something now. [inbox] is asked once the wait can be woken, so nothing that
     * came just before is slept through. Its caller's cancellation is thrown at once.
     */
    internal suspend fun await(inbox: PieceInbox): Any =
        suspendCoroutineUninterceptedOrReturn { caller ->
            turns = inbox.turns
            watch(caller.context)
            val waiting = caller.intercepted()
            waiter.store(waiting)
            val by = caller.context[Job]
            val isCancelled = by != null && !by.isActive
            if (!isCancelled && !inbox.hasNews()) {
                COROUTINE_SUSPENDED
            } else if (!waiter.compareAndSet(waiting, Nobody)) {
                // Woken, or stopped, already: that resumes it.
                COROUTINE_SUSPENDED
            } else {
                if (isCancelled) {
                    turns.gaveUp()
                    throw by.getCancellationException()
                }
                NotNow
            }
        }

    private fun watch(context: CoroutineContext) {
        val now = job
        val by = context[Job]
        if (by == null) return leave()
        if (now is Watched.Of && now.job === by) return
        now.stop()
        job = Watched.Of(by, by.invokeOnCompletion(onCancelling = true, invokeImmediately = true, handler = cancelled))
    }

    /** The reader is done: its job is not watched any more. */
    fun leave() {
        job.stop()
        job = Watched.None
    }

    companion object {
        /** Where nobody ever waits. */
        val None = LookWait()
    }

    /** No reader waits. */
    private object Nobody : Continuation<Any> {
        override val context: CoroutineContext get() = EmptyCoroutineContext

        override fun resumeWith(result: Result<Any>) = Unit
    }
}
