@file:OptIn(ExperimentalAtomicApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.tcp

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

/**
 * Where a wait arms its bound: a timer that runs [action] once, [delayNanos] from now, on a thread of its own, until the
 * returned handle is disposed. Arming and disposing allocate one object, and neither starts a coroutine or wakes a thread
 * that has nothing due: a bound later than the one the timer already sleeps for costs it no wake.
 */
internal interface DeadlineTimer {
    fun arm(
        delayNanos: Long,
        action: Runnable,
    ): DisposableHandle
}

/**
 * Waits for this deferred, at most [deadline], and answers [WithinDeadline.Expired] when the deadline is first. What
 * [withinDeadline] answers for `withinDeadline(deadline) { await() }`, with no timeout coroutine and no coroutine of the
 * wait's own: one [DeferredWait], one timer node and the two handles the continuation and the deferred keep.
 *
 * A deferred that is complete is answered at once, with nothing armed. Exactly one of the deferred's completion, the
 * deadline and the caller's cancellation answers the wait ([DeferredWait.state]); the others find it over and do nothing,
 * and the wait is its own epoch: each wait is a new [DeferredWait], so a deadline that fires after its wait ended
 * touches that wait's finished state and never the next wait's.
 *
 * An expired wait leaves the deferred as it was: the next wait on it takes its value.
 */
internal suspend fun <T> CompletableDeferred<T>.awaitWithin(
    deadline: Duration,
    timer: DeadlineTimer,
): WithinDeadline<T> {
    if (isCompleted) return WithinDeadline.Completed(await())
    return suspendCancellableCoroutine { cont ->
        DeferredWait(cont, this).start(deadline.inWholeNanoseconds, timer)
    }
}

internal class DeferredWait<T>(
    private val cont: CancellableContinuation<WithinDeadline<T>>,
    private val source: CompletableDeferred<T>,
) : WaitCell(),
    Runnable {
    fun start(
        delayNanos: Long,
        timer: DeadlineTimer,
    ) {
        // Armed before the others are: a wait the deferred or a cancel already answered disposes it as it is attached.
        attachBound(timer.arm(delayNanos, this))
        attachCompletion(source.invokeOnCompletion { completed() })
        cont.invokeOnCancellation { cancelled() }
    }

    /** The deadline fell due, on the timer's thread. */
    override fun run() = expired()

    override fun answerCompleted() {
        val failure = source.getCompletionExceptionOrNull()
        cont.resumeWith(
            if (failure == null) Result.success(WithinDeadline.Completed(source.getCompleted())) else Result.failure(failure),
        )
    }

    override fun answerExpired() = cont.resumeWith(Result.success(WithinDeadline.Expired))
}

/**
 * The three-way answer of one wait: the bound's [expired], the awaited thing's [completed] and the caller's [cancelled],
 * exactly one of which takes [state] from [WAITING] and answers; the others find it taken and do nothing. A handle the
 * wait armed is let go by whoever answers, or, when the answer came before the handle was attached, by the attach.
 */
internal abstract class WaitCell {
    /** Who answered: [WAITING] until one of the three does, once. */
    private val state = AtomicInt(WAITING)

    /** Who answered, as one of the constants below. */
    internal fun phase(): Int = state.load()

    private val bound = AtomicReference<DisposableHandle?>(null)
    private val completion = AtomicReference<DisposableHandle?>(null)

    /** The awaited thing's end took the wait: resume the caller with it. */
    protected abstract fun answerCompleted()

    /** The bound took the wait: resume the caller with [WithinDeadline.Expired]. */
    protected abstract fun answerExpired()

    /** Read after a handle is published: whether an answer came first, so the handle is this attach's to let go. A test replaces it. */
    internal open fun answeredBeforeAttach(): Boolean = state.load() != WAITING

    fun attachBound(handle: DisposableHandle) {
        bound.store(handle)
        if (answeredBeforeAttach()) handle.dispose()
    }

    fun attachCompletion(handle: DisposableHandle) {
        completion.store(handle)
        if (answeredBeforeAttach()) handle.dispose()
    }

    fun completed() {
        if (!state.compareAndSet(WAITING, COMPLETED)) return
        bound.load()?.dispose()
        answerCompleted()
    }

    fun expired() {
        if (!state.compareAndSet(WAITING, EXPIRED)) return
        completion.load()?.dispose()
        answerExpired()
    }

    /** The caller was cancelled: its continuation is already over, only what this wait armed is let go. */
    fun cancelled() {
        if (!state.compareAndSet(WAITING, CANCELLED)) return
        bound.load()?.dispose()
        completion.load()?.dispose()
    }

    internal companion object {
        const val WAITING = 0
        const val COMPLETED = 1
        const val EXPIRED = 2
        const val CANCELLED = 3
    }
}
