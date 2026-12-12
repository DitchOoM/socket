package com.ditchoom.io.chunk

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.InternalIoApi
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * A link's one reusable write, for a caller that finds the link free: it writes with no suspension and no allocation, and
 * waits only for what the socket did not take at once. A caller that finds it in use, or the link busy, writes as any
 * other does ([PackingWriter.write]), so order and packing are unchanged.
 *
 * [claim] makes it one caller's until [free], which comes after that caller saw its end: the link may start another
 * caller's write before then, and must not find this one in use twice.
 */
@OptIn(ExperimentalAtomicApi::class)
@InternalIoApi
class NowWrite(
    private val writer: PackingWriter,
    private val resume: WriterResume,
) : PendingWrite() {
    private val claimed = AtomicBoolean(false)

    override var buffer: ReadBuffer = ReadBuffer.EMPTY_BUFFER
        private set

    /** Where the write is: in flight, in flight with its caller waiting, or over. */
    private sealed interface Progress {
        data object InFlight : Progress

        class Awaited(
            val caller: CancellableContinuation<Unit>,
        ) : Progress

        /** In flight still; its caller was cancelled and left (the gather holds no memory of its own), so whoever sees it over frees it. */
        data object Abandoned : Progress

        /** In flight still; its caller was cancelled and waits here, then frees it: the gather reads the caller's memory. */
        class Cancelled(
            val leaves: CompletableDeferred<Unit>,
        ) : Progress

        sealed interface Over : Progress

        data object Written : Over

        class Failed(
            val cause: Throwable,
        ) : Over
    }

    private val progress = AtomicReference<Progress>(Progress.InFlight)

    /** Whether this is the caller's now. */
    fun claim(): Boolean = claimed.compareAndSet(expectedValue = false, newValue = true)

    /** The claimer, done: the next caller's. */
    fun free() {
        buffer = ReadBuffer.EMPTY_BUFFER
        claimed.store(false)
    }

    /** The claimer: ready to write [bytes]. */
    fun begin(bytes: ReadBuffer) {
        buffer = bytes
        continuesGroup = false
        progress.store(Progress.InFlight)
        arm()
    }

    /** The claimer, once the write started: [Unit] or its [Throwable] when it is over, this while it is not. */
    fun look(): Any =
        when (val now = progress.load()) {
            Progress.Written -> Unit.also { free() }
            is Progress.Failed -> now.cause.also { free() }
            Progress.InFlight, is Progress.Awaited, Progress.Abandoned, is Progress.Cancelled -> this
        }

    /** The claimer, after [look] answered this: waits for the write to be over. */
    suspend fun await() {
        try {
            suspendCancellableCoroutine<Unit> { cont ->
                if (!progress.compareAndSet(Progress.InFlight, Progress.Awaited(cont))) cont.resumeWith(Result.success(Unit))
            }
        } catch (cancelled: CancellationException) {
            leave()
            throw cancelled
        }
        val over = progress.load()
        free()
        if (over is Progress.Failed) throw over.cause
    }

    /**
     * The claimer, cancelled while the write is in flight. Where the gather reads the caller's memory in place, it ends the
     * gather and returns only once the write is over, then frees: the completion is the last thing to touch this write, so
     * the next caller's write is never mistaken for it. Otherwise it leaves at once and the completion frees.
     */
    private suspend fun leave() {
        val leaves = leaving() ?: return
        withContext(NonCancellable) { leaves.await() }
        free()
    }

    /**
     * The cancelled claimer's first step: null when it may leave now (the write was over and is freed, or the completion
     * frees it); else what to wait on, after which it frees.
     */
    internal fun leaving(): CompletableDeferred<Unit>? {
        if (progress.load() is Progress.Over) return free().let { null }
        // Before it can be freed (by us, or by a completion that finds it abandoned): only then is the write surely ours.
        writer.stopGatherOf(this)
        val waits = writer.cancelledCaller == CancelledCaller.WaitsForTheGather
        val leaves = CompletableDeferred<Unit>()
        while (true) {
            val now = progress.load()
            if (now is Progress.Over) return free().let { null }
            if (progress.compareAndSet(now, if (waits) Progress.Cancelled(leaves) else Progress.Abandoned)) break
        }
        return if (waits) leaves else null
    }

    override fun written() = over(Progress.Written)

    override fun failed(cause: Throwable) = over(Progress.Failed(cause))

    private fun over(end: Progress.Over) {
        when (val was = progress.exchange(end)) {
            is Progress.Awaited -> resume.resume(was.caller, Result.success(Unit))
            Progress.Abandoned -> free()
            is Progress.Cancelled -> was.leaves.complete(Unit)
            Progress.InFlight, is Progress.Over -> Unit
        }
    }
}
