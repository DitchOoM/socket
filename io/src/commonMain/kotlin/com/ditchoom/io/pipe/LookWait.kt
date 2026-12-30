@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class, InternalCoroutinesApi::class)

package com.ditchoom.io.pipe

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.chunk.NotNow
import kotlinx.coroutines.CompletionHandler
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlin.concurrent.atomics.AtomicLong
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
 *
 * Each wait has a number of its own. The continuation does not tell two waits apart: a reader that was woken can wait again with the same one
 * while the thread it waited on first is still in [await], and that thread would take the second wait for its own and run the reader on from
 * the first, with the locals of then.
 */
@InternalIoApi
class LookWait {
    // Odd while the reader waits, and even once somebody ended that wait: the one who moves it on has [waiting] to resume, alone.
    private val waits = AtomicLong(0)

    // Written before its wait is published, and let go of by whoever ends that.
    private var waiting: Continuation<Any> = Nobody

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
        val woken = taken()
        if (woken !== Nobody) woken.resume(NotNow)
    }

    /** Ends the wait under way and answers who waited, or [Nobody]. A wait that begins meanwhile looks for news after this one's reason came. */
    private fun taken(): Continuation<Any> {
        val seen = waits.load()
        if (seen and 1L == 0L || !waits.compareAndSet(seen, seen + 1)) return Nobody
        return waiting.also { waiting = Nobody }
    }

    private fun stop() {
        val stopped = taken()
        if (stopped === Nobody) return
        val by = stopped.context[Job]
        if (by == null || by.isActive) return stopped.resume(NotNow)
        // Before the reader goes on: it is still in its wait.
        turns.gaveUp()
        stopped.resumeWithException(by.getCancellationException())
    }

    /**
     * Waits until [wake], and answers [NotNow]: there may be something now. [inbox] is asked once the wait can be woken, so nothing that
     * came just before is slept through. Its caller's cancellation is thrown at once.
     */
    internal suspend fun await(inbox: PieceInbox): Any =
        suspendCoroutineUninterceptedOrReturn { caller ->
            turns = inbox.turns
            watch(caller.context)
            waiting = caller.intercepted()
            // Its reader is here, so no wait is under way.
            val mine = waits.load() + 1
            waits.store(mine)
            val by = caller.context[Job]
            val isCancelled = by != null && !by.isActive
            if (!isCancelled && !inbox.hasNews()) {
                COROUTINE_SUSPENDED
            } else if (!waits.compareAndSet(mine, mine + 1)) {
                // Woken, or stopped, already: that resumes it, and it may be in its next wait by now.
                COROUTINE_SUSPENDED
            } else {
                waiting = Nobody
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
